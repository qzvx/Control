package dev.control.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** One Python sidecar process speaking line-delimited JSON over stdio. */
public final class SidecarProcess implements AutoCloseable {
	private static final Logger LOG = LoggerFactory.getLogger("control");
	private static final Gson GSON = new Gson();
	private static final String EOF = "\u0000eof";

	private final Process process;
	private final BufferedWriter writer;
	private final BlockingQueue<String> responses = new LinkedBlockingQueue<>();
	private volatile boolean closed;

	private SidecarProcess(Process process) {
		this.process = process;
		this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
		Thread stdout = new Thread(this::readStdout, "control-sidecar-stdout");
		stdout.setDaemon(true);
		stdout.start();
		Thread stderr = new Thread(this::readStderr, "control-sidecar-stderr");
		stderr.setDaemon(true);
		stderr.start();
	}

	public static SidecarProcess start(List<String> command, Path workingDir) throws IOException {
		ProcessBuilder builder = new ProcessBuilder(command);
		builder.directory(workingDir.toFile());
		builder.redirectErrorStream(false);
		return new SidecarProcess(builder.start());
	}

	private void readStdout() {
		try (BufferedReader reader = new BufferedReader(
				new InputStreamReader(this.process.getInputStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				this.responses.offer(line);
			}
		} catch (IOException e) {
			if (!this.closed) {
				LOG.debug("Sidecar stdout closed: {}", e.getMessage());
			}
		} finally {
			this.responses.offer(EOF);
		}
	}

	private void readStderr() {
		try (BufferedReader reader = new BufferedReader(
				new InputStreamReader(this.process.getErrorStream(), StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				LOG.debug("sidecar: {}", line);
			}
		} catch (IOException ignored) {
			// Process ended.
		}
	}

	public synchronized JsonObject request(JsonObject request, long timeoutMillis) throws IOException {
		if (this.closed) {
			throw new IOException("sidecar is closed");
		}
		try {
			this.writer.write(GSON.toJson(request));
			this.writer.newLine();
			this.writer.flush();
		} catch (IOException e) {
			close();
			throw new IOException("could not write to sidecar", e);
		}
		String line;
		try {
			line = this.responses.poll(timeoutMillis, TimeUnit.MILLISECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			close();
			throw new IOException("interrupted while waiting for sidecar", e);
		}
		if (line == null) {
			close();
			throw new IOException("sidecar timed out after " + timeoutMillis + " ms");
		}
		if (EOF.equals(line)) {
			close();
			throw new IOException("sidecar exited");
		}
		try {
			JsonObject response = JsonParser.parseString(line).getAsJsonObject();
			if (!response.has("ok") || !response.get("ok").getAsBoolean()) {
				String error = response.has("error") ? response.get("error").getAsString() : "unknown error";
				throw new IOException("sidecar error: " + error);
			}
			return response;
		} catch (RuntimeException e) {
			throw new IOException("malformed sidecar response", e);
		}
	}

	public boolean isAlive() {
		return !this.closed && this.process.isAlive();
	}

	@Override
	public synchronized void close() {
		if (this.closed) {
			return;
		}
		this.closed = true;
		try {
			this.process.getOutputStream().close();
		} catch (IOException ignored) {
		}
		this.process.destroy();
		try {
			if (!this.process.waitFor(300, TimeUnit.MILLISECONDS)) {
				this.process.destroyForcibly();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			this.process.destroyForcibly();
		}
	}
}
