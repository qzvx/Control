package dev.control.core.human;

/** Angle helpers shared by the aim backend and interaction logic. */
public final class LookMath {
	private LookMath() {
	}

	/** Yaw in degrees that makes the view vector point along (dx, dy, dz). */
	public static float yaw(double dx, double dy, double dz) {
		return (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
	}

	/** Pitch in degrees, positive looking down. */
	public static float pitch(double dx, double dy, double dz) {
		double horizontal = Math.hypot(dx, dz);
		return (float) -Math.toDegrees(Math.atan2(dy, horizontal));
	}

	/** Wraps an angle to [-180, 180). */
	public static float wrapDegrees(float angle) {
		float wrapped = angle % 360.0f;
		if (wrapped >= 180.0f) {
			wrapped -= 360.0f;
		}
		if (wrapped < -180.0f) {
			wrapped += 360.0f;
		}
		return wrapped;
	}

	/** Shortest signed rotation from {@code from} to {@code to}, in degrees. */
	public static float delta(float from, float to) {
		return wrapDegrees(to - from);
	}
}
