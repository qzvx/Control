package dev.control.client;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Per-tick CSV trace of the aim pipeline while a task runs.
 *
 * <p>One row is written per client tick with the camera before and after the
 * mouse step, what the route asked for, what the steering commit chose and
 * why, the gaze offsets, the mouse counts the aim backend produced, held
 * keys, position and any events (move advances, replans, glances, commits)
 * that happened on that tick. Rows go to
 * {@code <gameDir>/control-traces/aim-<timestamp>.csv}; a task start opens a
 * new file and the task ending closes it.
 *
 * <p>All methods are no-ops when tracing is off or no task is being recorded,
 * so callers can emit unconditionally.
 */
public final class AimTrace {
	/** Hard cap on rows per task so a long session cannot fill the disk. */
	public static final int MAX_ROWS = 60_000;
	private static final String HEADER = "tick,rt_ms,dt_ms,phase,yaw_in,pitch_in,yaw_out,pitch_out,dyaw,dpitch,"
			+ "req_yaw,req_pitch,backend,mdx,mdy,quiet,steer_yaw,steer_pitch,steer_hold,commit,"
			+ "des_yaw,des_pitch,err,aim_x,aim_z,look,prog,idx,move,from,to,"
			+ "drift,fix,glance,glancing,allow_glance,complex,turn_soon,focus,"
			+ "x,y,z,og,col,speed,key_down,key_want,step_w,hold_w,ev";
	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	private final Path dir;
	private boolean enabled = true;
	private BufferedWriter writer;
	private Path file;
	private int rows;
	private int tick;
	private long taskStartNanos;
	private long lastTickNanos;
	private boolean tickOpen;
	private final StringBuilder pending = new StringBuilder();
	private final StringBuilder events = new StringBuilder();
	private final StringBuilder notes = new StringBuilder();
	private final StringBuilder line = new StringBuilder(512);

	// Per-tick values, reset in beginTick.
	private double rtMs;
	private double dtMs;
	private float yawIn;
	private float pitchIn;
	private String phase = "";
	private float reqYaw = Float.NaN;
	private float reqPitch = Float.NaN;
	private String backend = "";
	private int mdx;
	private int mdy;
	private int quiet;
	private float steerYaw = Float.NaN;
	private float steerPitch = Float.NaN;
	private int steerHold;
	private String commit = "";
	private double desYaw = Double.NaN;
	private double desPitch = Double.NaN;
	private double err = Double.NaN;
	private double aimX = Double.NaN;
	private double aimZ = Double.NaN;
	private double lookahead = Double.NaN;
	private double progress = Double.NaN;
	private int idx;
	private String move = "";
	private String from = "";
	private String to = "";
	private double drift = Double.NaN;
	private double fix = Double.NaN;
	private double glance = Double.NaN;
	private boolean glancing;
	private boolean allowGlance;
	private boolean complex;
	private double turnSoon = Double.NaN;
	private boolean focus;
	private String keyDown = "";
	private String keyWant = "";
	private double stepWeight = Double.NaN;
	private double holdWeight = Double.NaN;

	public AimTrace(Path dir) {
		this.dir = dir;
	}

	public Path directory() {
		return this.dir;
	}

	public boolean isEnabled() {
		return this.enabled;
	}

	public boolean isRecording() {
		return this.writer != null;
	}

	public boolean isTickOpen() {
		return this.tickOpen;
	}

	public Path currentFile() {
		return this.file;
	}

	public int rowsWritten() {
		return this.rows;
	}

	public void setEnabled(boolean on) {
		this.enabled = on;
	}

	/** Opens a fresh trace file for a task. Does nothing while tracing is disabled. */
	public void beginTask(String label) {
		finishTask();
		if (!this.enabled) {
			return;
		}
		try {
			Files.createDirectories(this.dir);
			String stamp = LocalDateTime.now().format(STAMP);
			Path target = this.dir.resolve("aim-" + stamp + ".csv");
			int n = 2;
			while (Files.exists(target)) {
				target = this.dir.resolve("aim-" + stamp + "-" + n++ + ".csv");
			}
			BufferedWriter w = Files.newBufferedWriter(target, StandardCharsets.UTF_8);
			w.write(HEADER);
			w.newLine();
			w.flush();
			this.writer = w;
			this.file = target;
		} catch (IOException e) {
			this.writer = null;
			this.file = null;
			return;
		}
		this.rows = 0;
		this.tick = 0;
		this.tickOpen = false;
		this.taskStartNanos = System.nanoTime();
		this.lastTickNanos = this.taskStartNanos;
		this.pending.setLength(0);
		this.events.setLength(0);
		this.notes.setLength(0);
		event("task-start " + label);
	}

