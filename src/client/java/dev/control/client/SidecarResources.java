package dev.control.client;

import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Stream;

/** Extracts the bundled ABCurves sidecar from the mod jar into the config folder. */
public final class SidecarResources {
	private static final String ROOT = "control/sidecar/";
	private static final String ENTRY = ROOT + "server.py";

	private SidecarResources() {
	}

	public static synchronized Path extract(Path configDir, String modVersion) throws IOException {
		Path target = configDir.resolve("sidecar");
		URL entry = SidecarResources.class.getClassLoader().getResource(ENTRY);
		if (entry == null) {
			throw new IOException("bundled sidecar not found in mod resources");
		}
		String fingerprint = modVersion + ":" + fingerprint(entry);
		Path marker = target.resolve(".version");
		if (Files.isRegularFile(marker) && Files.isRegularFile(target.resolve("server.py"))) {
			String existing = Files.readString(marker, StandardCharsets.UTF_8).trim();
			if (fingerprint.equals(existing)) {
				return target;
			}
		}
		Files.createDirectories(target);
		if ("jar".equals(entry.getProtocol())) {
			extractFromJar(entry, target);
		} else {
			extractFromDirectory(entry, target);
		}
		Files.writeString(marker, fingerprint, StandardCharsets.UTF_8);
		return target;
	}

	private static void extractFromJar(URL entry, Path target) throws IOException {
		JarURLConnection connection = (JarURLConnection) entry.openConnection();
		JarFile jar = connection.getJarFile();
		Enumeration<JarEntry> entries = jar.entries();
		while (entries.hasMoreElements()) {
			JarEntry jarEntry = entries.nextElement();
			String name = jarEntry.getName();
			if (jarEntry.isDirectory() || !name.startsWith(ROOT) || name.contains("__pycache__")) {
				continue;
			}
			String relative = name.substring(ROOT.length());
			Path out = safeResolve(target, relative);
			Files.createDirectories(out.getParent());
			try (InputStream in = jar.getInputStream(jarEntry)) {
				Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
			}
		}
	}

	private static void extractFromDirectory(URL entry, Path target) throws IOException {
		Path root;
		try {
			root = Path.of(entry.toURI()).getParent();
		} catch (URISyntaxException e) {
			throw new IOException("invalid sidecar resource path", e);
		}
		try (Stream<Path> walk = Files.walk(root)) {
			for (Path source : walk.filter(Files::isRegularFile).toList()) {
				Path relative = root.relativize(source);
				if (relative.toString().contains("__pycache__") || relative.toString().endsWith(".pyc")) {
					continue;
				}
				Path out = safeResolve(target, relative.toString().replace('\\', '/'));
				Files.createDirectories(out.getParent());
				Files.copy(source, out, StandardCopyOption.REPLACE_EXISTING);
			}
		}
	}

	private static Path safeResolve(Path root, String relative) throws IOException {
		Path out = root.resolve(relative).normalize();
		if (!out.startsWith(root.normalize())) {
			throw new IOException("sidecar resource escapes target directory: " + relative);
		}
		return out;
	}

	private static String fingerprint(URL entry) throws IOException {
		if ("jar".equals(entry.getProtocol())) {
			JarURLConnection connection = (JarURLConnection) entry.openConnection();
			String jarName = connection.getJarFile().getName();
			try {
				Path jarPath = Path.of(jarName);
				if (Files.exists(jarPath)) {
					return "jar:" + Files.getLastModifiedTime(jarPath).toMillis();
				}
			} catch (RuntimeException ignored) {
				// Fall back to the jar name below.
			}
			return "jar:" + jarName.hashCode();
		}
		try {
			Path root = Path.of(entry.toURI()).getParent();
			long newest = 0L;
			int count = 0;
			try (Stream<Path> walk = Files.walk(root)) {
				for (Path path : walk.filter(Files::isRegularFile).toList()) {
					newest = Math.max(newest, Files.getLastModifiedTime(path).toMillis());
					count++;
				}
			}
			return "dir:" + newest + ":" + count;
		} catch (URISyntaxException e) {
			throw new IOException("invalid sidecar resource path", e);
		}
	}
}
