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

	/** Drift beyond this restarts the stream instead of shifting its origin. */
	private static final float RESYNC_LIMIT_DEGREES = 8.0f;

	private boolean anchored;
	private double anchoredSensitivity = Double.NaN;
	private float streamYaw;
	private float streamPitch;
	private long lastSeed = 1L;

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

	/**
	 * Anchors the stream at the player's current camera when it is not already
	 * in sync. A small drift (rounding, a tick hitch, the player nudging the
	 * mouse) is corrected by shifting the stream origin so the running motion
	 * continues; only a large drift or a sensitivity change restarts the
	 * stream.
	 */
	public synchronized boolean ensureAnchored(double sensitivity, float yaw, float pitch, long seed) {
		SidecarProcess proc = this.process;
		if (!this.ready || proc == null || this.closed) {
			return false;
		}
		float clampedPitch = Math.max(-89.0f, Math.min(89.0f, pitch));
		if (this.anchored && Math.abs(this.anchoredSensitivity - sensitivity) < 1.0e-9) {
			float driftYaw = Math.abs(LookMath.delta(this.streamYaw, yaw));
			float driftPitch = Math.abs(this.streamPitch - clampedPitch);
			if (driftYaw < 0.05f && driftPitch < 0.05f) {
				return true;
			}
			if (driftYaw < RESYNC_LIMIT_DEGREES && driftPitch < RESYNC_LIMIT_DEGREES) {
				try {
					JsonObject resync = new JsonObject();
					resync.addProperty("op", "resync");
					resync.addProperty("yaw", yaw);
					resync.addProperty("pitch", clampedPitch);
					JsonObject response = proc.request(resync, 1_000L);
					this.streamYaw = response.get("yaw").getAsFloat();
					this.streamPitch = response.get("pitch").getAsFloat();
					return true;
				} catch (Exception e) {
					fail(e);
					return false;
				}
			}
		}
		long initSeed = seed != 0L ? seed : (this.lastSeed != 0L ? this.lastSeed : 1L);
		try {
			JsonObject init = new JsonObject();
			init.addProperty("op", "init");
			init.addProperty("sensitivity", sensitivity);
			init.addProperty("yaw", yaw);
			init.addProperty("pitch", clampedPitch);
			init.addProperty("seed", initSeed);
			proc.request(init, 5_000L);
			this.anchored = true;
			this.anchoredSensitivity = sensitivity;
			this.streamYaw = yaw;
			this.streamPitch = clampedPitch;
			this.lastSeed = initSeed;
			return true;
		} catch (Exception e) {
			fail(e);
			return false;
		}
	}

	/** Advances the model by {@code elapsedMicros} of real time toward the target. */
	public synchronized InternalAimModel.Counts step(float targetYaw, float targetPitch, long elapsedMicros)
			throws IOException {
		SidecarProcess proc = this.process;
		if (!this.anchored || proc == null) {
			throw new IOException("sidecar is not anchored");
		}
		try {
			JsonObject request = new JsonObject();
			request.addProperty("op", "step");
			request.addProperty("yaw", targetYaw);
			request.addProperty("pitch", targetPitch);
			request.addProperty("elapsed_us", Math.max(5_000L, Math.min(250_000L, elapsedMicros)));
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

	/**
	 * The sidecar failed mid-session. The aim controller falls back to the
	 * internal model while a fresh sidecar warms up in the background; once it
	 * is ready the controller switches back at the current camera angle.
	 */
	private void fail(Exception e) {
		LOG.warn("ABCurves sidecar failed mid-session, restarting in background: {}", e.getMessage());
		SidecarProcess proc = this.process;
		this.process = null;
		this.ready = false;
		this.anchored = false;
		this.status = "recovering";
		this.error = e.getMessage();
		if (proc != null) {
			proc.close();
		}
		if (!this.closed) {
			startWarmup();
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
