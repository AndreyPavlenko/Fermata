package me.aap.fermata.auto;

import static android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
import static android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION;
import static android.os.SystemClock.uptimeMillis;

import android.app.Dialog;
import android.app.Presentation;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.inspector.WindowInspector;

import androidx.annotation.NonNull;
import androidx.car.app.AppManager;
import androidx.car.app.CarAppService;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.Session;
import androidx.car.app.SessionInfo;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.car.app.validation.HostValidator;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.DefaultLifecycleObserver;
import androidx.lifecycle.LifecycleOwner;

import me.aap.fermata.R;
import me.aap.utils.log.Log;

public class FullscreenService extends CarAppService {
	@NonNull
	@Override
	public HostValidator createHostValidator() {
		return CarHostValidator.create(this);
	}

	@NonNull
	@Override
	public Session onCreateSession(@NonNull SessionInfo info) {
		return new Session() {
			@NonNull
			@Override
			public Screen onCreateScreen(@NonNull Intent intent) {
				return new AppScreen(getCarContext());
			}
		};
	}

	static final class AppScreen extends Screen implements SurfaceCallback, DefaultLifecycleObserver {
		private final Handler handler = new Handler(Looper.getMainLooper());
		private final Runnable endScroll = () -> endGesture(MotionEvent.ACTION_UP);
		private VirtualDisplay display;
		private Surface surface;
		private int width, height, dpi;
		private FullscreenUi ui;
		private boolean error;
		private float centerX, centerY, x, y;
		private View gestureTarget;
		private long downTime;

		AppScreen(CarContext context) {
			super(context);
			RailSession.observe(this);
			getLifecycle().addObserver(this);
			context.getCarService(AppManager.class).setSurfaceCallback(this);
		}

		@Override
		public void onSurfaceAvailable(@NonNull SurfaceContainer container) {
			Surface next = container.getSurface();
			if (next == null) return;
			int width = container.getWidth(), height = container.getHeight(), dpi = container.getDpi();
			if (width <= 0 || height <= 0 || dpi <= 0 || !next.isValid()) {
				if (next != surface) next.release();
				return;
			}
			if (surface != null && surface != next) surface.release();
			surface = next;
			this.width = width;
			this.height = height;
			this.dpi = dpi;
			attachSurface();
		}

		private void attachSurface() {
			try {
				boolean recovering = error;
				error = false;
				if (display == null) {
					var ctx = getCarContext();
					display = ctx.getSystemService(DisplayManager.class).createVirtualDisplay(
							"Fermata FS", width, height, dpi, surface,
							VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | VIRTUAL_DISPLAY_FLAG_PRESENTATION);
					if (display == null) throw new IllegalStateException("Virtual display unavailable");
					openUi();
				} else {
					endGesture(MotionEvent.ACTION_CANCEL);
					display.resize(width, height, dpi);
					display.setSurface(surface);
				}
				centerX = width / 2f;
				centerY = height / 2f;
				if (ui != null) {
					View root = ui.getWindow().getDecorView();
					root.requestLayout();
					root.postInvalidateOnAnimation();
				}
				if (recovering) invalidate();
			} catch (RuntimeException ex) {
				failed(ex);
			}
		}

		@Override
		public void onSurfaceDestroyed(@NonNull SurfaceContainer container) {
			// A replacement surface belongs to the same car screen, including during
			// a rail resize. Retain the presentation, fragment and WebView until onDestroy.
			endGesture(MotionEvent.ACTION_CANCEL);
			if (display != null) display.setSurface(null);
			var retired = container.getSurface();
			if (retired != null && retired != surface) retired.release();
			releaseSurface();
		}

		@Override
		public void onDestroy(@NonNull LifecycleOwner owner) {
			getCarContext().getCarService(AppManager.class).setSurfaceCallback(null);
			releaseDisplay();
			releaseSurface();
		}

		void failed(Throwable cause) {
			Log.e(cause, "Fermata FS display failed");
			error = true;
			releaseDisplay();
			invalidate();
		}

		private void retry() {
			if (surface != null && surface.isValid()) {
				attachSurface();
				return;
			}
			// The error template may have caused the host to withdraw its surface.
			error = false;
			invalidate();
			try {
				var manager = getCarContext().getCarService(AppManager.class);
				manager.setSurfaceCallback(null);
				manager.setSurfaceCallback(this);
			} catch (RuntimeException ex) {
				failed(ex);
			}
		}

