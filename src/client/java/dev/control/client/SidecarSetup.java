package dev.control.client;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Prepares a Python interpreter for the sidecar. An interpreter that already
 * has NumPy is used as is; only when none is available does setup create a
 * virtual environment and install NumPy into it. The sidecar itself needs no
 * compiler or scientific stack beyond NumPy.
 */
public final class SidecarSetup {
	private SidecarSetup() {
	}

	public static void run(Path configDir, Path sidecarDir, Consumer<String> progress) {
		try {
			for (List<String> base : PythonFinder.candidates(configDir)) {
				if (PythonFinder.isReady(base)) {
					progress.accept("ABCurves sidecar environment is ready.");
					return;
				}
			}
			Path venvPython = PythonFinder.venvPython(configDir);
			if (!Files.isExecutable(venvPython)) {
				progress.accept("Creating the sidecar virtual environment...");
				Path venvDir = configDir.resolve("venv");
				boolean created = false;
				String lastError = "";
				for (List<String> base : PythonFinder.baseCandidates(configDir)) {
					if (!PythonFinder.isSupported(base)) {
						continue;
					}
					List<String> command = new ArrayList<>(base);
					command.add("-m");
					command.add("venv");
					command.add(venvDir.toString());
					PythonFinder.CommandResult result = PythonFinder.run(command, 180L);
					if (result.ok() && Files.isExecutable(venvPython)) {
						created = true;
						break;
					}
					lastError = tail(result.output());
				}
				if (!created) {
					progress.accept("Could not create the sidecar environment. Python 3.11 or newer is required. " + lastError);
					return;
				}
			}
			progress.accept("Installing NumPy into the sidecar environment...");
			Path requirements = sidecarDir.resolve("requirements.txt");
			List<String> pip = List.of(
					venvPython.toString(), "-m", "pip", "install",
					"--disable-pip-version-check", "--only-binary=:all:", "-r", requirements.toString());
			PythonFinder.CommandResult install = PythonFinder.run(pip, 900L);
			if (!install.ok()) {
				progress.accept("Dependency install failed: " + tail(install.output()));
				return;
			}
			List<String> check = List.of(venvPython.toString(), "-c", "import numpy");
			PythonFinder.CommandResult verify = PythonFinder.run(check, 120L);
			if (!verify.ok()) {
				progress.accept("Dependencies were installed but failed to import: " + tail(verify.output()));
				return;
			}
			progress.accept("ABCurves sidecar environment is ready.");
		} catch (Exception e) {
			progress.accept("Sidecar setup failed: " + e.getMessage());
		}
	}

	private static String tail(String output) {
		if (output == null) {
			return "";
		}
		String compact = output.replace('\r', ' ').replace('\n', ' ').trim();
		int limit = 260;
		return compact.length() <= limit ? compact : compact.substring(compact.length() - limit);
	}
}
