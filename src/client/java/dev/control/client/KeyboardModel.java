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
 *
 * <p>The model only writes a mapping on an edge: it presses a key when its
 * own state rises and the key is currently up, and releases a key only when
 * it was the one that pressed it. Keys the bot is not using are left alone,
 * so the player keeps full control of movement while a task runs.
 */
public final class KeyboardModel {
	private static final class KeyState {
		boolean down;
		boolean owned;
		int holdRemaining;
		int releaseGap;

		void reset(KeyMapping mapping) {
			if (owned) {
				mapping.setDown(false);
			}
			down = false;
			owned = false;
			holdRemaining = 0;
			releaseGap = 0;
		}
	}

	private final KeyState forward = new KeyState();
	private final KeyState backward = new KeyState();
	private final KeyState left = new KeyState();
	private final KeyState right = new KeyState();
	private final KeyState jump = new KeyState();
	private final KeyState sprint = new KeyState();

	private boolean wantForward;
	private boolean wantBackward;
	private boolean wantLeft;
	private boolean wantRight;
	private boolean wantJump;
	private boolean wantSprint;
	private boolean wantAttack;
	private boolean attackHeld;
	private boolean attackOwned;

	public void beginTick() {
		wantForward = false;
		wantBackward = false;
		wantLeft = false;
		wantRight = false;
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

	public void left(boolean want) {
		wantLeft = want;
	}

	public void right(boolean want) {
		wantRight = want;
	}

	public void jump(boolean want) {
		wantJump = want;
	}

	public void sprint(boolean want) {
		wantSprint = want;
	}

	public void endTick(Minecraft mc, HumanTiming timing) {
		// Directional corrections are short taps; jump and sprint keep a sampled
		// minimum hold so they register cleanly. Directional release gaps are
		// near zero so continuous steering never stutters.
		apply(mc.options.keyUp, forward, wantForward, 1, 0);
		apply(mc.options.keyDown, backward, wantBackward, 1, 0);
		apply(mc.options.keyLeft, left, wantLeft, 1, 0);
		apply(mc.options.keyRight, right, wantRight, 1, 0);
		apply(mc.options.keyJump, jump, wantJump, timing.minimumKeyHoldTicks(), timing.keyReleaseLagTicks());
		apply(mc.options.keySprint, sprint, wantSprint, 2, timing.keyReleaseLagTicks());
		applyAttack(mc.options.keyAttack);
	}

	/**
	 * Releases every movement key the bot owns right now, ignoring hold timers
	 * and release gaps. Used when movement should stop for an interaction so
	 * the player does not coast past the spot while aiming.
	 */
	public void releaseMovement(Minecraft mc) {
		forward.reset(mc.options.keyUp);
		backward.reset(mc.options.keyDown);
		left.reset(mc.options.keyLeft);
		right.reset(mc.options.keyRight);
		jump.reset(mc.options.keyJump);
		sprint.reset(mc.options.keySprint);
		wantForward = false;
		wantBackward = false;
		wantLeft = false;
		wantRight = false;
		wantJump = false;
		wantSprint = false;
	}

	private void applyAttack(KeyMapping mapping) {
		if (wantAttack) {
			if (!attackHeld) {
				attackHeld = true;
				if (mapping.isDown()) {
					attackOwned = false;
				} else {
					mapping.setDown(true);
					attackOwned = true;
				}
			} else if (attackOwned && !mapping.isDown()) {
				// Something else cleared the mapping while the bot still holds
				// it, for example a focus change. Put the held key back.
				mapping.setDown(true);
			} else if (!attackOwned && !mapping.isDown()) {
				// The player was holding attack when the bot asked for it and
				// has now let go; take over so the task keeps mining.
				mapping.setDown(true);
				attackOwned = true;
			}
		} else if (attackHeld) {
			attackHeld = false;
			if (attackOwned) {
				mapping.setDown(false);
			}
			attackOwned = false;
		}
	}

	private static void apply(KeyMapping mapping, KeyState state, boolean want, int minHoldTicks, int releaseGapTicks) {
		boolean wasDown = state.down;
		if (state.down) {
			if (want) {
				if (state.holdRemaining > 0) {
					state.holdRemaining--;
				}
			} else if (state.holdRemaining > 0) {
				state.holdRemaining--;
			} else {
				state.down = false;
				state.releaseGap = releaseGapTicks;
			}
		} else if (state.releaseGap > 0) {
			state.releaseGap--;
		} else if (want) {
			state.down = true;
			state.holdRemaining = Math.max(0, minHoldTicks - 1);
			state.releaseGap = 0;
		}
		if (state.down && !wasDown) {
			if (mapping.isDown()) {
				// The player is already holding this key: never claim it, so
				// releasing the bot state cannot take the key away from them.
				state.owned = false;
			} else {
				mapping.setDown(true);
				state.owned = true;
			}
		} else if (!state.down && wasDown) {
			if (state.owned) {
				mapping.setDown(false);
			}
			state.owned = false;
		}
		if (state.down && state.owned && !mapping.isDown()) {
			// Something else cleared the mapping while the bot still holds it,
			// for example a focus change. Put the held key back.
			mapping.setDown(true);
		} else if (state.down && !state.owned && !mapping.isDown()) {
			// The player was holding this key when the bot asked for it and has
			// now let go; take over so the task keeps moving.
			mapping.setDown(true);
			state.owned = true;
		}
	}

	/** Keys currently held down by the model after this tick's apply, e.g. {@code "wj"}. */
	public String activeKeys() {
		return keyString(forward.down, backward.down, left.down, right.down, jump.down, sprint.down);
	}

	/** Keys the task asked for this tick before minimum-hold timers, e.g. {@code "wj"}. */
	public String wantedKeys() {
		return keyString(wantForward, wantBackward, wantLeft, wantRight, wantJump, wantSprint);
	}

	private static String keyString(boolean f, boolean b, boolean l, boolean r, boolean j, boolean s) {
		StringBuilder sb = new StringBuilder(6);
		if (f) sb.append('w');
		if (b) sb.append('b');
		if (l) sb.append('l');
		if (r) sb.append('r');
		if (j) sb.append('j');
		if (s) sb.append('s');
		return sb.toString();
	}

		/** True while any movement key is still held or waiting for its release gap. */
	public boolean isBusy() {
		return isBusy(forward) || isBusy(backward) || isBusy(left) || isBusy(right)
				|| isBusy(jump) || isBusy(sprint);
	}

	private static boolean isBusy(KeyState state) {
		return state.down || state.releaseGap > 0;
	}

	public void releaseAll(Minecraft mc) {
		forward.reset(mc.options.keyUp);
		backward.reset(mc.options.keyDown);
		left.reset(mc.options.keyLeft);
		right.reset(mc.options.keyRight);
		jump.reset(mc.options.keyJump);
		sprint.reset(mc.options.keySprint);
		if (attackOwned) {
			mc.options.keyAttack.setDown(false);
		}
		attackHeld = false;
		attackOwned = false;
		wantForward = false;
		wantBackward = false;
		wantLeft = false;
		wantRight = false;
		wantJump = false;
		wantSprint = false;
		wantAttack = false;
	}
}
