package dev.control.core.human;

/**
 * Dwell gate for clicks. The cursor has to rest on the target face for a
 * sampled number of calm ticks before an interaction may fire; after an action
 * the gate stays closed for a sampled cooldown. No click uses a fixed delay.
 */
public final class InteractionGate {
	private enum State { IDLE, WAITING, READY, COOLDOWN }

	private State state = State.IDLE;
	private int required;
	private int elapsed;
	private int cooldown;

	/** Arms the gate with a freshly sampled dwell duration. */
	public void arm(int dwellTicks) {
		this.state = State.WAITING;
		this.required = Math.max(1, dwellTicks);
		this.elapsed = 0;
	}

	public void disarm() {
		this.state = State.IDLE;
		this.required = 0;
		this.elapsed = 0;
	}

	/** Closes the gate after an action for the given number of ticks. */
	public void cooldown(int ticks) {
		this.state = State.COOLDOWN;
		this.cooldown = Math.max(0, ticks);
		this.required = 0;
		this.elapsed = 0;
	}

	/**
	 * Advances the gate one tick while the cursor is on target and calm.
	 *
	 * @return true once the dwell has elapsed and the action may fire
	 */
	public boolean tick(boolean onTarget, boolean calm) {
		switch (state) {
			case COOLDOWN -> {
				if (cooldown > 0) {
					cooldown--;
					return false;
				}
				state = State.IDLE;
				return false;
			}
			case WAITING -> {
				if (onTarget && calm) {
					elapsed++;
					if (elapsed >= required) {
						state = State.READY;
						return true;
					}
				} else {
					elapsed = 0;
				}
				return false;
			}
			case READY -> {
				if (onTarget && calm) {
					return true;
				}
				state = State.IDLE;
				return false;
			}
			case IDLE -> {
				return false;
			}
		}
		return false;
	}

	public boolean isArmed() {
		return state == State.WAITING || state == State.READY;
	}

	public boolean isCoolingDown() {
		return state == State.COOLDOWN && cooldown > 0;
	}
}
