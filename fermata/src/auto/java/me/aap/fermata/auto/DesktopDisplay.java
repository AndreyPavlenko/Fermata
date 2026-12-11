package me.aap.fermata.auto;

import android.content.Context;
import android.content.ComponentName;

import me.aap.fermata.BuildConfig;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.SystemClock;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Method;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

// Instantiated only by the user-authorized Shizuku process. No display ID, package name
// or command is accepted from the car host.
public final class DesktopDisplay extends IDesktopDisplay.Stub {
	private static final int TRUSTED_DISPLAY = 1 << 10;
	private static final int DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
	private final Context shell;
	private VirtualDisplay display;
	private Surface output;
	private int width, height, densityDpi;
	private long downTime;
	private boolean homePending;
	private float lastX, lastY;
	private Object inputManager;
	private Method inject, setDisplayId;
	private final Method getSurfaceId = findSurfaceId();
	private long outputId;

	// Resolve this platform API only in the Shizuku user service. Binder creates a
	// fresh Java Surface wrapper for each callback, even for the same producer.
	private static Method findSurfaceId() {
		try {
			return Class.forName("android.hardware.camera2.utils.SurfaceUtils")
					.getMethod("getSurfaceId", Surface.class);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

	private long surfaceId(Surface surface) {
		if (getSurfaceId == null || surface == null) return 0;
		try {
			return (long) getSurfaceId.invoke(null, surface);
		} catch (ReflectiveOperationException | RuntimeException e) {
			return 0;
		}
	}

	public DesktopDisplay(Context context) throws PackageManager.NameNotFoundException {
		shell = context.createPackageContext("com.android.shell", 0);
	}

	@Override
	public synchronized int attach(Surface next, int w, int h, int dpi) {
		long token = Binder.clearCallingIdentity();
		try {
			if (next == null || !next.isValid() || w <= 0 || h <= 0 || dpi <= 0)
				throw new IllegalArgumentException("Invalid desktop surface");
			long nextId = surfaceId(next);
			if (display != null && !display.getDisplay().isValid()) close();
			boolean replace = output == null || nextId == 0 || outputId != nextId;
			if (display == null) {
				int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC |
						DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY |
						DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION | TRUSTED_DISPLAY | DESTROY_CONTENT_ON_REMOVAL;
				// The Shizuku shell service uses privileged display flags outside the SDK flag list.
				//noinspection WrongConstant
				display = shell.getSystemService(DisplayManager.class)
						.createVirtualDisplay("Fermata Desktop", w, h, dpi, next, flags);
				if (display == null) throw new IllegalStateException("No desktop display");
				openLauncher(!homePending);
				homePending = false;
			} else {
				if (width != w || height != h || densityDpi != dpi) display.resize(w, h, dpi);
				if (replace) display.setSurface(next);
				if (homePending) {
					openLauncher(false);
					homePending = false;
				}
			}
			// VirtualDisplay retains the Java Surface passed to setSurface. Keep
			// that wrapper alive when only the size or density changed.
			if (replace) {
				if (output != null) output.release();
				output = next;
			}
			outputId = nextId;
			width = w;
			height = h;
			densityDpi = dpi;
			return display.getDisplay().getDisplayId();
		} catch (RuntimeException ex) {
			close();
			throw ex;
		} finally {
			if (next != null && next != output) next.release();
			Binder.restoreCallingIdentity(token);
		}
	}

	@Override
	public synchronized void showLauncher() {
		if (output == null) homePending = true;
		else openLauncher(false);
	}

	private void openLauncher(boolean sessionStart) {
		if (display == null) return;
		var target = new ComponentName(BuildConfig.APPLICATION_ID, DesktopLauncherActivity.class.getName());
		command("/system/bin/am", "start", "--user", "current", "--display", id(),
				"-d", "fermata-desktop://launcher/" + id(), "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", "-n", target.flattenToString(),
				"--ez", LauncherActivity.SESSION_START, Boolean.toString(sessionStart));
	}

	@Override
	public synchronized void touch(int action, float x, float y) {
		if (display == null || output == null || !Float.isFinite(x) || !Float.isFinite(y)) return;
		if (action != MotionEvent.ACTION_DOWN && action != MotionEvent.ACTION_MOVE &&
				action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL) return;
		if (action != MotionEvent.ACTION_DOWN && downTime == 0) return;
		long identity = Binder.clearCallingIdentity();
		try {
			if (inject == null) {
				// These system APIs are called in the user-authorized Shizuku service.
				var manager = Class.forName(android.os.Build.VERSION.SDK_INT >= 34
						? "android.hardware.input.InputManagerGlobal" : "android.hardware.input.InputManager");
				inputManager = manager.getMethod("getInstance").invoke(null);
				setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
				inject = manager.getMethod("injectInputEvent", InputEvent.class, int.class);
			}
			long now = SystemClock.uptimeMillis();
			if (action == MotionEvent.ACTION_DOWN) downTime = now;
			lastX = Math.max(0, Math.min(width - 1, x));
			lastY = Math.max(0, Math.min(height - 1, y));
			var event = MotionEvent.obtain(downTime, now, action, lastX, lastY, 0);
			try {
				event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
				setDisplayId.invoke(event, display.getDisplay().getDisplayId());
				if (!Boolean.TRUE.equals(inject.invoke(inputManager, event, 2)))
					throw new IllegalStateException("Desktop touch rejected");
			} finally {
				event.recycle();
			}
		} catch (ReflectiveOperationException ex) {
			throw new IllegalStateException("Desktop touch unavailable", ex);
		} finally {
			if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) downTime = 0;
			Binder.restoreCallingIdentity(identity);
		}
	}

	@Override
	public synchronized boolean hasActiveOutput() {
		long token = Binder.clearCallingIdentity();
		try {
			return display != null && display.getDisplay().isValid() && output != null
					&& output.isValid() && display.getDisplay().getState() != Display.STATE_OFF;
		} finally {
			Binder.restoreCallingIdentity(token);
		}
	}

	@Override
	public synchronized void detachSurface() {
		if (display == null || output == null) return;
		try {
			if (downTime != 0) touch(MotionEvent.ACTION_CANCEL, lastX, lastY);
		} finally {
			display.setSurface(null);
			output.release();
			output = null;
		}
	}

	@Override
	public synchronized boolean detachIfCurrent(Surface removed) {
		try {
			if (output == null || outputId == 0 || surfaceId(removed) != outputId) return false;
			detachSurface();
			return true;
		} finally {
			if (removed != null && removed != output) removed.release();
		}
	}

	private String id() {
		int id = display.getDisplay().getDisplayId();
		if (id <= 0) throw new IllegalStateException("Invalid desktop display ID");
		return Integer.toString(id);
	}

	@Override
	public synchronized void tap(float x, float y) {
		if (display != null && x >= 0 && x < width && y >= 0 && y < height)
			command("/system/bin/input", "touchscreen", "-d", id(), "tap", Float.toString(x), Float.toString(y));
	}

	@Override
	public synchronized void back() {
		if (display != null) command("/system/bin/input", "-d", id(), "keyevent", "KEYCODE_BACK");
	}

	private static void command(String... args) {
		Process proc;
		try {
			proc = new ProcessBuilder(args).redirectErrorStream(true).start();
		} catch (IOException ex) {
			throw new IllegalStateException(ex);
		}

		// Reading stdout can block even before waitFor, so time both together.
		var result = new FutureTask<Void>(() -> {
			var out = new StringBuilder();
			try (var reader = new BufferedReader(new InputStreamReader(proc.getInputStream()))) {
				String line;
				while ((line = reader.readLine()) != null) out.append(line).append('\n');
			}
			if (proc.waitFor() != 0 || out.indexOf("Error") >= 0 || out.indexOf("Exception") >= 0)
				throw new IllegalStateException(out.toString());
			return null;
		});
		var worker = new Thread(result, "Fermata desktop command");
		worker.setDaemon(true);
		worker.start();
		try {
			result.get(10, TimeUnit.SECONDS);
		} catch (TimeoutException ex) {
			throw new IllegalStateException("Desktop command timed out: " + args[0], ex);
		} catch (ExecutionException ex) {
			throw new IllegalStateException(ex.getCause());
		} catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		} finally {
			if (proc.isAlive()) proc.destroyForcibly();
			result.cancel(true);
		}
	}

	@Override
	public synchronized void close() {
		homePending = false;
		downTime = 0;
		if (display != null) display.release();
		if (output != null) output.release();
		display = null;
		output = null;
	}

	@Override
	public void destroy() {
		close();
		System.exit(0);
	}
}
