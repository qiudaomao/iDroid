// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Insets;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Display;
import android.view.DisplayCutout;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.window.BackEvent;
import android.window.OnBackAnimationCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * The iPhone, iPad, or Apple Watch (Device) that runs on this device: boots it (Kernel) and
 * shows its screen, with its sound, haptics, and sensors. The Android volume keys are the
 * guest's volume keys; there is no side button (iOS is set not to lock: tools/fwprep/data.go).
 */
public final class MainActivity extends Activity {
    static final String EXTRA_BOOT_DEVICE = "boot_device";
    /** Wait before re-hiding unexpectedly visible bars so transient swipe peeks are not fought. */
    private static final long IMMERSIVE_REHIDE_DELAY_MS = 2000;

    private Device device;
    private PanelLink link;
    private AudioLink sound;
    private CameraLink camera;
    private HapticLink haptics;         // iOS's haptics, for this device's motor
    private VolumeLink volume;          // iOS's volume, for the phone's media volume
    private android.media.AudioManager audio;
    private int maxVolume;
    private float guestVolume = -1;  // iOS's, the last said
    private float sentVolume = -1;   // what the phone last told iOS
    private volatile long guestAt;   // when iOS's last came
    private PanelView panel;
    private FloatingNav floatingNav;
    private MacInput macInput;
    private MacControlsOverlay macOverlay;
    private boolean imeVisible;
    private HomeReady homeReady;
    private OrientationLink orientationLink;
    private DisplayManager displayManager;
    private final Handler orientHandler = new Handler(Looper.getMainLooper());
    private final Runnable delayedOrientSync = () -> updateOrientation(false);
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { }
        @Override public void onDisplayRemoved(int displayId) { }
        @Override public void onDisplayChanged(int displayId) {
            if (displayId != Display.DEFAULT_DISPLAY) return;
            updateOrientation(false);
            scheduleOrientationConfirm();
        }
    };
    private boolean watch, mac;
    private Thread bootWatch;  // the boot's end, if this app process started it (watchBoot)
    private int bootWatched = -1;  // the boot that watcher belongs to: a new boot gets its own

    /** The watch's case around its panel, with the Digital Crown and the side button (WatchCase). */
    private WatchCase watchCase;

    private android.view.View withWatchCase(PanelView panel) {
        android.widget.FrameLayout all = new android.widget.FrameLayout(this);
        all.addView(panel);
        all.addView(watchCase = new WatchCase(this, panel, () -> link));
        return all;
    }

    private final Runnable reapplyImmersive = () -> {
        if (!hasWindowFocus() || isFinishing() || isInMultiWindowMode()) return;
        if (Build.VERSION.SDK_INT >= 30 && !shouldRehideSystemBarsApi30()) return;
        applyImmersiveMode();
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!Setup.baseReady(this)) {  // no device set up yet, or phantom limit active: the guide first
            startActivity(new android.content.Intent(this, SetupActivity.class));
            finish();
            return;
        }
        String requestedModel = getIntent() != null ? getIntent().getStringExtra(EXTRA_BOOT_DEVICE) : null;
        String action = getIntent() != null ? getIntent().getAction() : null;
        Device runningDev = Kernel.runningDevice();
        boolean scriptMode = new java.io.File(getFilesDir(), "setup-by-script").exists()
                || new java.io.File(Kernel.home(this), "setup-by-script").exists();
        if (requestedModel == null && runningDev == null && !scriptMode && !DownloadService.running()
                && !Installer.ACTION.equals(action)) {
            // Cold launch: show the OS boot menu so the user can choose iOS, iPadOS, or watchOS.
            startActivity(new android.content.Intent(this, BootMenuActivity.class));
            finish();
            return;
        }
        Device target = requestedModel != null ? Device.fromModel(requestedModel)
                : runningDev != null ? runningDev : Device.current(this);
        if (!target.installed(this)) {
            Device.select(this, target);
            android.content.Intent next = requestedModel != null
                    ? new android.content.Intent(this, SetupActivity.class)
                            .putExtra(SetupActivity.EXTRA_INSTALL_ONLY, Setup.isDone(this))
                    : new android.content.Intent(this,
                            Setup.isDone(this) ? BootMenuActivity.class : SetupActivity.class);
            startActivity(next);
            finish();
            return;
        }
        Device.select(this, target);
        device = target;
        watch = device == Device.WATCH;
        mac = device.isMacOS();
        setRequestedOrientation(watch ? ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                : ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);

        BatteryLink.start(this);  // the phone's battery, for the guest running here
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // The whole screen, under the system bars and around a camera cutout, as the
        // phone's own panel goes around its.
        if (Build.VERSION.SDK_INT >= 28) configureDisplayCutout();
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        audio = getSystemService(android.media.AudioManager.class);
        maxVolume = Math.max(1, audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC));
        panel = new PanelView(this);
        if (!watch) panel.setDefaultAspect(device.effectivePanel(this).aspect());
        link = new PanelLink(panel, this, !watch);
        panel.setLink(link);
        // The watch's system has no daemon of ours to say its face is up (PanelView waits instead).
        if (watch) {
            setContentView(withWatchCase(panel));
        } else {
            homeReady = new HomeReady(this, panel);
            if (!mac) {
                orientationLink = new OrientationLink(this, device, panel::setGuestOrientation);
                displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            }
            floatingNav = new FloatingNav(this, panel::pressHome, panel::pressAppSwitcher);
            if (mac) {
                macInput = new MacInput(this);
                panel.setMacInput(macInput);
                macOverlay = new MacControlsOverlay(this, new MacControlsOverlay.Callback() {
                    @Override
                    public void onToggleInputMode() {
                        macInput.toggleMode(link);
                        macOverlay.updateState(macInput);
                        int msg = macInput.mode() == MacInput.Mode.TRACKPAD
                                ? R.string.mac_mode_trackpad : R.string.mac_mode_direct_touch;
                        Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onToggleKeyboard() {
                        toggleSoftKeyboard();
                    }

                    @Override
                    public void onHideKeyboard() {
                        hideSoftKeyboard();
                    }

                    @Override
                    public void onTapKey(int hidUsage) {
                        macInput.tapHidKey(link, hidUsage);
                    }

                    @Override
                    public void onToggleModifier(int hidUsage) {
                        macInput.cycleModifier(hidUsage, link);
                    }
                });
                macInput.setModifierListener(() -> macOverlay.updateState(macInput));
                macOverlay.updateState(macInput);
            }
            panel.setLayoutListener(s -> {
                floatingNav.setScreenBounds(s);
                if (macOverlay != null) macOverlay.setBounds(s);
            });
            FrameLayout root = new FrameLayout(this);
            root.addView(panel, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            root.addView(floatingNav, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            if (macOverlay != null) {
                root.addView(macOverlay, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            }
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                applyInsets(insets);
                return insets;
            });
            applyDisplayMode();
            setContentView(root);
            root.requestApplyInsets();
        }
        if (Build.VERSION.SDK_INT >= 30) installImmersiveInsetsListener();
        applyImmersiveMode();
        if (Build.VERSION.SDK_INT >= 34) followBackGestures();
        else if (Build.VERSION.SDK_INT >= 33) takeBack();
        if (savedInstanceState == null) Installer.handle(this, getIntent());  // IPA files (InstallActivity)
        UpdateCheck.onLaunch(this);  // a newer release on GitHub: offered in a dialog
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String requestedModel = intent != null ? intent.getStringExtra(EXTRA_BOOT_DEVICE) : null;
        if (requestedModel != null) {
            Device next = Device.fromModel(requestedModel);
            if (next != device && next.installed(this)) {
                Device.select(this, next);
                recreate();
                return;
            }
        }
        Installer.handle(this, intent);
    }

    private void toggleSoftKeyboard() {
        if (imeVisible) hideSoftKeyboard();
        else showSoftKeyboard();
    }

    private void showSoftKeyboard() {
        if (panel == null) return;
        panel.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(panel, InputMethodManager.SHOW_IMPLICIT);
    }

    private void hideSoftKeyboard() {
        if (panel == null) return;
        if (macInput != null) macInput.releaseAllModifiers(link);
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(panel.getWindowToken(), 0);
        applyImmersiveMode();
    }

    /** A completed back with no left-edge gesture hides the soft keyboard, takes iOS Home, or leaves an empty panel. */
    private void backWithoutGesture() {
        if (imeVisible) {
            hideSoftKeyboard();
            return;
        }
        if (panel.showsIos()) {
            if (!mac) {
                link.key(PanelLink.USAGE_HOME, true);
                link.key(PanelLink.USAGE_HOME, false);
            }
        } else {
            moveTaskToBack(true);
        }
    }

    /**
     * A back before Android 14, which says nothing of its gesture: the panel saw where the touch
     * that became it came down (PanelView.takenEdge). From the right edge it is Home, as on
     * Android 14; from the left edge it is nothing on iOS, as before (the middle of that edge is
     * iOS's own, PanelView.updateGestureExclusion). With no such touch it is the button's, so
     * Home, where Android has a back button: where it navigates by gestures, or does not say how,
     * the gesture was one the panel did not see (begun over a system bar, say) and its edge is
     * not known, so nothing is done rather than a Home that a swipe from the left did not ask for.
     */
    private void backUnseen() {
        if (imeVisible) {
            hideSoftKeyboard();
            return;
        }
        if (!panel.showsIos()) {
            moveTaskToBack(true);
            return;
        }
        int edge = panel.takenEdge();
        if (edge == PanelView.EDGE_RIGHT || (edge == PanelView.EDGE_NONE && hasBackButton())) backWithoutGesture();
    }

    /**
     * Whether Android is known to have a back button. Before Android 10 it always has. From
     * then on the system's own setting says (config_navBarInteractionMode: 2 is gestures, no
     * button), read through this activity's resources: the navigation mode is an overlay of the
     * framework's, which Resources.getSystem() does not have applied. A system that does not
     * say is not known to have one.
     */
    private boolean hasBackButton() {
        if (Build.VERSION.SDK_INT < 29) return true;
        int id = getResources().getIdentifier("config_navBarInteractionMode", "integer", "android");
        return id != 0 && getResources().getInteger(id) != 2;
    }

    /**
     * Android's back gesture from the left edge is iOS's, as it happens: the system tells how
     * the finger moves from the moment it takes the gesture, and the panel's finger moves with
     * it (PanelView.backStart). One from the right edge (iOS has none there) and a back with
     * no gesture (the button: onBackInvoked alone, or from Android 16 a gesture of no edge) go
     * through backWithoutGesture: Home, or with no iOS on the panel, out of the app.
     */
    @android.annotation.TargetApi(34)
    private void followBackGestures() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                new OnBackAnimationCallback() {
                    private boolean following;  // a gesture under way, which iOS takes
                    private boolean fromLeft;   // a gesture under way from the left edge, taken or not

                    @Override
                    public void onBackStarted(BackEvent e) {
                        // The left edge alone is iOS's: from the right, and from no edge (the
                        // button's, as Android 16 tells it), a back ends in backWithoutGesture.
                        // macOS uses pointer input without edge-back.
                        fromLeft = !mac && e.getSwipeEdge() == BackEvent.EDGE_LEFT;
                        following = fromLeft && panel.backStart(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackProgressed(BackEvent e) {
                        if (following) panel.backMove(e.getTouchX(), e.getTouchY());
                    }

                    @Override
                    public void onBackCancelled() {
                        if (following) panel.backEnd(false);
                        following = fromLeft = false;
                    }

                    @Override
                    public void onBackInvoked() {
                        boolean wasFollowing = following, wasFromLeft = fromLeft;
                        following = fromLeft = false;
                        if (wasFollowing) panel.backEnd(true);
                        // One from the left that iOS did not take is no Home either.
                        else if (!wasFromLeft || !panel.showsIos()) backWithoutGesture();
                    }
                });
    }

    /** Android 13: back is a callback, with nothing of the gesture before its end. */
    @android.annotation.TargetApi(33)
    private void takeBack() {
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::backUnseen);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        // Before Android 13 back is a key (from 13 on, onCreate's callback has it), with nothing
        // of the gesture before its end.
        if (e.getKeyCode() == KeyEvent.KEYCODE_BACK) {
            if (e.getAction() == KeyEvent.ACTION_UP && !e.isCanceled()) backUnseen();
            return true;
        }
        int usage;
        switch (e.getKeyCode()) {
            case KeyEvent.KEYCODE_VOLUME_UP: usage = PanelLink.USAGE_VOLUME_UP; break;
            case KeyEvent.KEYCODE_VOLUME_DOWN: usage = PanelLink.USAGE_VOLUME_DOWN; break;
            default:
                if (mac && link != null) {
                    if (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP) {
                        int hid = MacInput.hidForKeyCode(e.getKeyCode());
                        if (hid != 0) {
                            boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
                            link.key(0x07, hid, down);
                            if (!down && macInput != null && (hid < 0xE0 || hid > 0xE7)) {
                                macInput.consumeOneShotModifiers(link);
                            }
                            return true;
                        }
                    } else if (e.getAction() == KeyEvent.ACTION_MULTIPLE && macInput != null) {
                        @SuppressWarnings("deprecation")
                        String chars = e.getCharacters();
                        if (chars != null && !chars.isEmpty()) {
                            macInput.commitText(link, chars);
                            return true;
                        }
                    }
                }
                return super.dispatchKeyEvent(e);
        }
        // A watch has no volume keys: this device's turn its Digital Crown, one way each, and
        // go on turning it while held (the crown is pressed, and the side button, on the case).
        if (watch) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && watchCase != null)
                watchCase.spin(e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP, e.getRepeatCount());
            return true;
        }
        if (e.getRepeatCount() == 0 && (e.getAction() == KeyEvent.ACTION_DOWN || e.getAction() == KeyEvent.ACTION_UP))
            link.key(usage, e.getAction() == KeyEvent.ACTION_DOWN);
        // Once VolumeLink has connected, iOS owns the HUD and syncs STREAM_MUSIC; before that,
        // let Android also adjust STREAM_MUSIC so volume keys are never stuck unresponsive.
        return watch || guestVolume >= 0 ? true : super.dispatchKeyEvent(e);
    }

    /** Draws into the display cutout so the iOS status bar renders edge-to-edge. */
    @android.annotation.TargetApi(28)
    private void configureDisplayCutout() {
        WindowManager.LayoutParams attrs = getWindow().getAttributes();
        attrs.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        getWindow().setAttributes(attrs);
    }

    /** Re-hides system bars if they stay visible unexpectedly, without fighting transient peeks or IME. */
    @android.annotation.TargetApi(30)
    private void installImmersiveInsetsListener() {
        View decor = getWindow().getDecorView();
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            if (hasWindowFocus() && !isInMultiWindowMode()
                    && (insets.isVisible(WindowInsets.Type.statusBars())
                        || insets.isVisible(WindowInsets.Type.navigationBars()))
                    && !insets.isVisible(WindowInsets.Type.ime())) {
                v.removeCallbacks(reapplyImmersive);
                v.postDelayed(reapplyImmersive, IMMERSIVE_REHIDE_DELAY_MS);
            } else {
                v.removeCallbacks(reapplyImmersive);
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    @android.annotation.TargetApi(30)
    private boolean shouldRehideSystemBarsApi30() {
        View decor = getWindow().peekDecorView();
        WindowInsets insets = decor != null ? decor.getRootWindowInsets() : null;
        if (insets == null) return true;
        if (insets.isVisible(WindowInsets.Type.ime())) return false;
        return insets.isVisible(WindowInsets.Type.statusBars())
                || insets.isVisible(WindowInsets.Type.navigationBars());
    }

    /** Sticky immersive fullscreen: edge swipes reveal transient bars instead of exiting immediately. */
    private void applyImmersiveMode() {
        if (isFinishing()) return;
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        if (Build.VERSION.SDK_INT >= 30) applyImmersiveApi30();
        else applyImmersiveLegacy();
    }

    @android.annotation.TargetApi(30)
    private void applyImmersiveApi30() {
        WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
    }

    @SuppressWarnings("deprecation")
    private void applyImmersiveLegacy() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveMode();
        updateOrientation(false);
        scheduleOrientationConfirm();
    }

    @SuppressWarnings("deprecation")
    private int currentDeviceOrientation() {
        Display display = Build.VERSION.SDK_INT >= 30 ? getDisplay()
                : getWindowManager().getDefaultDisplay();
        if (display == null) return OrientationLink.PORTRAIT;
        int rot = display.getRotation();
        Display.Mode mode = display.getMode();
        boolean naturalLandscape = mode != null && mode.getPhysicalWidth() > mode.getPhysicalHeight();
        if (!naturalLandscape) {
            switch (rot) {
                case Surface.ROTATION_90: return OrientationLink.LANDSCAPE_LEFT;
                case Surface.ROTATION_180: return OrientationLink.PORTRAIT_UPSIDE_DOWN;
                case Surface.ROTATION_270: return OrientationLink.LANDSCAPE_RIGHT;
                default: return OrientationLink.PORTRAIT;
            }
        } else {
            switch (rot) {
                case Surface.ROTATION_90: return OrientationLink.PORTRAIT;
                case Surface.ROTATION_180: return OrientationLink.LANDSCAPE_RIGHT;
                case Surface.ROTATION_270: return OrientationLink.PORTRAIT_UPSIDE_DOWN;
                default: return OrientationLink.LANDSCAPE_LEFT;
            }
        }
    }

    private void updateOrientation() {
        updateOrientation(false);
    }

    private void updateOrientation(boolean force) {
        if (orientationLink != null) orientationLink.setDeviceOrientation(currentDeviceOrientation(), force);
    }

    private void scheduleOrientationConfirm() {
        orientHandler.removeCallbacks(delayedOrientSync);
        orientHandler.postDelayed(delayedOrientSync, 120);
    }

    private void applyDisplayMode() {
        if (watch || device == null || panel == null || floatingNav == null) return;
        panel.setDefaultAspect(device.effectivePanel(this).aspect());
        floatingNav.setNavEnabled(SettingsActivity.floatingPillEnabled(this, device));
    }

    @SuppressWarnings("deprecation")
    private void applyInsets(WindowInsets insets) {
        if (floatingNav == null) return;
        if (Build.VERSION.SDK_INT >= 30) {
            Insets cutout = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
            floatingNav.setCutoutInsets(cutout.top, cutout.left, cutout.right);
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            boolean wasIme = imeVisible;
            imeVisible = ime.bottom > 0;
            if (macOverlay != null) {
                macOverlay.setCutoutInsets(cutout.top, cutout.left, cutout.right);
                macOverlay.setImeBottom(ime.bottom);
            }
            if (wasIme && !imeVisible) {
                if (macInput != null) macInput.releaseAllModifiers(link);
                applyImmersiveMode();
            }
        } else if (Build.VERSION.SDK_INT >= 28) {
            DisplayCutout dc = insets.getDisplayCutout();
            int cTop = dc != null ? dc.getSafeInsetTop() : 0;
            int cLeft = dc != null ? dc.getSafeInsetLeft() : 0;
            int cRight = dc != null ? dc.getSafeInsetRight() : 0;
            floatingNav.setCutoutInsets(cTop, cLeft, cRight);
            if (macOverlay != null) macOverlay.setCutoutInsets(cTop, cLeft, cRight);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();
        applyDisplayMode();
        updateOrientation(true);
    }

    @Override
    protected void onPause() {
        View decor = getWindow().peekDecorView();
        if (decor != null) decor.removeCallbacks(reapplyImmersive);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveMode();
        } else {
            View decor = getWindow().peekDecorView();
            if (decor != null) decor.removeCallbacks(reapplyImmersive);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (device == null) return;
        final android.content.Context app = getApplicationContext();
        final PanelLink startLink = link;
        final AudioLink startSound = new AudioLink(this);
        sound = startSound;
        new Thread(() -> {  // (it looks for a running system over the network first)
            boolean first = Setup.firstBoot(app);  // before the boot: it makes what tells
            Kernel.State state = Kernel.boot(app);
            int port = Kernel.panelPort;
            if (state != Kernel.State.FAILED && port > 0) {
                startLink.start(port);
                startSound.start(port + 1);
            }
            if (homeReady != null) homeReady.start();  // after the boot: a new one has removed what the last said
            if (orientationLink != null) {
                orientationLink.start();
                updateOrientation();
            }
            if (state == Kernel.State.FAILED)
                panel.setStatus(Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        app.getString(R.string.status_failed_detail));
            else if (first) {
                panel.clearFailure();  // a first boot on its way is not the failure the last one left
                panel.setStatus(Device.current(app).words(app.getString(R.string.status_first_boot)).toString(),
                        app.getString(R.string.status_first_boot_detail));
            }
            else if (Kernel.started())
                panel.clearFailure();  // a new system: the failure the last boot ended with is not its own
            if (state == Kernel.State.RUNNING && Kernel.started()) watchBoot(app);
        }, "boot").start();
        if (device == Device.PHONE) {
            try { camera = new CameraLink(this); }
            catch (java.io.IOException e) { android.util.Log.w("iDroidCamera", "Cannot serve camera", e); }
        }
        haptics = HapticLink.open(this);
        volume = new VolumeLink(new java.io.File(Kernel.home(this), "volume.sock").getPath(), this::onGuestVolume);
        volume.start();
        audio.registerAudioDeviceCallback(deviceCallback, volumeHandler);
        volumeHandler.postDelayed(volumePoll, 1000);
        android.content.IntentFilter ringer = new android.content.IntentFilter(android.media.AudioManager.RINGER_MODE_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(ringerMode, ringer, android.content.Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(ringerMode, ringer);
        startLink.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, orientHandler);
        }
        updateOrientation(true);
    }

    /**
     * The phone's ringer mode, as iOS's ring/silent switch: silent or vibrate is the switch at
     * silent. A phone with no switch would otherwise be taken for one at silent.
     */
    private final android.content.BroadcastReceiver ringerMode = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(android.content.Context context, android.content.Intent intent) {
            link.ringer(audio.getRingerMode() == android.media.AudioManager.RINGER_MODE_NORMAL);
        }
    };

    /**
     * A boot that ends after it started: ikernel is up, then its first process, launchd, exits
     * (a guest process trapped, a daemon crash-looped until the system gave up) and the panel
     * never answers. The panel used to keep the boot screen, and the reason stayed in
     * files/ikernel.log, where only adb found it. This watches the system this app process
     * started for five minutes and, when it ends, says so with the log's last word on it
     * (Kernel.why: the guest process and its signal, launchd's status).
     */
    private void watchBoot(android.content.Context app) {
        final int boot = Kernel.generation();  // this boot's: another one's end is not this one's
        // A watcher of an earlier boot may still be alive (its report is dropped by Kernel.report):
        // that is not a reason to leave this boot unwatched.
        if (bootWatch != null && bootWatch.isAlive() && bootWatched == boot) return;
        bootWatched = boot;
        bootWatch = new Thread(() -> {
            for (int i = 0; i < 150; i++) {
                android.os.SystemClock.sleep(2000);
                if (!Kernel.ended()) continue;
                String why = Kernel.why(app);
                Kernel.report(boot, () -> panel.showFailure(  // unless a later boot took over
                        Device.current(app).words(app.getString(R.string.status_failed)).toString(),
                        why != null ? why : app.getString(R.string.status_failed_detail)));
                return;
            }
        }, "boot-watch");
        bootWatch.start();
    }

    private final android.os.Handler volumeHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    /** The phone's own volume, to iOS: only a change, and not while iOS's is landing. */
    private final Runnable volumePoll = new Runnable() {
        @Override
        public void run() {
            float v = audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) / (float) maxVolume;
            boolean landing = android.os.SystemClock.uptimeMillis() - guestAt < 1500;
            if (!landing && (sentVolume < 0 || Math.abs(v - sentVolume) > 0.5f / maxVolume)) {
                sentVolume = v;
                VolumeLink l = volume;
                if (l != null) l.set(v);
            }
            volumeHandler.postDelayed(this, 1000);
        }
    };

    /** An output came or went: its step can be Android's own, so iOS's is applied again. */
    private final android.media.AudioDeviceCallback deviceCallback = new android.media.AudioDeviceCallback() {
        @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] added) { applyGuestVolume(); }
        @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] removed) { applyGuestVolume(); }
    };

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CameraLink.REQUEST && camera != null)
            camera.permissionResult(results.length != 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED);
    }

    /**
     * iOS's volume: the phone's media volume follows it, so the sound heard is the volume the
     * iOS HUD shows (the keys are iOS's, and its HUD is the one that appears).
     */
    private void onGuestVolume(float v) {
        guestVolume = v;
        guestAt = android.os.SystemClock.uptimeMillis();
        sentVolume = v;  // what the phone has now came from iOS
        applyGuestVolume();
    }

    /** iOS's volume on the media stream; applied again as the output changes (a route, a
     *  device of its own volume), which Android does without telling this app. */
    private void applyGuestVolume() {
        float v = guestVolume;
        if (v < 0) return;
        int step = Math.round(v * maxVolume);
        if (step < 0) step = 0;
        if (step > maxVolume) step = maxVolume;
        if (audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) != step)
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, step, 0);
    }

    @Override
    protected void onStop() {
        orientHandler.removeCallbacks(delayedOrientSync);
        if (macInput != null) macInput.releaseAllModifiers(link);
        if (displayManager != null) displayManager.unregisterDisplayListener(displayListener);
        if (orientationLink != null) orientationLink.stop();
        if (camera != null) { camera.close(); camera = null; }
        if (haptics != null) { haptics.close(); haptics = null; }
        volumeHandler.removeCallbacks(volumePoll);
        if (audio != null) audio.unregisterAudioDeviceCallback(deviceCallback);
        if (device != null) {
            try { unregisterReceiver(ringerMode); } catch (IllegalArgumentException ignored) { }
        }
        if (volume != null) volume.stop();
        if (sound != null) sound.stop();
        if (link != null) link.stop();
        if (homeReady != null) homeReady.stop();
        if (panel != null) {
            link = new PanelLink(panel, this, !watch);
            panel.setLink(link);
        }
        super.onStop();
    }
}
