package com.fuku.floating;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Adds an in-window title bar and resize handle to activities whose manifest theme
 * is based on a floating Dialog theme. No SYSTEM_ALERT_WINDOW or external window
 * manager is used for the app window; minimize uses a separate overlay bubble.
 */
public final class FloatingWindow implements Application.ActivityLifecycleCallbacks {
    private static final String PREFS = "fuku_floating";
    private static final String BOUNDS_PREFIX = "bounds.";
    private static final Object LOCK = new Object();
    private static final Set<Activity> INSTALLED =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());
    private static final Map<Activity, View> DECORATIONS = new WeakHashMap<>();
    private static final Map<Activity, ViewTreeObserver.OnGlobalLayoutListener> LAYOUT_LISTENERS =
            new WeakHashMap<>();
    private static final Map<Activity, Integer> INSTALL_RETRIES = new WeakHashMap<>();
    private static final Set<Activity> LIVE_ACTIVITIES =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());
    private static final Set<Activity> RESUMED_ACTIVITIES =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());
    private static final Map<Activity, int[]> LAST_GOOD_BOUNDS = new WeakHashMap<>();
    private static final int MAX_INSTALL_RETRIES = 20;
    private static boolean callbacksRegistered;
    private static boolean startupStateRead;
    private static boolean previousRunDirty;

    private static final class DecorationState {
        final View bar;
        final FrameLayout contentHost;
        View appRoot;
        final ViewGroup.LayoutParams decorLayoutParams;
        int lastScreenWidth;
        int lastScreenHeight;

        DecorationState(View bar, FrameLayout contentHost, View appRoot,
                        ViewGroup.LayoutParams decorLayoutParams, DisplayMetrics metrics) {
            this.bar = bar;
            this.contentHost = contentHost;
            this.appRoot = appRoot;
            this.decorLayoutParams = decorLayoutParams;
            this.lastScreenWidth = metrics.widthPixels;
            this.lastScreenHeight = metrics.heightPixels;
        }
    }

    private FloatingWindow() {}

    public static void install(Application app) {
        if (app == null) return;
        synchronized (LOCK) {
            if (callbacksRegistered) return;
            callbacksRegistered = true;
        }
        app.registerActivityLifecycleCallbacks(new FloatingWindow());
    }

    /**
     * Restore the app's real theme before the Activity's own onCreate runs.
     * AppCompat validates its theme during onCreate, so onActivityCreated/Started
     * are too late. This callback exists from API 29; older devices are not
     * given the dialog theme during clone building.
     */
    @Override public void onActivityPreCreated(Activity activity, Bundle state) {
        // Apply non-modal behavior before Android attaches the Activity window.
        // Setting this only in onActivityStarted can be too late on some builds:
        // the initial window may already have been registered as touch-modal.
        try {
            Window window = activity.getWindow();
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND
                    | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH);
            window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
            activity.setFinishOnTouchOutside(false);
            WindowManager.LayoutParams params = window.getAttributes();
            params.dimAmount = 0f;
            window.setAttributes(params);
        } catch (Throwable error) {
            android.util.Log.e("FukuFloating", "Could not configure non-modal window before creation", error);
        }

        try {
            android.content.pm.ActivityInfo info = activity.getPackageManager()
                    .getActivityInfo(activity.getComponentName(),
                            android.content.pm.PackageManager.GET_META_DATA);
            Bundle metadata = info.metaData;
            if (metadata == null) return;
            int originalTheme = metadata.getInt("com.fuku.floating.ORIGINAL_THEME", 0);
            if (originalTheme != 0) {
                activity.setTheme(originalTheme);
                android.util.Log.d("FukuFloating", "Restored original activity theme: "
                        + activity.getComponentName().flattenToShortString());
            }
        } catch (Throwable error) {
            android.util.Log.e("FukuFloating", "Could not restore original activity theme", error);
        }
    }

    @Override public void onActivityStarted(final Activity activity) {
        applyFloatingOrientationPolicy(activity);
        configureNonModalWindow(activity);
        installRaiseOnTouch(activity);
        markRunDirty(activity);
        synchronized (LOCK) {
            LIVE_ACTIVITIES.add(activity);
        }
        final View decor = activity.getWindow().getDecorView();
        decor.post(new Runnable() {
            @Override public void run() {
                if (!activity.isFinishing() && !activity.isDestroyed()) setup(activity);
            }
        });
    }

    @Override public void onActivityStopped(Activity activity) { saveBounds(activity); }
    @Override public void onActivityPaused(Activity activity) {
        synchronized (LOCK) { RESUMED_ACTIVITIES.remove(activity); }
        saveBounds(activity);
    }

    /**
     * Floating clone activities with no manifest orientation must follow the
     * user's display orientation. Some devices otherwise resolve a floating
     * activity to portrait after its first layout/configuration pass. Keep any
     * explicit orientation declared by the original app unchanged.
     */
    private void applyFloatingOrientationPolicy(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            android.content.pm.ActivityInfo info = activity.getPackageManager()
                    .getActivityInfo(activity.getComponentName(), 0);
            if (info.screenOrientation == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                activity.setRequestedOrientation(
                        android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER);
            }
        } catch (Throwable error) {
            android.util.Log.w("FukuFloating", "Could not apply floating orientation policy", error);
        }
    }
    @Override public void onActivityCreated(Activity activity, Bundle state) {
        synchronized (LOCK) {
            LIVE_ACTIVITIES.add(activity);
        }
    }
    @Override public void onActivityResumed(Activity activity) {
        synchronized (LOCK) { RESUMED_ACTIVITIES.add(activity); }
        applyFloatingOrientationPolicy(activity);
        configureNonModalWindow(activity);
        FloatingBubble.hide(activity.getTaskId());
    }
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}

    @Override public void onActivityDestroyed(Activity activity) {
        if (activity.isFinishing()) FloatingBubble.hide(activity.getTaskId());
        View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        synchronized (LOCK) {
            ViewTreeObserver.OnGlobalLayoutListener listener = LAYOUT_LISTENERS.remove(activity);
            if (listener != null && decor != null) {
                ViewTreeObserver observer = decor.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnGlobalLayoutListener(listener);
            }
            INSTALLED.remove(activity);
            DECORATIONS.remove(activity);
            INSTALL_RETRIES.remove(activity);
            LIVE_ACTIVITIES.remove(activity);
            RESUMED_ACTIVITIES.remove(activity);
            LAST_GOOD_BOUNDS.remove(activity);
            if (activity.isFinishing() && LIVE_ACTIVITIES.isEmpty()) {
                markRunClean(activity);
                startupStateRead = false;
            }
        }
    }


    /**
     * When this clone is visible but not the resumed (top) one, a touch on it
     * raises its task to the front instead of reaching the app. The first touch
     * is swallowed so it cannot click something by accident.
     */
    private static void installRaiseOnTouch(final Activity activity) {
        try {
            Window window = activity.getWindow();
            Window.Callback current = window.getCallback();
            if (current == null) return;
            if (Proxy.isProxyClass(current.getClass())
                    && Proxy.getInvocationHandler(current) instanceof RaiseOnTouchHandler) {
                return;
            }
            Window.Callback proxy = (Window.Callback) Proxy.newProxyInstance(
                    activity.getClassLoader(),
                    new Class<?>[] { Window.Callback.class },
                    new RaiseOnTouchHandler(activity, current));
            window.setCallback(proxy);
        } catch (Throwable error) {
            android.util.Log.w("FukuFloating", "Could not install raise-on-touch", error);
        }
    }

    /** True when any Activity of this clone's process is the resumed one. */
    private static boolean anyResumed() {
        synchronized (LOCK) { return !RESUMED_ACTIVITIES.isEmpty(); }
    }

    private static boolean raiseToFront(Activity activity) {
        try {
            ActivityManager am = (ActivityManager) activity.getSystemService(Context.ACTIVITY_SERVICE);
            am.moveTaskToFront(activity.getTaskId(), 0);
            return true;
        } catch (Throwable error) {
            android.util.Log.w("FukuFloating", "moveTaskToFront failed", error);
            return false;
        }
    }

    private static final class RaiseOnTouchHandler implements InvocationHandler {
        private final Activity activity;
        private final Window.Callback target;
        private boolean swallowGesture;

        RaiseOnTouchHandler(Activity activity, Window.Callback target) {
            this.activity = activity;
            this.target = target;
        }

        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if ("dispatchTouchEvent".equals(method.getName()) && args != null && args.length == 1
                    && args[0] instanceof MotionEvent) {
                MotionEvent event = (MotionEvent) args[0];
                int action = event.getActionMasked();
                // Only when nothing in this process is resumed: a second Activity of the
                // same game (splash, ads, login) on top must not make the first one
                // swallow every touch.
                if (action == MotionEvent.ACTION_DOWN && !anyResumed()
                        && !activity.isFinishing() && raiseToFront(activity)) {
                    swallowGesture = true;
                    return Boolean.TRUE;
                }
                if (swallowGesture) {
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                        swallowGesture = false;
                    }
                    return Boolean.TRUE;
                }
            }
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException error) {
                throw error.getCause() != null ? error.getCause() : error;
            }
        }
    }

    /**
     * Keep the floating Activity non-modal so taps outside its actual window
     * can be routed by Android to the window underneath it.
     */
    private static void configureNonModalWindow(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            Window window = activity.getWindow();
            final int passThroughFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
            final int removedFlags = WindowManager.LayoutParams.FLAG_DIM_BEHIND
                    | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
            window.clearFlags(removedFlags);
            window.setFlags(passThroughFlags, passThroughFlags);
            // Dialog themes default to "close on touch outside"; that would finish the
            // clone whenever the user taps the area around the floating window.
            activity.setFinishOnTouchOutside(false);
            WindowManager.LayoutParams params = window.getAttributes();
            params.flags = (params.flags | passThroughFlags) & ~removedFlags;
            params.dimAmount = 0f;
            window.setAttributes(params);
        } catch (Throwable error) {
            android.util.Log.w("FukuFloating", "Could not keep floating window non-modal", error);
        }
    }

    private void setup(final Activity activity) {
        final View decorView = activity.getWindow().getDecorView();
        if (!(decorView instanceof ViewGroup)) {
            android.util.Log.w("FukuFloating", "Cannot install title bar: decor is not a ViewGroup");
            return;
        }
        final ViewGroup decor = (ViewGroup) decorView;

        synchronized (LOCK) {
            if (INSTALLED.contains(activity)) return;
            if (LAYOUT_LISTENERS.containsKey(activity)) return;
        }

        final ViewTreeObserver.OnGlobalLayoutListener listener =
                new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                try {
                    handleLayout();
                } catch (Throwable error) {
                    android.util.Log.w("FukuFloating", "Layout watcher failed", error);
                }
            }

            private void handleLayout() {
                if (activity.isFinishing() || activity.isDestroyed()) return;

                final View wrapper;
                synchronized (LOCK) {
                    wrapper = DECORATIONS.get(activity);
                }
                if (wrapper == null) {
                    try {
                        installDecoration(activity, decor);
                    } catch (Throwable error) {
                        android.util.Log.w("FukuFloating", "Title-bar installation attempt failed", error);
                        recordInstallRetry(activity, decor, "installation exception");
                    }
                    return;
                }

                Object tag = wrapper.getTag();
                if (!(tag instanceof DecorationState)) return;
                DecorationState state = (DecorationState) tag;

                if (wrapper.getParent() != decor) {
                    // The cloned app may rebuild its decor content after startup.
                    // Adopt that current root before restoring our decoration, rather
                    // than putting an obsolete app view back on top of the new one.
                    View currentRoot = decor.getChildCount() > 0 ? decor.getChildAt(0) : null;
                    if (currentRoot != null && currentRoot != wrapper
                            && currentRoot != state.contentHost
                            && currentRoot != state.bar) {
                        if (currentRoot.getParent() instanceof ViewGroup
                                && currentRoot.getParent() != state.contentHost) {
                            ((ViewGroup) currentRoot.getParent()).removeView(currentRoot);
                        }
                        if (currentRoot.getParent() == null
                                && currentRoot != state.contentHost) {
                            if (state.appRoot != null && state.appRoot.getParent() == state.contentHost) {
                                state.contentHost.removeView(state.appRoot);
                            }
                            state.contentHost.addView(currentRoot, 0, new FrameLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT));
                            state.appRoot = currentRoot;
                        }
                    }

                    if (wrapper.getParent() instanceof ViewGroup) {
                        ((ViewGroup) wrapper.getParent()).removeView(wrapper);
                    }
                    if (wrapper.getParent() == null) {
                        decor.addView(wrapper, 0, state.decorLayoutParams);
                    }
                }

                if (state.bar.getParent() != wrapper) {
                    if (state.bar.getParent() instanceof ViewGroup) {
                        ((ViewGroup) state.bar.getParent()).removeView(state.bar);
                    }
                    ((LinearLayout) wrapper).addView(state.bar, 0, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Math.round(
                                    38 * activity.getResources().getDisplayMetrics().density)));
                }
                if (state.bar.getVisibility() != View.VISIBLE) {
                    state.bar.setVisibility(View.VISIBLE);
                }

                WindowManager.LayoutParams live = activity.getWindow().getAttributes();
                if (live.width <= 0 || live.height <= 0
                        || live.gravity != (Gravity.TOP | Gravity.START)) {
                    // The cloned app (many games do this) reset the window to
                    // MATCH_PARENT or changed its gravity, which turns the floating
                    // window back into a full-screen one. Put the rectangle back.
                    int[] good;
                    synchronized (LOCK) { good = LAST_GOOD_BOUNDS.get(activity); }
                    if (good == null) good = defaultBounds(activity.getResources().getDisplayMetrics());
                    live.gravity = Gravity.TOP | Gravity.START;
                    live.x = good[0];
                    live.y = good[1];
                    live.width = good[2];
                    live.height = good[3];
                    activity.getWindow().setAttributes(live);
                    android.util.Log.w("FukuFloating", "App reset the window; restored floating bounds");
                } else {
                    synchronized (LOCK) {
                        LAST_GOOD_BOUNDS.put(activity, new int[] {live.x, live.y, live.width, live.height});
                    }
                }

                final int needFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL;
                final int badFlags = WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH;
                WindowManager.LayoutParams flagCheck = activity.getWindow().getAttributes();
                if ((flagCheck.flags & needFlags) != needFlags || (flagCheck.flags & badFlags) != 0) {
                    // Apps that call setAttributes() with their own LayoutParams wipe the
                    // pass-through flag, which makes the window swallow every outside tap.
                    flagCheck.flags = (flagCheck.flags | needFlags) & ~badFlags;
                    activity.getWindow().setAttributes(flagCheck);
                    android.util.Log.w("FukuFloating", "App cleared pass-through flags; restored");
                }

                DisplayMetrics current = activity.getResources().getDisplayMetrics();
                if (state.lastScreenWidth != current.widthPixels
                        || state.lastScreenHeight != current.heightPixels) {
                    state.lastScreenWidth = current.widthPixels;
                    state.lastScreenHeight = current.heightPixels;
                    float density = current.density;
                    WindowManager.LayoutParams p = activity.getWindow().getAttributes();
                    p.width = clampDimension(p.width, Math.round(260 * density), current.widthPixels);
                    p.height = clampDimension(p.height, Math.round(180 * density), current.heightPixels);
                    p.x = clamp(p.x, -p.width + Math.round(72 * density),
                            Math.max(0, current.widthPixels - Math.round(72 * density)));
                    int barHeight = Math.round(38 * density);
                    p.y = clamp(p.y, 0, Math.max(0, current.heightPixels - barHeight));
                    activity.getWindow().setAttributes(p);
                }
            }
        };

        synchronized (LOCK) {
            LAYOUT_LISTENERS.put(activity, listener);
        }
        ViewTreeObserver observer = decor.getViewTreeObserver();
        if (observer.isAlive()) observer.addOnGlobalLayoutListener(listener);
        try {
            installDecoration(activity, decor);
        } catch (Throwable error) {
            android.util.Log.w("FukuFloating", "Initial title-bar installation failed", error);
            recordInstallRetry(activity, decor, "initial installation exception");
        }
    }

    private void installDecoration(final Activity activity, final ViewGroup decor) {
        synchronized (LOCK) {
            if (INSTALLED.contains(activity) || activity.isFinishing() || activity.isDestroyed()) return;
        }
        if (decor.getChildCount() == 0) {
            android.util.Log.w("FukuFloating", "Cannot install title bar yet: decor has no child");
            recordInstallRetry(activity, decor, "decor has no child");
            return;
        }

        final View appRoot = decor.getChildAt(0);
        if (!(appRoot.getParent() instanceof ViewGroup)) {
            android.util.Log.w("FukuFloating", "Cannot wrap decor root: parent is not a ViewGroup");
            recordInstallRetry(activity, decor, "decor root parent is not a ViewGroup");
            return;
        }
        final ViewGroup rootParent = (ViewGroup) appRoot.getParent();
        if (rootParent != decor) {
            android.util.Log.w("FukuFloating", "Cannot wrap decor root: unexpected parent "
                    + rootParent.getClass().getName());
            recordInstallRetry(activity, decor, "unexpected decor root parent");
            return;
        }

        final DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
        final float density = metrics.density;
        final boolean dirty;
        synchronized (LOCK) {
            dirty = previousRunDirty;
        }
        int[] bounds = loadValidatedBounds(activity, metrics, dirty);

        Window window = activity.getWindow();
        WindowManager.LayoutParams windowParams = window.getAttributes();
        windowParams.gravity = Gravity.TOP | Gravity.START;
        windowParams.x = bounds[0];
        windowParams.y = bounds[1];
        windowParams.width = clampDimension(bounds[2], Math.round(260 * density), metrics.widthPixels);
        windowParams.height = clampDimension(bounds[3], Math.round(180 * density), metrics.heightPixels);
        windowParams.dimAmount = 0f;
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setAttributes(windowParams);
        configureNonModalWindow(activity);

        final int barHeight = Math.round(38 * density);
        final LinearLayout wrapper = new LinearLayout(activity);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setTag(null);

        final FrameLayout bar = new FrameLayout(activity);
        bar.setBackgroundColor(0xFF202124);
        bar.setElevation(8 * density);

        final TextView title = new TextView(activity);
        String appTitle = activity.getApplicationInfo().loadLabel(activity.getPackageManager()).toString();
        try {
            android.content.pm.PackageInfo packageInfo = activity.getPackageManager()
                    .getPackageInfo(activity.getPackageName(), 0);
            if (packageInfo.versionName != null && !packageInfo.versionName.trim().isEmpty()) {
                appTitle += " · v" + packageInfo.versionName;
            }
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {}
        title.setText(appTitle);
        title.setTextColor(Color.WHITE);
        title.setTextSize(14);
        title.setGravity(Gravity.CENTER);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;
            long downTime;
            boolean dragging;
            @Override public boolean onTouch(View view, MotionEvent event) {
                WindowManager.LayoutParams p = activity.getWindow().getAttributes();
                DisplayMetrics current = activity.getResources().getDisplayMetrics();
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startX = p.x;
                        startY = p.y;
                        downTime = event.getEventTime();
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downX;
                        float dy = event.getRawY() - downY;
                        if (!dragging && (Math.abs(dx) > Math.round(8 * density)
                                || Math.abs(dy) > Math.round(8 * density))) {
                            dragging = true;
                        }
                        if (dragging) {
                            p.x = clamp(startX + Math.round(dx), -p.width + Math.round(72 * density),
                                    Math.max(0, current.widthPixels - Math.round(72 * density)));
                            p.y = clamp(startY + Math.round(dy), 0,
                                    Math.max(0, current.heightPixels - Math.round(38 * density)));
                            activity.getWindow().setAttributes(p);
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!dragging && event.getEventTime() - downTime
                                >= android.view.ViewConfiguration.getLongPressTimeout()) {
                            int[] defaults = defaultBounds(current);
                            p.x = defaults[0];
                            p.y = defaults[1];
                            p.width = defaults[2];
                            p.height = defaults[3];
                            activity.getWindow().setAttributes(p);
                            saveBounds(activity);
                            android.util.Log.d("FukuFloating", "Title-bar long press reset window to centered bounds");
                        } else if (!dragging) {
                            view.performClick();
                        }
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        dragging = false;
                        return true;
                    default:
                        return true;
                }
            }
        });
        bar.addView(title, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));

        final LinearLayout controls = new LinearLayout(activity);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout.LayoutParams controlsParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        bar.addView(controls, controlsParams);

        final boolean[] maximized = {false};
        final int[][] previous = {null};

        TextView minimizeButton = button(activity, "–", density, new View.OnClickListener() {
            @Override public void onClick(View view) { FloatingBubble.minimize(activity); }
        });
        controls.addView(minimizeButton);

        TextView maximizeButton = button(activity, "□", density, new View.OnClickListener() {
            @Override public void onClick(View view) {
                WindowManager.LayoutParams p = activity.getWindow().getAttributes();
                DisplayMetrics current = activity.getResources().getDisplayMetrics();
                if (!maximized[0]) {
                    previous[0] = new int[] {p.x, p.y, p.width, p.height};
                    p.x = 0;
                    p.y = 0;
                    p.width = current.widthPixels;
                    p.height = current.heightPixels;
                } else if (previous[0] != null) {
                    p.x = previous[0][0];
                    p.y = previous[0][1];
                    p.width = previous[0][2];
                    p.height = previous[0][3];
                }
                maximized[0] = !maximized[0];
                activity.getWindow().setAttributes(p);
            }
        });
        controls.addView(maximizeButton);

        TextView closeButton = button(activity, "×", density, new View.OnClickListener() {
            @Override public void onClick(View view) { activity.finish(); }
        });
        controls.addView(closeButton);

        bar.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY;
            @Override public boolean onTouch(View view, MotionEvent event) {
                WindowManager.LayoutParams p = activity.getWindow().getAttributes();
                DisplayMetrics current = activity.getResources().getDisplayMetrics();
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startX = p.x;
                        startY = p.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        p.x = startX + Math.round(event.getRawX() - downX);
                        p.y = startY + Math.round(event.getRawY() - downY);
                        p.x = clamp(p.x, -p.width + Math.round(72 * density),
                                Math.max(0, current.widthPixels - Math.round(72 * density)));
                        int barHeight = Math.round(38 * density);
                        p.y = clamp(p.y, 0, Math.max(0, current.heightPixels - barHeight));
                        activity.getWindow().setAttributes(p);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.performClick();
                        return true;
                    default:
                        return true;
                }
            }
        });

        final FrameLayout contentHost = new FrameLayout(activity);
        final int handleSize = Math.round(30 * density);
        View handle = new View(activity);
        handle.setBackgroundColor(0x66808080);
        handle.setContentDescription("Resize floating window");
        FrameLayout.LayoutParams handleParams = new FrameLayout.LayoutParams(
                handleSize, handleSize, Gravity.BOTTOM | Gravity.END);
        handle.setLayoutParams(handleParams);
        handle.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startWidth, startHeight;
            @Override public boolean onTouch(View view, MotionEvent event) {
                WindowManager.LayoutParams p = activity.getWindow().getAttributes();
                DisplayMetrics current = activity.getResources().getDisplayMetrics();
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startWidth = p.width;
                        startHeight = p.height;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        p.width = clamp(startWidth + Math.round(event.getRawX() - downX),
                                Math.round(260 * density), current.widthPixels);
                        p.height = clamp(startHeight + Math.round(event.getRawY() - downY),
                                Math.round(180 * density), current.heightPixels);
                        activity.getWindow().setAttributes(p);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.performClick();
                        return true;
                    default:
                        return true;
                }
            }
        });

        ViewGroup.LayoutParams originalDecorParams = appRoot.getLayoutParams();
        decor.removeView(appRoot);
        contentHost.addView(appRoot, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        contentHost.addView(handle, handleParams);
        wrapper.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, barHeight));
        wrapper.addView(contentHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        DecorationState state = new DecorationState(bar, contentHost, appRoot, originalDecorParams,
                activity.getResources().getDisplayMetrics());
        wrapper.setTag(state);
        decor.addView(wrapper, 0, originalDecorParams);

        synchronized (LOCK) {
            INSTALLED.add(activity);
            DECORATIONS.put(activity, wrapper);
            INSTALL_RETRIES.remove(activity);
        }
        decor.post(new Runnable() {
            @Override public void run() {
                try {
                    WindowManager.LayoutParams lp = activity.getWindow().getAttributes();
                    android.util.Log.d("FukuFloating", "touch-check decor=" + decor.getWidth() + "x"
                            + decor.getHeight() + " screen=" + metrics.widthPixels + "x"
                            + metrics.heightPixels + " flags=0x" + Integer.toHexString(lp.flags)
                            + " notTouchModal="
                            + ((lp.flags & WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) != 0));
                } catch (Throwable ignored) {}
            }
        });
        android.util.Log.d("FukuFloating", "Installed floating title bar with bounds x=" + windowParams.x
                + ", y=" + windowParams.y + ", w=" + windowParams.width + ", h=" + windowParams.height);
    }

    private static TextView button(Context context, String label, float density,
                                   View.OnClickListener listener) {
        TextView text = new TextView(context);
        text.setText(label);
        text.setTextColor(Color.WHITE);
        text.setTextSize(18);
        text.setGravity(Gravity.CENTER);
        text.setLayoutParams(new LinearLayout.LayoutParams(Math.round(42 * density),
                ViewGroup.LayoutParams.MATCH_PARENT));
        text.setOnClickListener(listener);
        return text;
    }

    private static int clamp(int value, int min, int max) {
        if (max < min) return min;
        return Math.max(min, Math.min(max, value));
    }

    private static int clampDimension(int value, int min, int max) {
        if (max <= 0) return Math.max(1, value);
        return Math.min(max, Math.max(Math.min(min, max), value));
    }

    private static int[] defaultBounds(DisplayMetrics metrics) {
        float density = metrics.density;
        int width = clampDimension(Math.round(metrics.widthPixels * 0.82f),
                Math.round(260 * density), metrics.widthPixels);
        int height = clampDimension(Math.round(metrics.heightPixels * 0.78f),
                Math.round(180 * density), metrics.heightPixels);
        return new int[] {
                Math.max(0, (metrics.widthPixels - width) / 2),
                Math.max(0, (metrics.heightPixels - height) / 2),
                width, height
        };
    }

    private static boolean screenSizeChangedALot(int oldWidth, int oldHeight,
                                                  int newWidth, int newHeight) {
        if (oldWidth <= 0 || oldHeight <= 0) return true;
        double widthChange = Math.abs(newWidth - oldWidth) / (double) oldWidth;
        double heightChange = Math.abs(newHeight - oldHeight) / (double) oldHeight;
        double oldRatio = oldWidth / (double) oldHeight;
        double newRatio = newWidth / (double) newHeight;
        double ratioChange = Math.abs(newRatio - oldRatio) / oldRatio;
        return widthChange > 0.20 || heightChange > 0.20 || ratioChange > 0.20;
    }

    private static void markRunDirty(Activity activity) {
        synchronized (LOCK) {
            if (startupStateRead) return;
            SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            previousRunDirty = !prefs.getBoolean("clean_exit", true);
            startupStateRead = true;
            boolean saved = prefs.edit().putBoolean("clean_exit", false).commit();
            android.util.Log.d("FukuFloating", "Previous run dirty flag=" + previousRunDirty
                    + ", marked current run dirty (saved=" + saved + ")");
        }
    }

    private static void markRunClean(Activity activity) {
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        boolean saved = prefs.edit().putBoolean("clean_exit", true).commit();
        android.util.Log.d("FukuFloating", "Marked run clean on finishing activity (saved=" + saved + ")");
    }

    private static void recordInstallRetry(Activity activity, ViewGroup decor, String reason) {
        synchronized (LOCK) {
            int attempts = INSTALL_RETRIES.containsKey(activity) ? INSTALL_RETRIES.get(activity) + 1 : 1;
            INSTALL_RETRIES.put(activity, attempts);
            // Keep the layout watcher alive: some cloned apps attach or replace their
            // content well after the first layout. Throttle logs, not recovery.
            if (attempts == 1 || attempts % MAX_INSTALL_RETRIES == 0) {
                android.util.Log.w("FukuFloating", "Title-bar setup still waiting after "
                        + attempts + " layout checks: " + reason);
            }
        }
    }

    private static int[] loadValidatedBounds(Activity activity, DisplayMetrics metrics,
                                             boolean dirty) {
        int[] saved = loadBounds(activity);
        android.util.Log.d("FukuFloating", "Loaded saved bounds="
                + (saved == null ? "none" : "x=" + saved[0] + ",y=" + saved[1]
                + ",w=" + saved[2] + ",h=" + saved[3] + ",screen=" + saved[4] + "x" + saved[5])
                + ", dirty flag=" + dirty);

        if (dirty || saved == null) {
            int[] defaults = defaultBounds(metrics);
            android.util.Log.d("FukuFloating", "Validated bounds=default centered (dirty or no saved bounds)");
            return defaults;
        }

        float density = metrics.density;
        int minWidth = Math.round(260 * density);
        int minHeight = Math.round(180 * density);
        int barHeight = Math.round(38 * density);
        if (saved[2] <= 0 || saved[3] <= 0
                || saved[0] < -metrics.widthPixels * 2 || saved[0] > metrics.widthPixels * 2
                || saved[1] < -metrics.heightPixels * 2 || saved[1] > metrics.heightPixels * 2
                || screenSizeChangedALot(saved[4], saved[5], metrics.widthPixels, metrics.heightPixels)) {
            int[] defaults = defaultBounds(metrics);
            android.util.Log.d("FukuFloating", "Validated bounds=default centered (saved bounds invalid or screen changed)");
            return defaults;
        }

        int width = clampDimension(saved[2], minWidth, metrics.widthPixels);
        int height = clampDimension(saved[3], minHeight, metrics.heightPixels);
        int x = clamp(saved[0], -width + Math.round(72 * density),
                Math.max(0, metrics.widthPixels - Math.round(72 * density)));
        int y = clamp(saved[1], 0, Math.max(0, metrics.heightPixels - barHeight));
        int[] validated = new int[] {x, y, width, height};
        android.util.Log.d("FukuFloating", "Validated bounds=x=" + x + ",y=" + y
                + ",w=" + width + ",h=" + height);
        return validated;
    }

    private static String boundsKey(Activity activity, String suffix) {
        return BOUNDS_PREFIX + suffix;
    }

    private static void saveBounds(Activity activity) {
        try {
            final View wrapper;
            synchronized (LOCK) {
                wrapper = DECORATIONS.get(activity);
            }
            if (wrapper == null || !(wrapper.getTag() instanceof DecorationState)) return;
            DecorationState state = (DecorationState) wrapper.getTag();
            View decor = activity.getWindow().getDecorView();
            if (wrapper.getParent() != decor || state.bar.getParent() != wrapper) return;

            DisplayMetrics metrics = activity.getResources().getDisplayMetrics();
            WindowManager.LayoutParams p = activity.getWindow().getAttributes();
            if (p.width <= 0 || p.height <= 0) return;
            int barHeight = Math.round(38 * metrics.density);
            int minVisible = Math.round(72 * metrics.density);
            if (p.x < -p.width + minVisible || p.x > metrics.widthPixels - minVisible
                    || p.y < 0 || p.y + barHeight > metrics.heightPixels) {
                android.util.Log.w("FukuFloating", "Skipped saving invalid/off-screen floating bounds");
                return;
            }

            SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            prefs.edit()
                    .putInt(boundsKey(activity, "x"), p.x)
                    .putInt(boundsKey(activity, "y"), p.y)
                    .putInt(boundsKey(activity, "w"), p.width)
                    .putInt(boundsKey(activity, "h"), p.height)
                    .putInt(boundsKey(activity, "screen_width"), metrics.widthPixels)
                    .putInt(boundsKey(activity, "screen_height"), metrics.heightPixels)
                    .apply();
        } catch (Throwable error) {
            android.util.Log.w("FukuFloating", "Could not save floating bounds", error);
        }
    }

    private static int[] loadBounds(Activity activity) {
        SharedPreferences prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        int width = prefs.getInt(boundsKey(activity, "w"), 0);
        int height = prefs.getInt(boundsKey(activity, "h"), 0);
        if (width <= 0 || height <= 0) return null;
        return new int[] {
                prefs.getInt(boundsKey(activity, "x"), 0),
                prefs.getInt(boundsKey(activity, "y"), 0),
                width, height,
                prefs.getInt(boundsKey(activity, "screen_width"), 0),
                prefs.getInt(boundsKey(activity, "screen_height"), 0)
        };
    }
}
