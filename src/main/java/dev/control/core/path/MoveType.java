package dev.control.core.path;

public enum MoveType {
	/** Flat or same-level horizontal step. */
	WALK,
	/** Horizontal step that gains one block of height by jumping. */
	ASCEND,
	/** Horizontal step that loses height. */
	DESCEND,
	/** Horizontal move that passes through mined blocks at the destination level. */
	MINE,
	/** Jump and place a block below the feet to gain one block of height. */
	PILLAR_UP,
	/** Drop one block in the same column, breaking the block below if needed. */
	MINE_DOWN
}
