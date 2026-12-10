// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.Display;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowManager;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The phone's front: the panel showing what iOS presents, as large as this screen takes it
 * (the whole screen where the two have the same shape). Touches go to the digitizer; one
 * beside the panel, where the shapes differ, enters it at its edge, and a finger coming in
 * over the rim of this screen is at the panel's edge (how iOS tells edge swipes such as
 * the one that goes Home). If iOS turns the panel off, a touch is the side button.
 *
 * While iOS is not there the panel shows the boot animation instead. It starts when iOS
 * has been missing for a moment (so not when the app comes back to a running system), plays
 * its story once and holds its last picture, and stays until iOS's Home Screen is up, so
 * iOS's own boot screen (the Apple logo) never shows; then the panel fades in over it. A touch
 * then cuts the story short.
 *
 * When the Home Screen is up: iOS says it has finished starting (onReady), and the Apple logo
 * still stands, still, for a second or so. Then iOS takes it away, moving: the frames that
 * come after the word are that, and when they stop (or after a while, if the Home Screen
 * keeps moving) the Home Screen is there.
 */
final class PanelView extends SurfaceView implements SurfaceHolder.Callback, PanelLink.Listener {
    /** The panel's shape until the first frame says otherwise (iPhone14,7). */
    private volatile int requestedHz;
    private static final float DEFAULT_ASPECT = 1170f / 2532f;
    private static final int MAX_FINGERS = 5;
    /** Android caps system back-gesture exclusion to 200 dp vertically per edge. */
    private static final float GESTURE_EXCLUSION_HEIGHT_DP = 200f;
    private static final float GESTURE_EXCLUSION_WIDTH_DP = 48f;
    /** Quiet gap after a synthetic Home release so repeat taps stay outside iOS's double-press window. */
    private static final long NAV_COOLDOWN_MS = 400;
    private static final long SPLASH_AFTER_MS = 300, SPLASH_FADE_MS = 500;
    /** How wide the robot is, of the panel. */
    private static final float SPLASH_WIDTH = 0.22f;
    /** How long iOS may take to say it is ready, once there (the first boot of a Data volume takes minutes). */
    private static final long READY_AT_LATEST_MS = 120_000;
    /**
     * After iOS's word: frames that stop for QUIET_MS have taken the Apple logo away; ones that
     * keep coming have after MOVING_MS; with none at all it is gone NO_FRAMES_MS after the word.
     */
    private static final long QUIET_MS = 300, MOVING_MS = 1500, NO_FRAMES_MS = 3000;

    private final Object lock = new Object();
    private Bitmap frame;              // guarded by lock
    private boolean surfaceReady;      // guarded by lock
    private volatile boolean panelOn = true;
    private boolean connected;
    private boolean ready;             // guarded by lock; iOS said its Home Screen is up
    private long connectedAt;          // guarded by lock
    // Guarded by lock: the frames after iOS's word, how many there were then, how many were last
    // seen and when, and when the first after it came (0: none yet).
    private long readyAt, framesAtReady, framesSeen, lastFrameAt, firstFrameAt;
    private long linkFrames;           // guarded by lock: the ones the link brought
    interface LayoutListener {
        void onPanelLayout(RectF screen, RectF frame);
    }

