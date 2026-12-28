package dev.control.client;

import com.google.gson.JsonObject;
import dev.control.core.human.InternalAimModel;
import dev.control.core.human.LookMath;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the bundled ABCurves sidecar in a background Python process. Startup is
 * asynchronous: while the model warms up the controller uses its internal aim
 * model. Once warm, anchoring to the current camera takes only a few
 * milliseconds, and each tick becomes one JSON step returning integer mouse
 * counts.
 */
public final class AbcurvesBackend implements AutoCloseable {
	private static final Logger LOG = LoggerFactory.getLogger("control");

	private final Path configDir;
	private final String modVersion;

	private volatile SidecarProcess process;
	private volatile boolean ready;
	private volatile boolean closed;
	private volatile String status = "warming up";
	private volatile String error;
	private volatile Thread warmupThread;
	private volatile int generation;

	private boolean anchored;
	private double anchoredSensitivity = Double.NaN;
	private float streamYaw;
	private float streamPitch;

	public AbcurvesBackend(Path configDir, String modVersion) {
		this.configDir = configDir;
		this.modVersion = modVersion;
	}

	public synchronized void startWarmup() {
		if (this.closed || this.ready) {
			return;
		}
		if (this.warmupThread != null && this.warmupThread.isAlive()) {
			return;
		}
		int gen = ++this.generation;
		this.status = "warming up";
		this.error = null;
		Thread thread = new Thread(() -> warmup(gen), "control-abcurves-warmup");
		thread.setDaemon(true);
		this.warmupThread = thread;
		thread.start();
	}

	public synchronized void restartWarmup() {
		if (this.closed) {
			return;
		}
		this.generation++;
		Thread oldWarmup = this.warmupThread;
		this.warmupThread = null;
		if (oldWarmup != null) {
			oldWarmup.interrupt();
		}
		SidecarProcess old = this.process;
		this.process = null;
		if (old != null) {
			old.close();
		}
		this.ready = false;
		this.anchored = false;
		this.status = "warming up";
		this.error = null;
		startWarmup();
	}

	private void warmup(int gen) {
		try {
			Path sidecarDir = SidecarResources.extract(this.configDir, this.modVersion);
			List<List<String>> candidates = PythonFinder.candidates(this.configDir);
			String lastFailure = "no Python interpreter found";
			for (List<String> base : candidates) {
				if (this.closed || gen != this.generation) {
					return;
				}
				if (!PythonFinder.isReady(base)) {
					lastFailure = String.join(" ", base) + ": Python 3.11+ with NumPy is required";
					LOG.debug("Sidecar candidate skipped: {}", lastFailure);
					continue;
				}
				List<String> command = new ArrayList<>(base);
				command.add(sidecarDir.resolve("server.py").toString());
				SidecarProcess candidate = null;
				try {
					candidate = SidecarProcess.start(command, sidecarDir);
					JsonObject init = new JsonObject();
					init.addProperty("op", "init");
					init.addProperty("sensitivity", 0.5);
					init.addProperty("yaw", 0.0);
					init.addProperty("pitch", 0.0);
					init.addProperty("seed", 1);
					candidate.request(init, 180_000L);
					synchronized (this) {
						if (this.closed || gen != this.generation) {
							candidate.close();
							return;
						}
						this.process = candidate;
						this.anchored = false;
						this.ready = true;
						this.status = "ready";
						this.error = null;
					}
					LOG.info("ABCurves sidecar ready with {}", String.join(" ", base));
					return;
				} catch (Exception e) {
					lastFailure = String.join(" ", base) + ": " + e.getMessage();
					LOG.debug("Sidecar candidate failed: {}", lastFailure);
					if (candidate != null) {
						candidate.close();
					}
				}
			}
			synchronized (this) {
				if (gen == this.generation && !this.closed) {
					this.status = "unavailable";
					this.error = lastFailure;
				}
			}
			LOG.warn("ABCurves sidecar unavailable, using internal aim model: {}", lastFailure);
		} catch (Exception e) {
			synchronized (this) {
				if (gen == this.generation && !this.closed) {
					this.status = "unavailable";
					this.error = e.getMessage() == null ? e.toString() : e.getMessage();
				}
			}
			LOG.warn("ABCurves sidecar failed to start: {}", e.toString());
		}
	}

	/** Anchors the stream at the player's current camera when it is not already in sync. */
	public synchronized boolean ensureAnchored(double sensitivity, float yaw, float pitch, long seed) {
		SidecarProcess proc = this.process;
		if (!this.ready || proc == null || this.closed) {
			return false;
		}
		if (this.anchored
				&& Math.abs(this.anchoredSensitivity - sensitivity) < 1.0e-9
				&& Math.abs(LookMath.delta(this.streamYaw, yaw)) < 0.05f
				&& Math.abs(this.streamPitch - pitch) < 0.05f) {
			return true;
		}
		try {
			JsonObject init = new JsonObject();
			init.addProperty("op", "init");
			init.addProperty("sensitivity", sensitivity);
			init.addProperty("yaw", yaw);
			init.addProperty("pitch", pitch);
			init.addProperty("seed", seed);
			proc.request(init, 5_000L);
			this.anchored = true;
			this.anchoredSensitivity = sensitivity;
			this.streamYaw = yaw;
			this.streamPitch = pitch;
			return true;
		} catch (Exception e) {
			fail(e);
			return false;
		}
	}

	/** Advances the model one tick toward the target, returning integer mouse counts. */
	public synchronized InternalAimModel.Counts step(float targetYaw, float targetPitch) throws IOException {
		SidecarProcess proc = this.process;
		if (!this.anchored || proc == null) {
			throw new IOException("sidecar is not anchored");
		}
		try {
			JsonObject request = new JsonObject();
			request.addProperty("op", "step");
			request.addProperty("yaw", targetYaw);
			request.addProperty("pitch", targetPitch);
			JsonObject response = proc.request(request, 500L);
			int dx = response.get("dx").getAsInt();
			int dy = response.get("dy").getAsInt();
			this.streamYaw = response.get("yaw").getAsFloat();
			this.streamPitch = response.get("pitch").getAsFloat();
			return dx == 0 && dy == 0 ? InternalAimModel.Counts.ZERO : new InternalAimModel.Counts(dx, dy);
		} catch (IOException e) {
			fail(e);
			throw e;
		} catch (RuntimeException e) {
			fail(e);
			throw new IOException("sidecar response was malformed", e);
		}
	}

	private void fail(Exception e) {
		LOG.warn("ABCurves sidecar failed mid-session, falling back to internal aim: {}", e.getMessage());
		SidecarProcess proc = this.process;
		this.process = null;
		this.ready = false;
		this.anchored = false;
		this.status = "error";
		this.error = e.getMessage();
		if (proc != null) {
			proc.close();
		}
	}

	public boolean isReady() {
		return this.ready && this.process != null && !this.closed;
	}

	public String status() {
		if (isReady()) {
			return "ready";
		}
		return this.status;
	}

	public String error() {
		return this.error;
	}

	@Override
	public synchronized void close() {
		this.closed = true;
		this.generation++;
		this.ready = false;
		this.anchored = false;
		Thread warming = this.warmupThread;
		this.warmupThread = null;
		if (warming != null) {
			warming.interrupt();
		}
		SidecarProcess proc = this.process;
		this.process = null;
		if (proc != null) {
			proc.close();
		}
	}
}
