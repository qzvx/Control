package dev.control.core.path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class FrontierPathTest {
	private static FrontierPath.Candidate region(int minX, int maxX, int minZ, int maxZ) {
		return (x, z, strict) -> {
			int margin = strict ? 1 : 0;
			return x >= minX + margin && x <= maxX - margin
					&& z >= minZ + margin && z <= maxZ - margin;
		};
	}

	@Test
	void advancesAsFarAsTheLoadedAreaAllows() {
		FrontierPath.Point point = FrontierPath.choose(0, 0, 500, 0, region(-100, 100, -100, 100));
		assertNotNull(point);
		assertEquals(96, point.x());
		assertEquals(0, point.z());
	}

	@Test
	void capsOneStageAtTheMaximumAdvance() {
		FrontierPath.Point point = FrontierPath.choose(0, 0, 1000, 0, region(-1000, 1000, -100, 100));
		assertNotNull(point);
		assertEquals(128, point.x());
		assertEquals(0, point.z());
	}

	@Test
	void honoursACloserAdvanceLimit() {
		FrontierPath.Point point = FrontierPath.choose(0, 0, 1000, 0, region(-1000, 1000, -100, 100), 64.0);
		assertNotNull(point);
		assertEquals(64, point.x());
		assertEquals(0, point.z());
	}

	@Test
	void allowsShortStagingSteps() {
		FrontierPath.Point point = FrontierPath.choose(0, 0, 1000, 0, region(-1000, 1000, -100, 100), 8.0);
		assertNotNull(point);
		assertEquals(8, point.x());
		assertEquals(0, point.z());
	}

	@Test
	void fallsBackToAnEdgePointWithoutAFullNeighborRing() {
		FrontierPath.Point point = FrontierPath.choose(0, 0, 100, 0, region(0, 15, 0, 15));
		assertNotNull(point);
		assertEquals(15, point.x());
		assertEquals(0, point.z());
	}

	@Test
	void waitsWhenNoLoadedPointLiesAhead() {
		assertNull(FrontierPath.choose(0, 0, 100, 0, region(-15, 0, -15, 15)));
	}

	@Test
	void ignoresDestinationsWithinOneBlock() {
		assertNull(FrontierPath.choose(5, 5, 5, 5, region(-100, 100, -100, 100)));
	}

	@Test
	void staysOnTheLineToTheDestination() {
		FrontierPath.Point point = FrontierPath.choose(0, 0, 300, 300, region(-100, 100, -100, 100));
		assertNotNull(point);
		assertEquals(point.x(), point.z());
		assertTrue(point.x() > 60 && point.x() <= 100);
	}
}
