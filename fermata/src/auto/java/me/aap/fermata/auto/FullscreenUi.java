package me.aap.fermata.auto;

import android.app.Dialog;
import android.content.Intent;
import android.content.Context;
import android.os.Handler;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.ScreenManager;
import androidx.car.app.model.Action;
import androidx.car.app.model.SearchTemplate;
import androidx.car.app.model.Template;
import com.google.android.material.textfield.TextInputEditText;
import android.os.Looper;
import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;

import androidx.annotation.NonNull;
import androidx.fragment.app.FragmentController;
import androidx.fragment.app.FragmentHostCallback;
import androidx.fragment.app.FragmentManager;

import java.util.function.Consumer;

import me.aap.fermata.media.service.FermataMediaServiceConnection;
import me.aap.fermata.ui.activity.FermataActivity;
import me.aap.fermata.ui.activity.MainActivityDelegate;
import me.aap.utils.async.FutureSupplier;
import me.aap.utils.function.Supplier;

import static me.aap.utils.async.Completed.completed;
import static me.aap.utils.async.Completed.failed;

/** Hosts Fermata's views and fragments in a window on the car surface. */
final class FullscreenUi extends ContextThemeWrapper implements FermataActivity {
	private final Dialog presentation;
	private final CarContext car;
	private Screen keyboard;
	private final Runnable finishSession;
	private final Runnable restartUi;
	private final FragmentController fragments;
	private FermataMediaServiceConnection connection;
	private Delegate delegate;
	private boolean closed;

	FullscreenUi(CarContext car, Dialog presentation, Runnable finishSession, Runnable restartUi) {
		super(presentation.getContext(), 0);
		this.car = car;
		this.presentation = presentation;
		this.finishSession = finishSession;
		this.restartUi = restartUi;
		MainActivityDelegate.setTheme(this, true);
		fragments = FragmentController.createController(new FragmentHostCallback<FullscreenUi>(
				this, new Handler(Looper.getMainLooper()), 0) {
			@Override
			public FullscreenUi onGetHost() {
				return FullscreenUi.this;
			}

			@NonNull
			@Override
			public LayoutInflater onGetLayoutInflater() {
				// Each fragment installs its own child FragmentManager factory on its inflater.
				return LayoutInflater.from(FullscreenUi.this).cloneInContext(FullscreenUi.this);
			}

			@Override
			public View onFindViewById(int id) {
				return findViewById(id);
			}
		});
	}

	void open(Consumer<Throwable> failure) {
		presentation.show();
		fragments.attachHost(null);
		fragments.dispatchCreate();
		FermataMediaServiceConnection.connect(this).main().onCompletion((c, err) -> {
			if (closed) {
				if (c != null) c.disconnect();
				return;
			}
			if (err != null) {
				failure.accept(err);
				return;
			}
			connection = c;
			try {
				delegate = new Delegate(c);
				delegate.onActivityCreate(null);
				fragments.dispatchActivityCreated();
				fragments.dispatchStart();
				fragments.dispatchResume();
				delegate.onActivityResume();
			} catch (RuntimeException ex) {
				failure.accept(ex);
			}
		});
	}

	void back() {
		if (delegate != null) delegate.onBackPressed();
	}

	void close() {
		if (closed) return;
		closed = true;
		if (delegate != null) delegate.pause();
		if (connection != null && connection.isConnected())
			connection.getMediaSessionCallback().onCarScreenLeft();
		if (presentation.isShowing()) {
			fragments.dispatchDestroy();
			presentation.dismiss();
		}
		if (delegate != null) delegate.onActivityDestroy();
		if (connection != null) connection.disconnect();
	}

	@Override
	public FutureSupplier<MainActivityDelegate> getActivityDelegate() {
		return completed(delegate);
	}

	@Override
	public Window getWindow() {
		return presentation.getWindow();
	}

	@Override
	public View getCurrentFocus() {
		return getWindow().getCurrentFocus();
	}

