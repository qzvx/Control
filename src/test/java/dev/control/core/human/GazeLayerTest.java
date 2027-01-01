package dev.control.core.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class GazeLayerTest {
	@Test
	void steadyModeKeepsOffsetsTiny() {
		HumanTiming timing = new HumanTiming(7L);
		GazeLayer gaze = new GazeLayer(11L, 1.0);
		double maxOffset = 0.0;
		for (int i = 0; i < 400; i++) {
			double[] out = gaze.apply(45.0, 3.0, true, true, 2.8, timing);
			maxOffset = Math.max(maxOffset, Math.abs(LookMath.delta(45.0f, (float) out[0])));
			assertFalse(gaze.glancing() && maxOffset > 0.5);
		}
		// Steady mode suppresses saccades and glances and decays drift.
		assertTrue(maxOffset < 0.45);
	}

	@Test
	void idleAndTravelOffsetsStayBounded() {
		HumanTiming timing = new HumanTiming(3L);
		GazeLayer gaze = new GazeLayer(5L, 1.2);
		double maxYaw = 0.0;
		double maxPitch = 0.0;
		for (int i = 0; i < 3000; i++) {
			double[] out = gaze.apply(-120.0, 2.0, true, false, 3.0, timing);
			maxYaw = Math.max(maxYaw, Math.abs(LookMath.delta(-120.0f, (float) out[0])));
			maxPitch = Math.max(maxPitch, Math.abs((float) out[1] - 2.0));
		}
		// Glance yaw is capped at 32 degrees plus drift/saccade headroom.
		assertTrue(maxYaw > 0.5, "expected noticeable camera motion");
		assertTrue(maxYaw < 40.0);
		assertTrue(maxPitch < 16.0);
	}

	@Test
	void travelGazeHoldsStillBetweenDiscreteAdjustments() {
		HumanTiming timing = new HumanTiming(21L);
		GazeLayer gaze = new GazeLayer(4L, 1.0);
		double prevYaw = Double.NaN;
		double prevPitch = Double.NaN;
		int still = 0;
		int run = 0;
		int maxRun = 0;
		int total = 2000;
		for (int i = 0; i < total; i++) {
			double[] out = gaze.apply(30.0, 1.5, true, false, 2.8, timing);
			if (!Double.isNaN(prevYaw) && out[0] == prevYaw && out[1] == prevPitch) {
				still++;
				run++;
				maxRun = Math.max(maxRun, run);
			} else {
				run = 0;
			}
			prevYaw = out[0];
			prevPitch = out[1];
		}
		assertTrue(still > total * 0.45, "camera should rest on a fixed angle between adjustments");
		assertTrue(maxRun >= 8, "some holds should last noticeably longer than a tick or two");
	}

	@Test
	void glanceCancelsWhenStretchBecomesBusy() {
		HumanTiming timing = new HumanTiming(13L);
		GazeLayer gaze = new GazeLayer(2L, 1.0);
		// Force glances by feeding many ticks on an open stretch.
		boolean sawGlance = false;
		for (int i = 0; i < 2000 && !sawGlance; i++) {
			gaze.apply(0.0, 0.0, true, false, 3.0, timing);
			sawGlance = gaze.glancing();
		}
		assertTrue(sawGlance, "glances should occur on open stretches");
		gaze.apply(0.0, 0.0, false, false, 3.0, timing);
		assertFalse(gaze.glancing(), "a busy stretch cancels the glance");
	}

	@Test
	void resetClearsGlanceState() {
		HumanTiming timing = new HumanTiming(1L);
		GazeLayer gaze = new GazeLayer(9L, 1.0);
		for (int i = 0; i < 300; i++) {
			gaze.apply(10.0, 0.0, true, false, 3.0, timing);
		}
		gaze.reset();
		assertFalse(gaze.glancing());
		double[] out = gaze.apply(10.0, 0.0, false, true, 0.0, timing);
		assertEquals(10.0, out[0], 0.2);
	}
}
