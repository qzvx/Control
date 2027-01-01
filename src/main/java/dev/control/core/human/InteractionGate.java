package dev.control.core.human;

/**
 * Dwell gate for clicks. The cursor must rest on the target face for a sampled
 * number of calm ticks before an interaction may fire.
 */
public final class InteractionGate {
	private enum State { IDLE, WAITING, READY }

	private State state = State.IDLE;
	private int required;
	private int elapsed;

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

	/**
	 * Advances the gate one tick while the cursor is on target and calm.
	 *
	 * @return true once the dwell has elapsed and the action may fire
	 */
	public boolean tick(boolean onTarget, boolean calm) {
		switch (state) {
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
}
