package dev.control.core.human;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class HumanCoreTest {
	@Test
	void sensitivityMatchesVanillaFormula() {
		assertEquals(0.15, Sensitivity.degreesPerCount(0.5), 1.0e-12);
		assertEquals(0.0096, Sensitivity.degreesPerCount(0.0), 1.0e-12);
		assertEquals(0.6144, Sensitivity.degreesPerCount(1.0), 1.0e-12);
		assertEquals(Sensitivity.degreesPerCount(0.37), Sensitivity.turnScale(0.37) * 0.15, 1.0e-12);
	}

	@Test
	void lookMathPointsAtCardinalDirections() {
		assertEquals(0.0f, LookMath.yaw(0, 0, 1), 1.0e-4f);
		assertEquals(90.0f, LookMath.yaw(-1, 0, 0), 1.0e-4f);
		assertEquals(-90.0f, LookMath.yaw(1, 0, 0), 1.0e-4f);
		assertEquals(180.0f, Math.abs(LookMath.yaw(0, 0, -1)), 1.0e-4f);
		assertEquals(-45.0f, LookMath.pitch(1, 1, 0), 1.0e-4f);
		assertEquals(45.0f, LookMath.pitch(0, -1, 1), 1.0e-4f);
		assertEquals(20.0f, LookMath.delta(170.0f, -170.0f), 1.0e-4f);
		assertEquals(-20.0f, LookMath.delta(-170.0f, 170.0f), 1.0e-4f);
	}

	@Test
	void gateRequiresConsecutiveCalmDwell() {
		InteractionGate gate = new InteractionGate();
		gate.arm(3);
		assertFalse(gate.tick(true, true));
		assertFalse(gate.tick(true, false));
		assertFalse(gate.tick(true, true));
		assertFalse(gate.tick(true, true));
		assertTrue(gate.tick(true, true));
		assertTrue(gate.tick(true, true));
		assertFalse(gate.tick(false, true));
		assertFalse(gate.tick(true, true));
	}

	@Test
	void gateDisarmClearsPendingDwell() {
		InteractionGate gate = new InteractionGate();
		gate.arm(2);
		assertFalse(gate.tick(true, true));
		gate.disarm();
		assertFalse(gate.isArmed());
		assertFalse(gate.tick(true, true));
	}

	@Test
	void timingMatchesReplayCalibration() {
		HumanTiming timing = new HumanTiming(19L);
		int chained = 0;
		int beat = 0;
		int pause = 0;
		for (int i = 0; i < 600; i++) {
			int delay = timing.flatJumpIntervalTicks();
			assertTrue(delay >= 1 && delay <= 72);
			if (delay <= 3) {
				chained++;
			} else if (delay >= 8 && delay <= 18) {
				beat++;
			} else if (delay >= 26) {
				pause++;
			}
		}
		assertTrue(chained > 150, "most sprint hops should chain on landing or soon after");
		assertTrue(beat > 100, "some hops should follow a short grounded beat");
		assertTrue(pause > 40, "some hop chains should end with a longer pause");

		double sprint = timing.sprintPreference();
		assertTrue(sprint >= 0.82 && sprint <= 0.97, "sprint should stay the default gait like in the replays");
		int relax = timing.walkRelaxTicks();
		assertTrue(relax >= 1 && relax <= 3);
		int straightHold = timing.steerHoldTicks(0.0);
		assertTrue(straightHold >= 5 && straightHold <= 26);
		int bendHold = timing.steerHoldTicks(30.0);
		assertTrue(bendHold >= 4 && bendHold <= 10);
	}

	@Test
	void internalAimModelConvergesWithinGrid() {
		InternalAimModel model = new InternalAimModel(0.15, 42L);
		model.reset(10.0f, 0.0f);
		model.setTarget(40.0f, -10.0f);
		int moved = 0;
		int guard = 0;
		while (!model.isSettled() && guard++ < 200) {
			InternalAimModel.Counts counts = model.step();
			if (counts.dx() != 0 || counts.dy() != 0) {
				moved++;
				model.setTarget(40.0f, -10.0f);
			}
		}
		assertTrue(model.isSettled());
		assertTrue(moved >= 2, "movement should be split across ticks");
		assertEquals(40.0f, model.yaw(), 1.0f);
		assertEquals(-10.0f, model.pitch(), 1.0f);
		// Every step lands on the integer mouse grid for this sensitivity.
		assertEquals(0.0, Math.IEEEremainder(model.yaw() - 10.0, 0.15), 1.0e-3);
	}
}
