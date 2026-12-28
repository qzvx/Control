package dev.control.client;

public interface BotTask {
	TaskStatus tick(TaskContext ctx);

	/** Stops any in-flight action. Called on stop, failure, or screen changes. */
	default void cancel(TaskContext ctx) {
	}

	String describe();

	default String failReason() {
		return null;
	}
}