		private void openUi() {
			var ctx = getCarContext();
			var presentation = new Presentation(ctx.getApplicationContext(), display.getDisplay());
			Dialog window = presentation;
			if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
				// Legacy Presentation dismisses its dialog when this display is resized.
				// Use its display-specific window manager, token and window attributes.
				// AppScreen owns the virtual display and closes the dialog on teardown.
				window = new Dialog(presentation.getContext(), android.R.style.Theme_DeviceDefault_NoActionBar_Fullscreen);
				window.getWindow().setAttributes(presentation.getWindow().getAttributes());
				window.setCanceledOnTouchOutside(false);
			}
			ui = new FullscreenUi(ctx, window, ctx::finishCarApp, this::restartUi);
			ui.open(this::failed);
		}

		private void restartUi() {
			try {
				endGesture(MotionEvent.ACTION_CANCEL);
				ui.close();
				openUi();
			} catch (RuntimeException ex) {
				failed(ex);
			}
		}

		private void releaseDisplay() {
			endGesture(MotionEvent.ACTION_CANCEL);
			if (display == null) return;
			if (ui != null) {
				ui.close();
				ui = null;
			}
			display.release();
			display = null;
		}

		private void releaseSurface() {
			if (surface != null) surface.release();
			surface = null;
		}

		private View targetAt(float px, float py) {
			if (ui == null) return null;
			View decor = ui.getWindow().getDecorView();
			if (Build.VERSION.SDK_INT >= 29) {
				var roots = WindowInspector.getGlobalWindowViews();
				int[] origin = new int[2];
				for (int i = roots.size() - 1; i >= 0; i--) {
					View root = roots.get(i);
					if (!root.isShown() || root.getDisplay() == null ||
							root.getDisplay().getDisplayId() != display.getDisplay().getDisplayId()) continue;
					root.getLocationOnScreen(origin);
					if (px >= origin[0] && py >= origin[1] && px < origin[0] + root.getWidth() &&
							py < origin[1] + root.getHeight()) return root;
				}
			}
			return decor;
		}

		private void touch(int action) {
			int[] origin = new int[2];
			gestureTarget.getLocationOnScreen(origin);
			var event = MotionEvent.obtain(downTime, uptimeMillis(), action, x - origin[0], y - origin[1], 0);
			event.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
			try {
				gestureTarget.dispatchTouchEvent(event);
			} finally {
				event.recycle();
			}
		}

		private void beginGesture(float px, float py) {
			x = px;
			y = py;
			downTime = uptimeMillis();
			gestureTarget = targetAt(px, py);
			if (gestureTarget != null) touch(MotionEvent.ACTION_DOWN);
		}

		private void endGesture(int action) {
			handler.removeCallbacks(endScroll);
			if (gestureTarget == null) return;
			touch(action);
			gestureTarget = null;
		}

		@Override
		public void onClick(float px, float py) {
			endGesture(MotionEvent.ACTION_CANCEL);
			beginGesture(px, py);
			endGesture(MotionEvent.ACTION_UP);
		}

		@Override
		public void onScroll(float dx, float dy) {
			if (gestureTarget == null) beginGesture(centerX, centerY);
			if (gestureTarget == null) return;
			x -= dx;
			y -= dy;
			touch(MotionEvent.ACTION_MOVE);
			handler.removeCallbacks(endScroll);
			handler.postDelayed(endScroll, 180);
		}

		@NonNull
		@Override
		public Template onGetTemplate() {
			if (error) {
				return RailSession.message(this, getCarContext().getString(R.string.fullscreen_display_error), this::retry);
			}
			var back = new Action.Builder().setIcon(new CarIcon.Builder(
					IconCompat.createWithResource(getCarContext(), R.drawable.car_control_back)).build())
					.setOnClickListener(() -> {
						if (ui != null) ui.back();
					}).build();
			return new NavigationTemplate.Builder()
					.setActionStrip(RailSession.actions(this, back))
					.setMapActionStrip(new ActionStrip.Builder().addAction(Action.PAN).build()).build();
		}
	}
}
