package dev.control.core.path;

import java.util.List;

public record PathResult(boolean found, List<PathMove> moves, int expandedNodes, String reason) {
	public static PathResult success(List<PathMove> moves, int expandedNodes) {
		return new PathResult(true, List.copyOf(moves), expandedNodes, "ok");
	}

	public static PathResult failure(int expandedNodes, String reason) {
		return new PathResult(false, List.of(), expandedNodes, reason);
	}

	public double cost() {
		double total = 0.0;
		for (PathMove move : moves) {
			total += move.cost();
		}
		return total;
	}
}