	/** Flushes and closes the current trace file, if any. */
	public void finishTask() {
		if (this.writer == null) {
			return;
		}
		try {
			if (this.pending.length() > 0) {
				this.writer.write("# " + this.pending);
				this.writer.newLine();
			}
			this.writer.flush();
		} catch (IOException ignored) {
			// Closing anyway; the rows already flushed are still on disk.
		} finally {
			try {
				this.writer.close();
			} catch (IOException ignored) {
				// Nothing useful to do while closing.
			}
			this.writer = null;
			this.tickOpen = false;
			this.pending.setLength(0);
		}
	}

	/** Adds an event to this tick's row, or to the next row when no tick is open. */
	public void event(String text) {
		if (this.writer == null || text == null || text.isEmpty()) {
			return;
		}
		String clean = sanitize(text);
		StringBuilder target = this.tickOpen ? this.events : this.pending;
		if (target.length() > 0) {
			target.append(';');
		}
		target.append(clean);
	}

	/** Adds a free-text line (for example a stack trace) written after this tick's row. */
	public void note(String text) {
		if (this.writer == null || text == null || text.isEmpty()) {
			return;
		}
		String clean = text.replace("\r", "").replace("\n", " | ");
		if (this.notes.length() > 0) {
			this.notes.append(" || ");
		}
		this.notes.append(clean);
	}

	public void beginTick(float yawIn, float pitchIn) {
		if (this.writer == null) {
			return;
		}
		this.tickOpen = true;
		this.tick++;
		long now = System.nanoTime();
		this.rtMs = (now - this.taskStartNanos) / 1_000_000.0;
		this.dtMs = this.tick == 1 ? 0.0 : (now - this.lastTickNanos) / 1_000_000.0;
		this.lastTickNanos = now;
		this.yawIn = yawIn;
		this.pitchIn = pitchIn;
		this.phase = "";
		this.reqYaw = Float.NaN;
		this.reqPitch = Float.NaN;
		this.backend = "";
		this.mdx = 0;
		this.mdy = 0;
		this.quiet = 0;
		this.steerYaw = Float.NaN;
		this.steerPitch = Float.NaN;
		this.steerHold = 0;
		this.commit = "";
		this.desYaw = Double.NaN;
		this.desPitch = Double.NaN;
		this.err = Double.NaN;
		this.aimX = Double.NaN;
		this.aimZ = Double.NaN;
		this.lookahead = Double.NaN;
		this.progress = Double.NaN;
		this.idx = 0;
		this.move = "";
		this.from = "";
		this.to = "";
		this.drift = Double.NaN;
		this.fix = Double.NaN;
		this.glance = Double.NaN;
		this.glancing = false;
		this.allowGlance = false;
		this.complex = false;
		this.turnSoon = Double.NaN;
		this.focus = false;
		this.keyDown = "";
		this.keyWant = "";
		this.stepWeight = Double.NaN;
		this.holdWeight = Double.NaN;
		this.events.setLength(0);
		this.notes.setLength(0);
		if (this.pending.length() > 0) {
			this.events.append(this.pending);
			this.pending.setLength(0);
		}
	}

	public void endTick(float yawOut, float pitchOut, double x, double y, double z,
			boolean onGround, boolean collision, double speed) {
		if (this.writer == null || !this.tickOpen) {
			return;
		}
		this.tickOpen = false;
		if (this.rows >= MAX_ROWS) {
			finishTask();
			return;
		}
		double dyaw = wrap((double) yawOut - (double) this.yawIn);
		double dpitch = (double) pitchOut - (double) this.pitchIn;
		this.rows++;
		StringBuilder sb = this.line;
		sb.setLength(0);
		sb.append(this.tick).append(',');
		num(sb, this.rtMs, 1).append(',');
		num(sb, this.dtMs, 1).append(',');
		sb.append(this.phase).append(',');
		num(sb, this.yawIn, 3).append(',');
		num(sb, this.pitchIn, 3).append(',');
		num(sb, yawOut, 3).append(',');
		num(sb, pitchOut, 3).append(',');
		num(sb, dyaw, 3).append(',');
		num(sb, dpitch, 3).append(',');
		num(sb, this.reqYaw, 2).append(',');
		num(sb, this.reqPitch, 2).append(',');
		sb.append(this.backend).append(',');
		sb.append(this.mdx).append(',').append(this.mdy).append(',').append(this.quiet).append(',');
		num(sb, this.steerYaw, 2).append(',');
		num(sb, this.steerPitch, 2).append(',');
		sb.append(this.steerHold).append(',').append(this.commit).append(',');
		num(sb, this.desYaw, 2).append(',');
		num(sb, this.desPitch, 2).append(',');
		num(sb, this.err, 2).append(',');
		num(sb, this.aimX, 3).append(',');
		num(sb, this.aimZ, 3).append(',');
		num(sb, this.lookahead, 2).append(',');
		num(sb, this.progress, 3).append(',');
		sb.append(this.idx).append(',').append(this.move).append(',').append(this.from).append(',')
				.append(this.to).append(',');
		num(sb, this.drift, 3).append(',');
		num(sb, this.fix, 3).append(',');
		num(sb, this.glance, 3).append(',');
		sb.append(this.glancing ? 1 : 0).append(',');
		sb.append(this.allowGlance ? 1 : 0).append(',');
		sb.append(this.complex ? 1 : 0).append(',');
		num(sb, this.turnSoon, 1).append(',');
		sb.append(this.focus ? 1 : 0).append(',');
		num(sb, x, 3).append(',');
		num(sb, y, 3).append(',');
		num(sb, z, 3).append(',');
		sb.append(onGround ? 1 : 0).append(',');
		sb.append(collision ? 1 : 0).append(',');
		num(sb, speed, 2).append(',');
		sb.append(this.keyDown).append(',').append(this.keyWant).append(',');
		num(sb, this.stepWeight, 2).append(',');
		num(sb, this.holdWeight, 2).append(',');
		sb.append(this.events);
		try {
			this.writer.write(sb.toString());
			this.writer.newLine();
			if (this.notes.length() > 0) {
				this.writer.write("# " + this.notes);
				this.writer.newLine();
				this.notes.setLength(0);
			}
			this.writer.flush();
		} catch (IOException e) {
			finishTask();
			return;
		}
		if (this.rows >= MAX_ROWS) {
			try {
				this.writer.write("# trace row limit reached");
				this.writer.newLine();
			} catch (IOException ignored) {
				// Closing below regardless.
			}
			finishTask();
		}
	}

