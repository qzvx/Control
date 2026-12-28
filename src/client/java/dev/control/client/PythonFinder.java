package dev.control.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Finds a Python 3.11+ interpreter that can run the sidecar. */
public final class PythonFinder {
	public record CommandResult(int exitCode, String output) {
		public boolean ok() {
			return this.exitCode == 0;
		}
	}

	private PythonFinder() {
	}

	public static Path venvPython(Path configDir) {
		boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
		Path venv = configDir.resolve("venv");
		return windows ? venv.resolve("Scripts").resolve("python.exe") : venv.resolve("bin").resolve("python");
	}

	/** Candidate interpreter commands in preference order. */
	public static List<List<String>> candidates(Path configDir) {
		Set<List<String>> candidates = new LinkedHashSet<>();
		addScriptCandidate(candidates, configDir.resolve("python.txt"));
		addScriptCandidate(candidates, envScript("CONTROL_PYTHON"));
		Path venv = venvPython(configDir);
		if (Files.isExecutable(venv)) {
			candidates.add(List.of(venv.toString()));
		}
		candidates.addAll(pathCandidates());
		return new ArrayList<>(candidates);
	}

	/** Candidates for creating a venv, excluding the venv itself when possible. */
	public static List<List<String>> baseCandidates(Path configDir) {
		Set<List<String>> candidates = new LinkedHashSet<>();
		addScriptCandidate(candidates, configDir.resolve("python.txt"));
		addScriptCandidate(candidates, envScript("CONTROL_PYTHON"));
		candidates.addAll(pathCandidates());
		Path venv = venvPython(configDir);
		if (Files.isExecutable(venv)) {
			candidates.add(List.of(venv.toString()));
		}
		return new ArrayList<>(candidates);
	}

	private static Path envScript(String name) {
		String value = System.getenv(name);
		return value == null || value.isBlank() ? null : Path.of(value.trim());
	}

	private static void addScriptCandidate(Set<List<String>> candidates, Path script) {
		if (script == null) {
			return;
		}
		String text = script.toString().trim();
		if (text.isEmpty()) {
			return;
		}
		if (Files.isRegularFile(Path.of(text))) {
			candidates.add(List.of(text));
			return;
		}
		String[] parts = text.split("\\s+");
		if (parts.length > 0) {
			candidates.add(List.of(parts));
		}
	}

	private static List<List<String>> pathCandidates() {
		List<List<String>> list = new ArrayList<>();
		boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
		list.add(List.of("python"));
		list.add(List.of("python3"));
		if (windows) {
			list.add(List.of("py", "-3"));
		}
		return list;
	}

	/** Runs a command and collects merged stdout and stderr. */
	public static CommandResult run(List<String> command, long timeoutSeconds) {
		Process process = null;
		Path log = null;
		try {
			log = Files.createTempFile("control-python-", ".log");
			ProcessBuilder builder = new ProcessBuilder(command);
			builder.redirectErrorStream(true);
			builder.redirectOutput(log.toFile());
			process = builder.start();
			try {
				process.getOutputStream().close();
			} catch (IOException ignored) {
				// The command does not read stdin.
			}
			boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
			if (!finished) {
				process.destroyForcibly();
				process.waitFor(5, TimeUnit.SECONDS);
				String partial = readLog(log);
				return new CommandResult(-1, partial + "\n(timed out)");
			}
			return new CommandResult(process.exitValue(), readLog(log));
		} catch (IOException e) {
			return new CommandResult(-1, e.getMessage() == null ? e.toString() : e.getMessage());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			if (process != null) {
				process.destroyForcibly();
			}
			return new CommandResult(-1, "interrupted");
		} finally {
			if (log != null) {
				try {
					Files.deleteIfExists(log);
				} catch (IOException ignored) {
					// The temporary log is left for the OS to clean up.
				}
			}
		}
	}

	private static String readLog(Path log) {
		try {
			return Files.readString(log, StandardCharsets.UTF_8);
		} catch (IOException e) {
			return "";
		}
	}

	/** True when the candidate is Python 3.11 or newer. */
	public static boolean isSupported(List<String> base) {
		List<String> command = new ArrayList<>(base);
		command.add("-c");
		command.add("import sys; raise SystemExit(0 if sys.version_info >= (3, 11) else 2)");
		return run(command, 15).ok();
	}

	/** True when the candidate can run the sidecar: Python 3.11+ and NumPy. */
	public static boolean isReady(List<String> base) {
		List<String> command = new ArrayList<>(base);
		command.add("-c");
		command.add("import sys, numpy; raise SystemExit(0 if sys.version_info >= (3, 11) else 2)");
		return run(command, 15).ok();
	}
}
