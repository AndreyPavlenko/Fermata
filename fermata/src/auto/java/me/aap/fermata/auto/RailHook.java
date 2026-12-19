package me.aap.fermata.auto;

import android.app.Application;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.graphics.Rect;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

import static de.robv.android.xposed.XposedHelpers.findAndHookMethod;

/** Loaded into Gearhead by Xposed. Keep all host mutations on its UI thread. */
final class RailHook {
	private static final Handler main = new Handler(Looper.getMainLooper());
	private static RailLayout layout;
	private static final Runnable expired = () -> update(null, false, false, 100, false);
	private static ProjectionRegions regions;

	private static void update(ResultReceiver receiver, boolean collapsed, boolean fully, int radius, boolean inAppControl) {
		layout.update(inAppControl ? null : receiver, collapsed);
		if (regions != null) regions.setAppearance(receiver != null && collapsed, fully, radius);
	}

	static void install() {
		findAndHookMethod(Instrumentation.class, "callApplicationOnCreate", Application.class, new XC_MethodHook() {
			@Override
			protected void beforeHookedMethod(MethodHookParam param) {
				Context app = (Application) param.args[0];
				if (!RailSession.HOST.equals(app.getPackageName())) return;
				try {
					int version = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionCode;
					var profile = RailProfile.forHost(app, version);
					if (profile == null) return;
					regions = profile.regions;
					layout = new RailLayout(profile.rail);
					installControlOpacity(app.getClassLoader(), profile);
					var controller = regions;
					XposedBridge.hookMethod(controller.cornerRadius, new XC_MethodHook() {
						// AA can delegate from one window role to another through this same method.
						private final ThreadLocal<MethodHookParam> outer = new ThreadLocal<>();

						@Override
						protected void beforeHookedMethod(MethodHookParam param) {
							if (outer.get() == null) outer.set(param);
						}

						@Override
						protected void afterHookedMethod(MethodHookParam param) throws Throwable {
							if (outer.get() != param) return;
							outer.remove();
							if (param.hasThrowable()) return;
							int original = (int) param.getResult();
							int scaled = controller.windowRadius(param.thisObject, param.args[0], original);
							if (scaled != original) param.setResult(scaled);
						}
					});
					XposedBridge.hookMethod(controller.rebuild, new XC_MethodHook() {
						@Override
						protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
							controller.beforeRebuild(param.thisObject, (Rect) param.args[0]);
						}
					});
					XposedBridge.hookMethod(controller.disconnect, new XC_MethodHook() {
						@Override
						protected void beforeHookedMethod(MethodHookParam param) {
							controller.disconnected(param.thisObject);
						}
					});
				} catch (Exception | LinkageError err) {
					XposedBridge.log(err);
					return;
				}
				var receiver = new BroadcastReceiver() {
					@Override
					public void onReceive(Context ctx, Intent intent) {
						if (ModuleProbe.ACTION.equals(intent.getAction())) {
							ResultReceiver reply = intent.getParcelableExtra(ModuleProbe.REPLY);
							if (reply != null) reply.send(ModuleProbe.READY, null);
							return;
						}
						ResultReceiver toggle = intent.getParcelableExtra("toggle");
						main.removeCallbacks(expired);
						int radius = intent.getIntExtra("cornerRadiusPercent", intent.getBooleanExtra("square", false) ? 0 : 100);
						update(toggle, intent.getBooleanExtra("collapsed", false),
								intent.getBooleanExtra("hideCompletely", false), radius, intent.getBooleanExtra("inAppControl", false));
						if (toggle != null) toggle.send(RailSession.HOST_READY, null);
						if (toggle != null || radius != 100) main.postDelayed(expired, 10000);
					}
				};
				var filter = new IntentFilter(RailSession.ACTION);
				filter.addAction(ModuleProbe.ACTION);
				if (Build.VERSION.SDK_INT >= 33)
					app.registerReceiver(receiver, filter, RailSession.PERMISSION, main, Context.RECEIVER_EXPORTED);
				else {
					// Older Android versions use the sender signature permission for cross-app delivery.
					//noinspection UnspecifiedRegisterReceiverFlag
					app.registerReceiver(receiver, filter, RailSession.PERMISSION, main);
				}
			}
		});
		findAndHookMethod(LayoutInflater.class, "inflate", int.class, ViewGroup.class, boolean.class,
				new XC_MethodHook() {
			@Override
			protected void afterHookedMethod(MethodHookParam param) {
				if (regions == null || param.hasThrowable() || !(param.getResult() instanceof View result)) return;
				try {
					var resources = result.getResources();
					int id = (int) param.args[0];
					if (!RailSession.HOST.equals(resources.getResourcePackageName(id))) return;
					String name = resources.getResourceEntryName(id);
					var profile = regions.profile;
					boolean vertical = name.equals(profile.verticalPanel);
					if (!vertical && !name.equals(profile.horizontalPanel) && !name.equals(profile.rightHandPanel)) return;
					View root = result;
					if ((boolean) param.args[2] && result == param.args[1] && result instanceof ViewGroup parent
							&& parent.getChildCount() != 0) root = parent.getChildAt(parent.getChildCount() - 1);
					View target = root;
					Runnable track = () -> {
						if (target instanceof FrameLayout frame) layout.panel(frame, vertical);
					};
					if (Looper.myLooper() == main.getLooper()) track.run();
					else main.post(track);
				} catch (RuntimeException err) {
					XposedBridge.log(err);
				}
			}
		});
	}
	// AA paints the floating circle separately from the icon supplied by Fermata.
	private static void installControlOpacity(ClassLoader loader, RailProfile profile) {
		try {
			Class<?> button = loader.loadClass(profile.name("buttonView",
					"com.google.android.apps.auto.components.apphost.view.widgets.common.ActionButtonView"));
			Class<?> model = loader.loadClass(profile.name("buttonModel"));
			var bind = button.getDeclaredMethod(profile.name("buttonBind", "a"), loader.loadClass(profile.name("buttonContext")), model, loader.loadClass(profile.name("buttonStyle")));
			var carIcon = model.getField(profile.name("buttonIcon", "e"));
			var icon = carIcon.getType().getDeclaredMethod(profile.name("iconGetter", "getIcon"));
			// IconCompat stores a resource icon's fully qualified resource name here.
			var value = icon.getReturnType().getDeclaredField(profile.name("iconValue", "c"));
			value.setAccessible(true);
			String prefix = me.aap.fermata.BuildConfig.APPLICATION_ID + ":drawable/";
			var controls = java.util.Set.of(prefix + "car_control_menu", prefix + "car_control_home", prefix + "car_control_back", prefix + "aa_rail");
			XposedBridge.hookMethod(bind, new XC_MethodHook() {
				private final java.util.WeakHashMap<android.graphics.drawable.Drawable, Integer> previous = new java.util.WeakHashMap<>();

				@Override
				protected void beforeHookedMethod(MethodHookParam param) {
					var background = ((View) param.thisObject).getBackground();
					Integer alpha = previous.remove(background);
					if (alpha != null) background.setAlpha(alpha);
				}

				@Override
				protected void afterHookedMethod(MethodHookParam param) throws Throwable {
					if (param.hasThrowable()) return;
					Object source = carIcon.get(param.args[1]);
					Object compat = source == null ? null : icon.invoke(source);
					if (compat == null || !(value.get(compat) instanceof String name) || !controls.contains(name)) return;
					var background = ((View) param.thisObject).getBackground();
					if (background == null) return;
					background.mutate();
					int alpha = background.getAlpha();
					previous.put(background, alpha);
					background.setAlpha(Math.round(alpha * 0.5f));
				}
			});
		} catch (ReflectiveOperationException | RuntimeException | LinkageError err) {
			XposedBridge.log(err);
		}
	}

}
