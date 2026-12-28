package dev.control.client;

import dev.control.core.human.HumanTiming;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;

/**
 * Held-key keyboard model. Keys are pressed for at least a sampled hold time
 * and stay up for a sampled release gap before they can be pressed again, so
 * key state changes never land on a fixed tick pattern. The keys themselves
 * are the vanilla movement mappings, so the server receives ordinary input
 * packets.
 */
public final class KeyboardModel {
	private static final class KeyState {
		boolean down;
		int holdRemaining;
		int releaseGap;

		void reset(KeyMapping mapping) {
			if (down) {
				mapping.setDown(false);
			}
			down = false;
			holdRemaining = 0;
			releaseGap = 0;
		}
	}

	private final KeyState forward = new KeyState();
	private final KeyState backward = new KeyState();
	private final KeyState jump = new KeyState();
	private final KeyState sprint = new KeyState();

	private boolean wantForward;
	private boolean wantBackward;
	private boolean wantJump;
	private boolean wantSprint;
	private boolean wantAttack;
	private boolean attackHeld;

	public void beginTick() {
		wantForward = false;
		wantBackward = false;
		wantJump = false;
		wantSprint = false;
		wantAttack = false;
	}

	/**
	 * Holds the vanilla attack key this tick. Letting the normal keybind path
	 * drive block breaking keeps every start, continue, and abort packet in the
	 * same order as a player holding left click.
	 */
	public void attack(boolean want) {
		wantAttack = want;
	}

	public void forward(boolean want) {
		wantForward = want;
	}

	public void backward(boolean want) {
		wantBackward = want;
	}

	public void jump(boolean want) {
		wantJump = want;
	}

	public void sprint(boolean want) {
		wantSprint = want;
	}

	public void endTick(Minecraft mc, HumanTiming timing) {
		apply(mc.options.keyUp, forward, wantForward, timing);
		apply(mc.options.keyDown, backward, wantBackward, timing);
		apply(mc.options.keyJump, jump, wantJump, timing);
		apply(mc.options.keySprint, sprint, wantSprint, timing);
		if (wantAttack) {
			mc.options.keyAttack.setDown(true);
			attackHeld = true;
		} else if (attackHeld) {
			mc.options.keyAttack.setDown(false);
			attackHeld = false;
		}
	}

	private static void apply(KeyMapping mapping, KeyState state, boolean want, HumanTiming timing) {
		if (state.down) {
			if (want) {
				if (state.holdRemaining > 0) {
					state.holdRemaining--;
				}
			} else if (state.holdRemaining > 0) {
				state.holdRemaining--;
			} else {
				state.down = false;
				state.releaseGap = timing.keyReleaseLagTicks();
			}
		} else if (state.releaseGap > 0) {
			state.releaseGap--;
		} else if (want) {
			state.down = true;
			state.holdRemaining = Math.max(0, timing.minimumKeyHoldTicks() - 1);
			state.releaseGap = 0;
		}
		mapping.setDown(state.down);
	}

	public boolean isForwardDown() {
		return forward.down;
	}

	public boolean isJumpDown() {
		return jump.down;
	}

	/** True while any movement key is still held or waiting for its release gap. */
	public boolean isBusy() {
		return forward.down || backward.down || jump.down || sprint.down;
	}

	public void releaseAll(Minecraft mc) {
		forward.reset(mc.options.keyUp);
		backward.reset(mc.options.keyDown);
		jump.reset(mc.options.keyJump);
		sprint.reset(mc.options.keySprint);
		if (attackHeld) {
			mc.options.keyAttack.setDown(false);
			attackHeld = false;
		}
		wantForward = false;
		wantBackward = false;
		wantJump = false;
		wantSprint = false;
		wantAttack = false;
	}
}
