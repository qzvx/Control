package dev.control.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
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
		Path venv = configDir.resolve("venv");
		return isWindows() ? venv.resolve("Scripts").resolve("python.exe") : venv.resolve("bin").resolve("python");
	}

	/** Candidate interpreter commands in preference order. */
	public static List<List<String>> candidates(Path configDir) {
		Set<List<String>> candidates = new LinkedHashSet<>();
		addConfigFileCandidate(candidates, configDir.resolve("python.txt"));
		addCommandCandidate(candidates, System.getenv("CONTROL_PYTHON"));
		Path venv = venvPython(configDir);
		if (Files.isExecutable(venv)) {
			candidates.add(List.of(venv.toString()));
		}
		candidates.addAll(pathCandidates());
		return new ArrayList<>(candidates);
	}

	/** Candidates for creating a venv, preferring interpreters other than the venv itself. */
	public static List<List<String>> baseCandidates(Path configDir) {
		Set<List<String>> candidates = new LinkedHashSet<>();
		addConfigFileCandidate(candidates, configDir.resolve("python.txt"));
		addCommandCandidate(candidates, System.getenv("CONTROL_PYTHON"));
		candidates.addAll(pathCandidates());
		Path venv = venvPython(configDir);
		if (Files.isExecutable(venv)) {
			candidates.add(List.of(venv.toString()));
		}
		return new ArrayList<>(candidates);
	}

	private static void addConfigFileCandidate(Set<List<String>> candidates, Path file) {
		if (!Files.isRegularFile(file)) {
			return;
		}
		try {
			addCommandCandidate(candidates, Files.readString(file, StandardCharsets.UTF_8));
		} catch (IOException ignored) {
			// An unreadable override file falls through to the remaining candidates.
		}
	}

	private static void addCommandCandidate(Set<List<String>> candidates, String command) {
		if (command == null || command.isBlank()) {
			return;
		}
		String text = command.trim();
		try {
			if (Files.isRegularFile(Path.of(text))) {
				candidates.add(List.of(text));
				return;
			}
		} catch (InvalidPathException ignored) {
			// Not a filesystem path, so treat the value as a command line below.
		}
		candidates.add(List.of(text.split("\\s+")));
	}

	private static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
	}

	private static List<List<String>> pathCandidates() {
		List<List<String>> list = new ArrayList<>();
		list.add(List.of("python"));
		list.add(List.of("python3"));
		if (isWindows()) {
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