	public void phase(String value) {
		if (this.writer != null && value != null) {
			this.phase = value;
		}
	}

	public void request(float yaw, float pitch) {
		if (this.writer == null) {
			return;
		}
		this.reqYaw = yaw;
		this.reqPitch = pitch;
	}

	public void aimStep(String backend, int dx, int dy, int quietTicks) {
		if (this.writer == null) {
			return;
		}
		this.backend = backend == null ? "" : backend;
		this.mdx = dx;
		this.mdy = dy;
		this.quiet = quietTicks;
	}

	public void route(int idx, String move, int fx, int fy, int fz, int tx, int ty, int tz,
			double progress, double lookahead, double aimX, double aimZ) {
		if (this.writer == null) {
			return;
		}
		this.idx = idx;
		this.move = move == null ? "" : move;
		this.from = fx + " " + fy + " " + fz;
		this.to = tx + " " + ty + " " + tz;
		this.progress = progress;
		this.lookahead = lookahead;
		this.aimX = aimX;
		this.aimZ = aimZ;
	}

	public void desired(double yaw, double pitch) {
		if (this.writer == null) {
			return;
		}
		this.desYaw = yaw;
		this.desPitch = pitch;
	}

	public void error(double absYawError) {
		if (this.writer == null) {
			return;
		}
		this.err = absYawError;
	}

	public void flags(boolean complexAhead, double turnAhead) {
		if (this.writer == null) {
			return;
		}
		this.complex = complexAhead;
		this.turnSoon = turnAhead;
	}

	public void steer(float yaw, float pitch, int hold, String reason) {
		if (this.writer == null) {
			return;
		}
		this.steerYaw = yaw;
		this.steerPitch = pitch;
		this.steerHold = hold;
		this.commit = reason == null ? "" : reason;
	}

	public void gaze(double driftYaw, double fixYaw, double glanceYaw, boolean glancingNow,
			boolean glanceAllowed, boolean focusBlend) {
		if (this.writer == null) {
			return;
		}
		this.drift = driftYaw;
		this.fix = fixYaw;
		this.glance = glanceYaw;
		this.glancing = glancingNow;
		this.allowGlance = glanceAllowed;
		this.focus = focusBlend;
	}

	/** Steering weights toward the next step axis and toward a just-finished step axis. */
	public void blend(double step, double hold) {
		if (this.writer == null) {
			return;
		}
		this.stepWeight = step;
		this.holdWeight = hold;
	}

	public void keys(String down, String want) {
		if (this.writer == null) {
			return;
		}
		this.keyDown = down == null ? "" : down;
		this.keyWant = want == null ? "" : want;
	}

	/** Compact number for event text; empty for NaN. */
	public static String f(double value, int decimals) {
		if (Double.isNaN(value)) {
			return "";
		}
		return String.format(Locale.ROOT, "%." + decimals + "f", value);
	}

	private static StringBuilder num(StringBuilder sb, double value, int decimals) {
		if (Double.isNaN(value)) {
			return sb;
		}
		return sb.append(String.format(Locale.ROOT, "%." + decimals + "f", value));
	}

	private static String sanitize(String text) {
		return text.replace(',', ';').replace('\r', ' ').replace('\n', ' ');
	}

	private static double wrap(double degrees) {
		double w = degrees % 360.0;
		if (w >= 180.0) {
			w -= 360.0;
		}
		if (w < -180.0) {
			w += 360.0;
		}
		return w;
	}
}