    private final RectF screen = new RectF();
    private final RectF frameRect = new RectF();
    private final List<Rect> appliedExclusions = new ArrayList<>(2);  // main thread: last rects sent to Android
    private final AtomicBoolean exclusionRefreshQueued = new AtomicBoolean();
    private final Runnable exclusionRefresh = () -> {
        exclusionRefreshQueued.set(false);
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(getWidth(), getHeight());
    };
    private boolean bezelEnabled;  // guarded by lock
    private int cutoutTop, cutoutLeft, cutoutRight, gestureLeft, gestureRight, gestureBottom;  // guarded by lock
    private LayoutListener layoutListener;
    private volatile int connectionGen;  // bumped on disconnect so stale key timers never fire after reconnect
    private boolean keyBusy;  // main thread: a synthetic Home / App Switcher key press is in flight
    private long navCooldownUntil;  // main thread: uptimeMillis until next Home / App Switcher press is allowed
    private PanelLink heldHomeLink;  // main thread: link currently holding USAGE_HOME down
    private int heldHomeGen;  // main thread: connectionGen when heldHomeLink pressed USAGE_HOME
    private final List<Runnable> pendingKeys = new ArrayList<>();  // main thread
    private final int touchSlop;
    private int topSwipePointer = -1;  // main thread: pointer armed above the framed screen for downward edge swipe
    private boolean topSwipeActive;    // main thread: downward top-bezel swipe has crossed touchSlop
    private float topSwipeDownX, topSwipeDownY;
    private long topSwipeDownTime;
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] pointerOfFinger = new int[MAX_FINGERS];
    private boolean waking;            // main thread: the touch under way is the side button
    private volatile String status = "", statusDetail = "";  // none for an ordinary boot
    private PanelLink link;

    private final BootAnimation animation = new BootAnimation();
    private long downSince = SystemClock.uptimeMillis();  // guarded by lock; when iOS was last seen missing
    private long splashStart;          // guarded by lock; when the animation began, 0 while it is not shown
    private long splashFade;           // guarded by lock; when it began to fade into the picture, or 0
    private boolean ticking;           // main thread: a frame callback is pending
    private final Choreographer.FrameCallback tick = nanos -> {
        ticking = false;
        draw();
        keepMoving();
    };

    PanelView(Context context) {
        super(context);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        getHolder().addCallback(this);
        textPaint.setColor(Color.LTGRAY);
        textPaint.setTextAlign(Paint.Align.CENTER);
        java.util.Arrays.fill(pointerOfFinger, -1);
    }

    /** What the screen says while there is no picture. */
    void setStatus(String line, String detail) {
        status = line;
        statusDetail = detail;
        draw();
    }

    void setLink(PanelLink link) {
        synchronized (lock) { this.link = link; }
        onConnection(link, false);
    }

    void setLayoutListener(LayoutListener listener) {
        layoutListener = listener;
        notifyLayout();
    }

    void setBezelEnabled(boolean enabled) {
        boolean changed;
        synchronized (lock) {
            changed = bezelEnabled != enabled;
            bezelEnabled = enabled;
        }
        if (!enabled && topSwipePointer >= 0 && !topSwipeActive) topSwipePointer = -1;
        if (changed && getWidth() > 0 && getHeight() > 0) {
            layoutScreen(getWidth(), getHeight());
            draw();
        }
    }

    void setSystemInsets(int cutoutTop, int cutoutLeft, int cutoutRight,
            int gestureLeft, int gestureRight, int gestureBottom) {
        boolean changed;
        synchronized (lock) {
            changed = this.cutoutTop != cutoutTop || this.cutoutLeft != cutoutLeft
                    || this.cutoutRight != cutoutRight || this.gestureLeft != gestureLeft
                    || this.gestureRight != gestureRight || this.gestureBottom != gestureBottom;
            this.cutoutTop = cutoutTop;
            this.cutoutLeft = cutoutLeft;
            this.cutoutRight = cutoutRight;
            this.gestureLeft = gestureLeft;
            this.gestureRight = gestureRight;
            this.gestureBottom = gestureBottom;
        }
        if (changed && getWidth() > 0 && getHeight() > 0) {
            layoutScreen(getWidth(), getHeight());
            draw();
        }
    }

    /** Sends a native HID Home button press (single press -> Home Screen). Main thread. */
    boolean pressHome() {
        long now = SystemClock.uptimeMillis();
        if (!showsIos() || keyBusy || now < navCooldownUntil) return false;
        final PanelLink l = link;
        if (l == null) return false;
        final int gen = connectionGen;
        keyBusy = true;
        heldHomeLink = l;
        heldHomeGen = gen;
        l.key(PanelLink.USAGE_HOME, true);
        scheduleKey(gen, 50, () -> {
            l.key(PanelLink.USAGE_HOME, false);
            heldHomeLink = null;
            keyBusy = false;
            navCooldownUntil = SystemClock.uptimeMillis() + NAV_COOLDOWN_MS;
        });
        return true;
    }

    /** Sends a native HID Home button double-press (opens / toggles App Switcher). Main thread. */
    boolean pressAppSwitcher() {
        long now = SystemClock.uptimeMillis();
        if (!showsIos() || keyBusy || now < navCooldownUntil) return false;
        final PanelLink l = link;
        if (l == null) return false;
        final int gen = connectionGen;
        keyBusy = true;
        heldHomeLink = l;
        heldHomeGen = gen;
        l.key(PanelLink.USAGE_HOME, true);
        scheduleKey(gen, 55, () -> {
            l.key(PanelLink.USAGE_HOME, false);
            heldHomeLink = null;
        });
        scheduleKey(gen, 135, () -> {
            heldHomeLink = l;
            heldHomeGen = gen;
            l.key(PanelLink.USAGE_HOME, true);
        });
        scheduleKey(gen, 190, () -> {
            l.key(PanelLink.USAGE_HOME, false);
            heldHomeLink = null;
            keyBusy = false;
            navCooldownUntil = SystemClock.uptimeMillis() + NAV_COOLDOWN_MS;
        });
        return true;
    }

    private void scheduleKey(int gen, long delayMs, Runnable action) {
        final Runnable[] box = new Runnable[1];
        box[0] = () -> {
            pendingKeys.remove(box[0]);
            if (gen != connectionGen) {
                cancelPendingKeys();
                return;
            }
            action.run();
        };
        pendingKeys.add(box[0]);
        postDelayed(box[0], delayMs);
    }

    /** Cancels pending synthetic navigation timers and releases any held Home key on the active link. Main thread. */
    void cancelPendingKeys() {
        for (Runnable r : pendingKeys) removeCallbacks(r);
        pendingKeys.clear();
        if (heldHomeLink != null) {
            if (heldHomeGen == connectionGen) heldHomeLink.key(PanelLink.USAGE_HOME, false);
            heldHomeLink = null;
        }
        keyBusy = false;
        navCooldownUntil = 0;
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelPendingKeys();
        super.onDetachedFromWindow();
    }

    // ---- drawing ----

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (Build.VERSION.SDK_INT >= 29) updateGestureExclusion(right - left, bottom - top);
    }

    /** Refreshes side back-gesture exclusion on the main thread whenever guest visibility changes. */
    private void refreshGestureExclusion() {
        if (Build.VERSION.SDK_INT < 29) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateGestureExclusion(getWidth(), getHeight());
        } else if (exclusionRefreshQueued.compareAndSet(false, true)) {
            post(exclusionRefresh);
        }
    }

    /**
     * Excludes the middle 200 dp of edges where the iOS display reaches Android's side back
     * gesture zone (Android's per-edge cap) while iOS is showing, and clears exclusions while
     * iOS is unavailable so Android Back still exits the task during boot, sleep, or disconnect.
     */
    @android.annotation.TargetApi(29)
    private void updateGestureExclusion(int width, int height) {
        List<Rect> next = Collections.emptyList();
        if (showsIos() && width > 0 && height > 0) {
            int gLeft, gRight, sLeft, sTop, sRight, sBottom;
            synchronized (lock) {
                gLeft = gestureLeft;
                gRight = gestureRight;
                sLeft = Math.round(screen.left);
                sTop = Math.round(screen.top);
                sRight = Math.round(screen.right);
                sBottom = Math.round(screen.bottom);
            }
            int spanTop = sBottom > sTop ? Math.max(0, sTop) : 0;
            int spanBottom = sBottom > sTop ? Math.min(height, sBottom) : height;
            int spanH = spanBottom - spanTop;
            if (spanH > 0) {
                float density = getResources().getDisplayMetrics().density;
                int minW = (int) Math.ceil(GESTURE_EXCLUSION_WIDTH_DP * density);
                int exclLeftW = Math.min(width / 2, Math.max(gLeft, minW));
                int exclRightW = Math.min(width / 2, Math.max(gRight, minW));
                int exclH = Math.min(spanH, (int) (GESTURE_EXCLUSION_HEIGHT_DP * density));
                if (exclH > 0) {
                    int exclTop = spanTop + (spanH - exclH) / 2;
                    boolean hasScreen = sRight > sLeft && sBottom > sTop;
                    boolean needLeft = exclLeftW > 0 && (!hasScreen || sLeft < exclLeftW);
                    boolean needRight = exclRightW > 0 && (!hasScreen || width - sRight < exclRightW);
                    if (needLeft || needRight) {
                        next = new ArrayList<>(2);
                        if (needLeft) next.add(new Rect(0, exclTop, exclLeftW, exclTop + exclH));
                        if (needRight) next.add(new Rect(width - exclRightW, exclTop, width, exclTop + exclH));
                    }
                }
            }
        }
        if (!next.equals(appliedExclusions)) {
            appliedExclusions.clear();
            appliedExclusions.addAll(next);
            setSystemGestureExclusionRects(next);
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        synchronized (lock) {
            surfaceReady = true;
            downSince = SystemClock.uptimeMillis();  // nobody saw how long it has been down
        }
        DisplayLink.surface(this, holder.getSurface());
        placeLayer();
        if (requestedHz > 0) DisplayLink.frameRate(this, requestedHz);
        draw();
        keepMoving();
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        layoutScreen(width, height);
        draw();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        DisplayLink.surface(this, null);
        synchronized (lock) {
            surfaceReady = false;
        }
    }

    /** The panel's rectangle: framed inside a bezel when enabled, or as large as fits in the middle. */
    private void layoutScreen(int width, int height) {
        if (width <= 0 || height <= 0) return;
        float aspect = DEFAULT_ASPECT;
        boolean bezel;
        int cTop, cLeft, cRight, gBottom;
        synchronized (lock) {
            if (frame != null) aspect = (float) frame.getWidth() / frame.getHeight();
            bezel = bezelEnabled;
            cTop = cutoutTop;
            cLeft = cutoutLeft;
            cRight = cutoutRight;
            gBottom = gestureBottom;
        }
        if (bezel) {
            float dp = getResources().getDisplayMetrics().density;
            float bezelSide = Math.round(10 * dp);
            float topBarH = Math.round(42 * dp);
            float bezelBottom = Math.round(14 * dp);
            float marginTop = Math.max(cTop + Math.round(6 * dp), Math.round(16 * dp));
            float marginBottom = Math.max(gBottom + Math.round(12 * dp), Math.round(36 * dp));
            float marginH = Math.max(Math.max(cLeft, cRight), Math.round(8 * dp));
            float availW = Math.max(1f, width - 2f * (marginH + bezelSide));
            float availH = Math.max(1f, height - marginTop - topBarH - bezelBottom - marginBottom);
            float w = Math.min(availW, availH * aspect);
            float h = w / aspect;
            float left = (width - w) * 0.5f;
            float top = marginTop + topBarH + (availH - h) * 0.5f;
            synchronized (lock) {
                screen.set(left, top, left + w, top + h);
                frameRect.set(left - bezelSide, top - topBarH, left + w + bezelSide, top + h + bezelBottom);
            }
        } else {
            float w = Math.min(width, height * aspect), h = w / aspect;
            float left = (width - w) / 2, top = (height - h) / 2;
            synchronized (lock) {
                screen.set(left, top, left + w, top + h);
                frameRect.setEmpty();
            }
        }
        placeLayer();
        refreshGestureExclusion();
        notifyLayout();
    }

    private void notifyLayout() {
        LayoutListener l = layoutListener;
        if (l == null) return;
        final RectF s, f;
        synchronized (lock) {
            s = new RectF(screen);
            f = new RectF(frameRect);
        }
        post(() -> l.onPanelLayout(s, f));
    }

    /** Where the GPU's own pictures go, when the host sends those (DisplayLink), and how much they show. */
    private void placeLayer() {
        int l, t, w, h;
        float alpha;
        synchronized (lock) {
            l = Math.round(screen.left);
            t = Math.round(screen.top);
            w = Math.round(screen.width());
            h = Math.round(screen.height());
            alpha = shown(SystemClock.uptimeMillis());
        }
        DisplayLink.alpha(this, alpha);
        DisplayLink.panel(this, l, t, w, h, panelOn);
    }

    private void draw() {
        float alpha;
        synchronized (lock) {
            if (!surfaceReady) return;
            Canvas c = getHolder().lockHardwareCanvas();
            if (c == null) return;
            try {
                c.drawColor(Color.BLACK);
                c.save();
                c.clipRect(screen);
                long now = SystemClock.uptimeMillis();
                float shown = iosShown(now);
                // The frames the link brings are under the animation, which fades off them; the
                // GPU's layer is over it and fades in instead (placeLayer), the animation whole under it.
                if (frame != null && panelOn && shown > 0) c.drawBitmap(frame, null, screen, bitmapPaint);
                if (splashStart != 0) drawSplash(c, splashTime(now), frame != null ? 1 - shown : 1);
                c.restore();
            } finally {
                getHolder().unlockCanvasAndPost(c);
            }
            alpha = shown(SystemClock.uptimeMillis());
        }
        DisplayLink.alpha(this, alpha);
        refreshGestureExclusion();
    }

    /** Keeps the picture moving while the animation tells its story or fades, or may soon start. */
    private void keepMoving() {
        boolean moving;
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean up = up(now);
            moving = surfaceReady && (splashStart == 0 ? !up
                    : splashFade != 0 || up || now - splashStart < (long) (BootAnimation.INTRO * 1000));
        }
        if (moving && !ticking) {
            ticking = true;
            Choreographer.getInstance().postFrameCallback(tick);
        }
    }

    /** How far into its story the animation is at `now`, in seconds: it holds still at the end. Holds lock. */
    private float splashTime(long now) {
        return Math.min(BootAnimation.INTRO, (now - splashStart) / 1000f);
    }

    /**
     * How much of iOS shows at `now`, from 0 (the animation alone) to 1 (iOS alone), and
     * the animation's state moved on to then. Holds lock.
     */
    private float iosShown(long now) {
        if (!up(now)) {
            splashFade = 0;
            if (splashStart == 0 && now - downSince >= SPLASH_AFTER_MS) splashStart = now;
        } else if (splashStart != 0) {
            if (splashFade == 0 && homeShown(now) && now - splashStart >= (long) (BootAnimation.INTRO * 1000))
                splashFade = now;
            if (splashFade != 0 && now - splashFade >= SPLASH_FADE_MS) splashStart = splashFade = 0;
        }
        return shown(now);
    }

    /** The Apple logo is gone from iOS's screen, the Home Screen there (class comment). Holds lock. */
    private boolean homeShown(long now) {
        if (!ready) return true;  // up without a word (READY_AT_LATEST_MS): no telling
        long frames = DisplayLink.frames() + linkFrames;
        if (frames != framesSeen) {
            framesSeen = frames;
            lastFrameAt = now;
            if (firstFrameAt == 0 && frames != framesAtReady) firstFrameAt = now;
        }
        if (firstFrameAt == 0) return now - readyAt >= NO_FRAMES_MS;
        return now - lastFrameAt >= QUIET_MS || now - firstFrameAt >= MOVING_MS;
    }

    /** iOS is there with its Home Screen (or should be by now). Holds lock. */
    private boolean up(long now) {
        return connected && (ready || now - connectedAt >= READY_AT_LATEST_MS);
    }

    /** iosShown without moving anything on. Holds lock. */
    private float shown(long now) {
        if (splashStart == 0) return up(now) ? 1 : 0;  // not yet started: black
        return splashFade == 0 ? 0 : Math.min(1, (float) (now - splashFade) / SPLASH_FADE_MS);
    }

    /** The animation `t` seconds in, over the panel; under it, once its story is told, the status. */
    private void drawSplash(Canvas c, float t, float opacity) {
        int saved = opacity < 1 ? c.saveLayerAlpha(screen, (int) (255 * opacity)) : c.save();
        c.drawColor(Color.BLACK);
        float unit = screen.width() * SPLASH_WIDTH / BootAnimation.WIDTH;
        float cy = screen.centerY() - (BootAnimation.TOP + BootAnimation.BOTTOM) / 2 * unit;
        animation.draw(c, screen.centerX(), cy, unit, t);
        float told = Math.max(0, Math.min(1, (t - BootAnimation.INTRO + 0.6f) / 0.6f));
        if (told > 0) {
            float y = cy + BootAnimation.BOTTOM * unit + screen.width() * 0.14f;
            textPaint.setAlpha((int) (200 * told));
            textPaint.setTextSize(screen.width() * 0.045f);
            c.drawText(status, screen.centerX(), y, textPaint);
            textPaint.setTextSize(screen.width() * 0.03f);
            c.drawText(statusDetail, screen.centerX(), y + screen.width() * 0.07f, textPaint);
        }
        c.restoreToCount(saved);
    }

    // ---- the link (its reader thread) ----

    @Override
    public void onFrame(int width, int height, ByteBuffer pixels) {
        boolean resized = false;
        synchronized (lock) {
            if (frame == null || frame.getWidth() != width || frame.getHeight() != height) {
                frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                resized = true;
            }
            frame.copyPixelsFromBuffer(pixels);
            ++linkFrames;
        }
        if (resized) {
            post(() -> {
                layoutScreen(getWidth(), getHeight());
                draw();
            });
        } else {
            draw();
        }
    }

    @Override
    public void onPower(boolean on) {
        panelOn = on;
        placeLayer();
        draw();
        refreshGestureExclusion();
    }

    /**
     * iOS draws `hz` times a second at most: this window asks for the mode of the screen that
     * refreshes so (the slowest that is fast enough, of those as large as the one it is in),
     * and the layer of the GPU's pictures for that rate. What the system gives is its to say.
     */
    @Override
    public void onRefreshRate(int hz) {
        requestedHz = hz;
        DisplayLink.frameRate(this, hz);
        post(() -> {
            Display display = getDisplay();
            if (display == null || !(getContext() instanceof Activity)) return;
            Display.Mode now = display.getMode(), best = null;
            for (Display.Mode m : display.getSupportedModes()) {
                if (m.getPhysicalWidth() != now.getPhysicalWidth() || m.getPhysicalHeight() != now.getPhysicalHeight())
                    continue;
                boolean enough = m.getRefreshRate() > hz - 1, bestEnough = best != null && best.getRefreshRate() > hz - 1;
                if (best == null || (enough && !bestEnough)
                        || (enough == bestEnough && (enough ? m.getRefreshRate() < best.getRefreshRate()
                                                            : m.getRefreshRate() > best.getRefreshRate())))
                    best = m;
            }
            if (best == null) return;
            Window window = ((Activity) getContext()).getWindow();
            WindowManager.LayoutParams attrs = window.getAttributes();
            if (attrs.preferredDisplayModeId == best.getModeId()) return;
            attrs.preferredDisplayModeId = best.getModeId();
            window.setAttributes(attrs);
        });
    }

    @Override
    public void onConnection(PanelLink source, boolean isConnected) {
        int disconnectGen = 0;
        synchronized (lock) {
            if (link != source) return;
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            connected = isConnected;
            connectedAt = now;
            if (!isConnected) disconnectGen = ++connectionGen;
            if (wasUp) downSince = now;
        }
        if (isConnected) postDelayed(() -> { draw(); keepMoving(); }, READY_AT_LATEST_MS);
        if (!isConnected) {
            final int gen = disconnectGen;
            post(() -> {
                if (gen != connectionGen) return;
                boolean stillDisconnected;
                synchronized (lock) { stillDisconnected = !connected; }
                if (stillDisconnected) {
                    java.util.Arrays.fill(pointerOfFinger, -1);
                    topSwipePointer = -1;
                    topSwipeActive = false;
                    cancelPendingKeys();
                } else if (heldHomeLink != null && heldHomeGen != connectionGen) {
                    cancelPendingKeys();
                }
            });
        }
        draw();
        post(this::keepMoving);
        refreshGestureExclusion();
    }

    /** Whether iOS's Home Screen is up, its boot screen gone (HomeReady). Any thread. */
    void onReady(boolean isReady) {
        synchronized (lock) {
            long now = SystemClock.uptimeMillis();
            boolean wasUp = up(now);
            if (isReady && !ready) {
                readyAt = now;
                framesAtReady = framesSeen = DisplayLink.frames() + linkFrames;
                firstFrameAt = 0;
            }
            ready = isReady;
            if (wasUp && !up(now)) downSince = now;
        }
        draw();
        post(this::keepMoving);
        refreshGestureExclusion();
    }

    // ---- touches ----

    private int fingerOf(int pointerId, boolean assign) {
        for (int f = 0; f < MAX_FINGERS; ++f)
            if (pointerOfFinger[f] == pointerId) return f;
        if (assign)
            for (int f = 0; f < MAX_FINGERS; ++f)
                if (pointerOfFinger[f] < 0) {
                    pointerOfFinger[f] = pointerId;
                    return f;
                }
        return -1;
    }

    /** When a touch sample was taken, on the monotonic clock: what iOS takes a finger's speed from. */
    private static long timeOf(MotionEvent e) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getEventTimeNanos() : e.getEventTime() * 1000000L;
    }

    private static long timeOf(MotionEvent e, int h) {
        return android.os.Build.VERSION.SDK_INT >= 34 ? e.getHistoricalEventTimeNanos(h) : e.getHistoricalEventTime(h) * 1000000L;
    }

    private void send(long nanos, int finger, int phase, float px, float py) {
        float x, y;
        synchronized (lock) {
            x = (px - screen.left) / screen.width();
            y = (py - screen.top) / screen.height();
        }
        link.touch(nanos, finger, phase, Math.max(0f, Math.min(1f, x)), Math.max(0f, Math.min(1f, y)));
    }

    // ---- Android's back ----
    //
    // iOS has no back key: its back is the swipe in from the left edge (a navigation stack
    // pops, Safari goes back a page). Android's back gesture from the left edge becomes that
    // swipe as it happens (MainActivity passes on the system's progress), so the page follows
    // the finger. A back with no gesture to follow (the button) does nothing.

    /** A finger slot held by the back swipe, not by a pointer. */
    private static final int SYNTHETIC = -2;
    /** Where a committed back's finger leaves the glass, at least: past iOS's halfway. */
    private static final float BACK_COMMIT_X = 0.6f;
    private static final int BACK_END_STEPS = 4;
    private static final long BACK_END_STEP_MS = 12;
    private int backFinger = -1;       // main thread: the slot of the swipe under way
    private boolean backEnding;        // main thread: it is moving to its end
    private float backX, backY;        // where it is on the panel, 0..1

    /**
     * A back gesture begins from the left or the right edge, the finger at (touchX, touchY)
     * on this view. False if there is no iOS on the panel to take it.
     */
    boolean backStart(float touchX, float touchY) {
        if (!showsIos()) return false;
        if (backFinger >= 0) return true;  // the last one is still ending
        int f = fingerOf(SYNTHETIC, true);
        if (f < 0) return true;  // every finger down
        backFinger = f;
        backEnding = false;
        backX = 0f;
        backY = panelY(touchY);
        link.touch(0, f, PanelLink.DOWN, 0f, backY);  // at the rim: iOS sees a finger come in over the edge
        backMove(touchX, touchY);
        return true;
    }

    /** The finger moved: as far from the panel's left edge as it is from the edge it came in at. */
    void backMove(float touchX, float touchY) {
        if (!backHeld() || backEnding) return;
        float x;
        synchronized (lock) {
            x = (touchX - screen.left) / screen.width();
        }
        backX = Math.max(0f, Math.min(1f, x));
        backY = panelY(touchY);
        link.touch(0, backFinger, PanelLink.MOVE, backX, backY);
    }

    /**
     * The gesture ends: committed, the finger flicks on past halfway (whatever Android
     * decided, iOS decides again from where the finger leaves and how fast); cancelled, it
     * goes back to the edge, and the page with it.
     */
    void backEnd(boolean commit) {
        if (!backHeld() || backEnding) return;
        backEnding = true;
        final int f = backFinger;
        final float from = backX, to = commit ? Math.max(backX, BACK_COMMIT_X) : 0f;
        for (int s = 1; s <= BACK_END_STEPS; ++s) {
            final int step = s;
            postDelayed(() -> {
                if (backFinger != f || !backHeld()) return;
                backX = from + (to - from) * step / BACK_END_STEPS;
                link.touch(0, f, PanelLink.MOVE, backX, backY);
                if (step == BACK_END_STEPS) {
                    link.touch(0, f, PanelLink.UP, backX, backY);
                    pointerOfFinger[f] = -1;
                    backFinger = -1;
                }
            }, s * BACK_END_STEP_MS);
        }
    }

    /** iOS is on the panel, to take a back gesture. */
    boolean showsIos() {
        if (link == null || !panelOn || waking) return false;
        synchronized (lock) {
            return connected && splashStart == 0;
        }
    }

    /** The back swipe holds its slot still (a lost link frees every slot). */
    private boolean backHeld() {
        if (backFinger >= 0 && pointerOfFinger[backFinger] != SYNTHETIC) backFinger = -1;
        return backFinger >= 0;
    }

    private float panelY(float py) {
        synchronized (lock) {
            return Math.max(0f, Math.min(1f, (py - screen.top) / screen.height()));
        }
    }

    private float topSwipeY(float py) {
        float top;
        synchronized (lock) { top = screen.top; }
        return top + Math.max(0f, py - topSwipeDownY);
    }

    private void handleTopSwipeMove(long at, float x, float y) {
        float dy = y - topSwipeDownY;
        float dx = x - topSwipeDownX;
        if (!topSwipeActive) {
            if (dy > touchSlop && dy > Math.abs(dx)) {
                int f = fingerOf(topSwipePointer, true);
                if (f < 0) {
                    topSwipePointer = -1;
                    return;
                }
                topSwipeActive = true;
                float top;
                synchronized (lock) { top = screen.top; }
                send(topSwipeDownTime, f, PanelLink.DOWN, topSwipeDownX, top);
                send(at, f, PanelLink.MOVE, x, top + dy);
            } else if (Math.abs(dx) > touchSlop || dy < -touchSlop) {
                topSwipePointer = -1;
            }
            return;
        }
        int f = fingerOf(topSwipePointer, false);
        if (f >= 0) send(at, f, PanelLink.MOVE, x, topSwipeY(y));
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (link == null) return false;
        int action = e.getActionMasked();
        synchronized (lock) {
            if (splashStart != 0) {  // the animation covers the panel: iOS gets no touch it cannot show
                if (up(SystemClock.uptimeMillis()) && splashFade == 0 && action == MotionEvent.ACTION_DOWN) {
                    splashFade = SystemClock.uptimeMillis();  // iOS is up: one cuts the story short
                    post(this::keepMoving);
                }
                return true;
            }
        }
        // A dark panel (a phone left with its lock screen): the touch that finds it so is the
        // side button, held for as long as the finger is down, and iOS sees no touch of it.
        if (action == MotionEvent.ACTION_DOWN && !panelOn) {
            waking = true;
            refreshGestureExclusion();
            link.key(PanelLink.USAGE_POWER, true);
        }
        if (waking) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                waking = false;
                refreshGestureExclusion();
                link.key(PanelLink.USAGE_POWER, false);
            }
            return true;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                topSwipePointer = -1;
                topSwipeActive = false;
                // fall through
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex();
                int id = e.getPointerId(i);
                float px = e.getX(i), py = e.getY(i);
                boolean aboveBezelTop;
                synchronized (lock) {
                    aboveBezelTop = bezelEnabled && !screen.isEmpty() && py < screen.top;
                }
                if (aboveBezelTop) {
                    // Absorb stray taps above the framed display, while routing downward swipes
                    // from the top bezel into iOS starting at guest y=0 (Control / Notification Center).
                    if (action == MotionEvent.ACTION_DOWN) {
                        topSwipePointer = id;
                        topSwipeActive = false;
                        topSwipeDownX = px;
                        topSwipeDownY = py;
                        topSwipeDownTime = timeOf(e);
                    }
                    break;
                }
                int f = fingerOf(id, true);
                if (f >= 0) send(timeOf(e), f, PanelLink.DOWN, px, py);
                break;
            }
            case MotionEvent.ACTION_MOVE:
                // Every sample the system batched, so fast swipes keep their shape, each with
                // its own time and in the order of those: they all arrive in one moment.
                for (int h = 0; h <= e.getHistorySize(); ++h) {
                    boolean last = h == e.getHistorySize();
                    long at = last ? timeOf(e) : timeOf(e, h);
                    for (int i = 0; i < e.getPointerCount(); ++i) {
                        int id = e.getPointerId(i);
                        float x = last ? e.getX(i) : e.getHistoricalX(i, h);
                        float y = last ? e.getY(i) : e.getHistoricalY(i, h);
                        if (id == topSwipePointer) {
                            handleTopSwipeMove(at, x, y);
                            continue;
                        }
                        int f = fingerOf(id, false);
                        if (f < 0) continue;
                        send(at, f, PanelLink.MOVE, x, y);
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP: {
                int i = e.getActionIndex();
                int id = e.getPointerId(i);
                float py = e.getY(i);
                if (id == topSwipePointer) {
                    if (topSwipeActive) py = topSwipeY(py);
                    topSwipePointer = -1;
                    topSwipeActive = false;
                }
                int f = fingerOf(id, false);
                if (f >= 0) {
                    send(timeOf(e), f, PanelLink.UP, e.getX(i), py);
                    pointerOfFinger[f] = -1;
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                for (int i = 0; i < e.getPointerCount(); ++i) {
                    int id = e.getPointerId(i);
                    float py = e.getY(i);
                    if (id == topSwipePointer && topSwipeActive) py = topSwipeY(py);
                    int f = fingerOf(id, false);
                    if (f >= 0) {
                        send(timeOf(e), f, PanelLink.CANCEL, e.getX(i), py);
                        pointerOfFinger[f] = -1;
                    }
                }
                topSwipePointer = -1;
                topSwipeActive = false;
                break;
            default:
                break;
        }
        return true;
    }
}
