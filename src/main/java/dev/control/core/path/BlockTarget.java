package dev.control.core.path;

public record BlockTarget(int x, int y, int z) {
	public static BlockTarget of(int x, int y, int z) {
		return new BlockTarget(x, y, z);
	}
}