	@NonNull
	@Override
	public FragmentManager getSupportFragmentManager() {
		return fragments.getSupportFragmentManager();
	}

	@Override
	public void setContentView(int layout) {
		ViewGroup content = getWindow().findViewById(android.R.id.content);
		presentation.setContentView(LayoutInflater.from(this).inflate(layout, content, false));
	}

	@Override
	public <T extends View> T findViewById(int id) {
		return presentation.findViewById(id);
	}

	@Override
	public void recreate() {
		delegate.recreate();
	}

	@Override
	public void finish() {
		finishSession.run();
	}

	@Override
	public boolean isFinishing() {
		return closed;
	}

	@Override
	public EditText startInput(TextWatcher watcher) {
		if (keyboard != null || closed) return null;
		EditText field = new EditText(this);
		// The WebView supplies its initial text and editor listener immediately after this returns.
		new Handler(Looper.getMainLooper()).post(() -> {
			if (closed || keyboard != null) return;
			field.addTextChangedListener(watcher);
			edit(field, () -> field.onEditorAction(EditorInfo.IME_ACTION_SEARCH));
		});
		return field;
	}

	@Override
	public EditText createEditText(Context context) {
		EditText field = new TextInputEditText(context);
		field.setShowSoftInputOnFocus(false);
		// The AA editor owns focus. Keep the first tap available to the click listener.
		field.setFocusableInTouchMode(false);
		field.setOnClickListener(v -> edit(field, () -> {
			field.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER));
			field.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER));
		}));
		return field;
	}

	private void edit(EditText field, Runnable submit) {
		if (closed || keyboard != null) return;
		String initial = field.getText().toString();
		keyboard = new Screen(car) {
			@NonNull
			@Override
			public Template onGetTemplate() {
				return new SearchTemplate.Builder(new SearchTemplate.SearchCallback() {
					@Override
					public void onSearchSubmitted(@NonNull String text) {
						setResult(text);
						finish();
					}
				}).setHeaderAction(Action.BACK).setInitialSearchText(initial)
						.setShowKeyboardByDefault(true).build();
			}
		};
		RailSession.observe(keyboard, true);
		car.getCarService(ScreenManager.class).pushForResult(keyboard, result -> {
			keyboard = null;
			if (!closed && result instanceof String text) {
				field.setText(text);
				submit.run();
			}
		});
	}

	@Override
	public boolean usesHostKeyboard() {
		return true;
	}

	@Override
	public boolean isInputActive() {
		return keyboard != null;
	}

	@Override
	public void stopInput() {
		if (keyboard != null) keyboard.finish();
	}

	@Override
	public boolean isCarActivity() {
		return true;
	}

	@Override
	public void setRequestedOrientation(int orientation) {
		// The host determines the surface dimensions.
	}

	@Override
	public Intent getIntent() {
		return new Intent(Intent.ACTION_MAIN);
	}

	@Override
	public FutureSupplier<Intent> startActivityForResult(Supplier<Intent> intent) {
		return failed(new UnsupportedOperationException("The car presentation cannot receive activity results"));
	}

	@Override
	public FutureSupplier<int[]> checkPermissions(String... perms) {
		int[] results = new int[perms.length];
		for (int i = 0; i < perms.length; i++) results[i] = checkSelfPermission(perms[i]);
		return completed(results);
	}

	private final class Delegate extends MainActivityDelegate {
		Delegate(FermataMediaServiceConnection connection) {
			super(FullscreenUi.this, connection.createBinder());
		}

		void pause() {
			onActivityPause();
		}

		@Override
		public void restart() {
			getHandler().post(() -> {
				if (!closed) restartUi.run();
			});
		}

		@Override
		public boolean isFullScreen() {
			return true;
		}

		@Override
		public void keepScreenOn(boolean on) {}

		@Override
		public void setBrightness(int brightness) {}
	}
}
