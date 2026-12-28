package dev.control.core.path;

import java.util.List;

/**
 * One edge of a path. {@code breaks} lists blocks that must be removed before
 * the movement can be walked; {@code place} is the cell filled while pillaring.
 */
public record PathMove(
		int fromX, int fromY, int fromZ,
		int toX, int toY, int toZ,
		MoveType type,
		List<BlockTarget> breaks,
		BlockTarget place,
		int fall,
		double cost
) {
	public PathMove {
		breaks = List.copyOf(breaks);
	}

	public boolean isDiagonal() {
		return fromX != toX && fromZ != toZ;
	}

	public boolean needsBreaks() {
		return !breaks.isEmpty();
	}
}
