// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;

/**
 * macOS input controller:
 * - DIRECT_TOUCH mode: sends single-finger touches straight to macOS 27's native touchscreen
 *   digitizer (0x0D/0x04 -> WSModernSidecarEventProcessor / BKHIDDirectTouchEventProcessor),
 *   while seamlessly recognizing multi-finger trackpad gestures (2-finger scroll, 2-finger pinch
 *   zoom, 2-finger tap right-click, and 3/4-finger swipe for Mission Control / App Exposé / Spaces).
 * - TRACKPAD mode: turns the entire screen into a precision macOS trackpad with smooth cursor
 *   hover, tap-to-click, double-tap/long-press drag, 2-finger right-click/scroll/pinch, and
 *   3/4-finger system swipes.
 * - Software keyboard HID translation: converts Android IME committed characters and key events
 *   into USB HID Keyboard/Keypad (page 0x07) events with automatic Shift handling and sticky
 *   macOS modifiers (Control / Option / Command).
 */
final class MacInput {
    enum Mode { DIRECT_TOUCH, TRACKPAD }

    private static final String PREFS = "idroid_mac";
    private static final String KEY_MODE = "input_mode";

    static final int HID_SHIFT_LEFT = 0xE1;
    static final int HID_CTRL_LEFT = 0xE0;
    static final int HID_ALT_LEFT = 0xE2;
    static final int HID_META_LEFT = 0xE3;

    private enum GestureState {
        IDLE,
        DIRECT_ONE,
        TRACKPAD_ONE,
        TWO_PENDING,
        TWO_SCROLL,
        TWO_PINCH,
        MULTI_PENDING,
        MULTI_SWIPE
    }

    private final SharedPreferences prefs;
    private final float dp;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private Mode mode;
    private GestureState state = GestureState.IDLE;

    // Normalized [0..1] pointer location kept in sync with macOS cursor.
    private float curX = 0.5f, curY = 0.5f;

    // Active direct-touch finger id (when in DIRECT_ONE).
    private int directPointerId = -1;
    private float directLastX, directLastY;

    // Single-finger trackpad state.
    private int tpPointerId = -1;
    private float tpDownX, tpDownY, tpLastX, tpLastY;
    private long tpDownTime, tpLastTapTime;
    private boolean tpMoved, tpDragging;
    private Runnable tpLongPress;
    private Runnable pendingClickRelease;
    private Runnable pendingShortcutRelease;

    // Multi-finger gesture state.
    private float gStartCx, gStartCy, gLastCx, gLastCy;
    private float gStartDist, gLastDist;
    private long gDownTime;
    private int gSwipeMask, gSwipeMotion;
    private float gSwipeTravel;
    private boolean gSwipeTriggered;

    // Sticky modifiers controlled by MacControlsOverlay (0=off, 1=one-shot, 2=locked).
    private int modCtrl, modOpt, modCmd;
    private Runnable modifierListener;

    MacInput(Context context) {
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        dp = context.getResources().getDisplayMetrics().density;
        mode = "trackpad".equals(prefs.getString(KEY_MODE, "touch")) ? Mode.TRACKPAD : Mode.DIRECT_TOUCH;
    }

    Mode mode() {
        return mode;
    }

    void toggleMode(PanelLink link) {
        setMode(mode == Mode.DIRECT_TOUCH ? Mode.TRACKPAD : Mode.DIRECT_TOUCH);
        if (mode == Mode.TRACKPAD && link != null) {
            // Relative 1pt nudge wakes and unobscures the macOS cursor immediately after Direct Touch.
            link.pointer(0, 0, PanelLink.BTN_NONE, 1f, 0f);
            link.pointer(0, 0, PanelLink.BTN_NONE, -1f, 0f);
        }
    }

    void setMode(Mode next) {
        if (mode == next) return;
        mode = next;
        prefs.edit().putString(KEY_MODE, mode == Mode.TRACKPAD ? "trackpad" : "touch").apply();
    }

    void setModifierListener(Runnable listener) {
        modifierListener = listener;
    }

    int ctrlState() { return modCtrl; }
    int optState() { return modOpt; }
    int cmdState() { return modCmd; }

    /** Cycles a modifier through off -> one-shot (armed for next key) -> locked -> off. */
    void cycleModifier(int hidUsage, PanelLink link) {
        int next;
        if (hidUsage == HID_CTRL_LEFT) {
            modCtrl = (modCtrl + 1) % 3;
            next = modCtrl;
        } else if (hidUsage == HID_ALT_LEFT) {
            modOpt = (modOpt + 1) % 3;
            next = modOpt;
        } else if (hidUsage == HID_META_LEFT) {
            modCmd = (modCmd + 1) % 3;
            next = modCmd;
        } else {
            return;
        }
        if (link != null) {
            if (next == 1) link.key(0x07, hidUsage, true);
            else if (next == 0) link.key(0x07, hidUsage, false);
        }
        if (modifierListener != null) modifierListener.run();
    }

    void releaseAllModifiers(PanelLink link) {
        boolean changed = (modCtrl | modOpt | modCmd) != 0;
        if (link != null) {
            if (modCtrl != 0) link.key(0x07, HID_CTRL_LEFT, false);
            if (modOpt != 0) link.key(0x07, HID_ALT_LEFT, false);
            if (modCmd != 0) link.key(0x07, HID_META_LEFT, false);
        }
        modCtrl = modOpt = modCmd = 0;
        if (changed && modifierListener != null) modifierListener.run();
    }

    void consumeOneShotModifiers(PanelLink link) {
        boolean changed = false;
        if (modCtrl == 1) {
            modCtrl = 0;
            if (link != null) link.key(0x07, HID_CTRL_LEFT, false);
            changed = true;
        }
        if (modOpt == 1) {
            modOpt = 0;
            if (link != null) link.key(0x07, HID_ALT_LEFT, false);
            changed = true;
        }
        if (modCmd == 1) {
            modCmd = 0;
            if (link != null) link.key(0x07, HID_META_LEFT, false);
            changed = true;
        }
        if (changed && modifierListener != null) modifierListener.run();
    }

    /** Sends a single HID key tap (page 0x07), consuming any one-shot sticky modifiers afterward. */
    void tapHidKey(PanelLink link, int hidUsage) {
        if (link == null || hidUsage == 0) return;
        link.key(0x07, hidUsage, true);
        link.key(0x07, hidUsage, false);
        consumeOneShotModifiers(link);
    }

    /** Translates committed IME text into US-QWERTY USB HID keystrokes (with automatic Shift). */
    void commitText(PanelLink link, CharSequence text) {
        if (link == null || text == null) return;
        for (int i = 0; i < text.length(); ++i) {
            char ch = text.charAt(i);
            int mapped = hidForChar(ch);
            if (mapped == 0) continue;
            int usage = mapped & 0xFF;
            boolean shift = (mapped & 0x100) != 0;
            if (shift) link.key(0x07, HID_SHIFT_LEFT, true);
            link.key(0x07, usage, true);
            link.key(0x07, usage, false);
            if (shift) link.key(0x07, HID_SHIFT_LEFT, false);
            consumeOneShotModifiers(link);
        }
    }

    /** Returns USB HID Keyboard usage in low 8 bits, plus 0x100 if Shift is required. */
    static int hidForChar(char c) {
        if (c >= 'a' && c <= 'z') return 0x04 + (c - 'a');
        if (c >= 'A' && c <= 'Z') return 0x100 | (0x04 + (c - 'A'));
        if (c >= '1' && c <= '9') return 0x1E + (c - '1');
        switch (c) {
            case '0': return 0x27;
            case '\n': case '\r': return 0x28;
            case '\t': return 0x2B;
            case ' ': return 0x2C;
            case '-': return 0x2D;
            case '=': return 0x2E;
            case '[': return 0x2F;
            case ']': return 0x30;
            case '\\': return 0x31;
            case ';': return 0x33;
            case '\'': return 0x34;
            case '`': return 0x35;
            case ',': return 0x36;
            case '.': return 0x37;
            case '/': return 0x38;
            case '!': return 0x100 | 0x1E;
            case '@': return 0x100 | 0x1F;
            case '#': return 0x100 | 0x20;
            case '$': return 0x100 | 0x21;
            case '%': return 0x100 | 0x22;
            case '^': return 0x100 | 0x23;
            case '&': return 0x100 | 0x24;
            case '*': return 0x100 | 0x25;
            case '(': return 0x100 | 0x26;
            case ')': return 0x100 | 0x27;
            case '_': return 0x100 | 0x2D;
            case '+': return 0x100 | 0x2E;
            case '{': return 0x100 | 0x2F;
            case '}': return 0x100 | 0x30;
            case '|': return 0x100 | 0x31;
            case ':': return 0x100 | 0x33;
            case '"': return 0x100 | 0x34;
            case '~': return 0x100 | 0x35;
            case '<': return 0x100 | 0x36;
            case '>': return 0x100 | 0x37;
            case '?': return 0x100 | 0x38;
            default: return 0;
        }
    }

    /** Maps common Android KeyEvent keycodes to USB HID Keyboard/Keypad (page 0x07) usages. */
    static int hidForKeyCode(int keyCode) {
        if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z)
            return 0x04 + (keyCode - KeyEvent.KEYCODE_A);
        if (keyCode >= KeyEvent.KEYCODE_1 && keyCode <= KeyEvent.KEYCODE_9)
            return 0x1E + (keyCode - KeyEvent.KEYCODE_1);
        switch (keyCode) {
            case KeyEvent.KEYCODE_0: return 0x27;
            case KeyEvent.KEYCODE_ENTER: case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0x28;
            case KeyEvent.KEYCODE_ESCAPE: return 0x29;
            case KeyEvent.KEYCODE_DEL: return 0x2A;
            case KeyEvent.KEYCODE_TAB: return 0x2B;
            case KeyEvent.KEYCODE_SPACE: return 0x2C;
            case KeyEvent.KEYCODE_MINUS: return 0x2D;
            case KeyEvent.KEYCODE_EQUALS: return 0x2E;
            case KeyEvent.KEYCODE_LEFT_BRACKET: return 0x2F;
            case KeyEvent.KEYCODE_RIGHT_BRACKET: return 0x30;
            case KeyEvent.KEYCODE_BACKSLASH: return 0x31;
            case KeyEvent.KEYCODE_SEMICOLON: return 0x33;
            case KeyEvent.KEYCODE_APOSTROPHE: return 0x34;
            case KeyEvent.KEYCODE_GRAVE: return 0x35;
            case KeyEvent.KEYCODE_COMMA: return 0x36;
            case KeyEvent.KEYCODE_PERIOD: return 0x37;
            case KeyEvent.KEYCODE_SLASH: return 0x38;
            case KeyEvent.KEYCODE_CAPS_LOCK: return 0x39;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0x4C;
            case KeyEvent.KEYCODE_MOVE_HOME: return 0x4A;
            case KeyEvent.KEYCODE_PAGE_UP: return 0x4B;
            case KeyEvent.KEYCODE_MOVE_END: return 0x4D;
            case KeyEvent.KEYCODE_PAGE_DOWN: return 0x4E;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 0x4F;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 0x50;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 0x51;
            case KeyEvent.KEYCODE_DPAD_UP: return 0x52;
            case KeyEvent.KEYCODE_CTRL_LEFT: return HID_CTRL_LEFT;
            case KeyEvent.KEYCODE_SHIFT_LEFT: return HID_SHIFT_LEFT;
            case KeyEvent.KEYCODE_ALT_LEFT: return HID_ALT_LEFT;
            case KeyEvent.KEYCODE_META_LEFT: return HID_META_LEFT;
            case KeyEvent.KEYCODE_CTRL_RIGHT: return 0xE4;
            case KeyEvent.KEYCODE_SHIFT_RIGHT: return 0xE5;
            case KeyEvent.KEYCODE_ALT_RIGHT: return 0xE6;
            case KeyEvent.KEYCODE_META_RIGHT: return 0xE7;
            default: return 0;
        }
    }

    private static long timeOf(MotionEvent e) {
        return Build.VERSION.SDK_INT >= 34 ? e.getEventTimeNanos() : e.getEventTime() * 1_000_000L;
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static float normX(float px, RectF screen) {
        return screen.width() > 0 ? clamp01((px - screen.left) / screen.width()) : 0.5f;
    }

    private static float normY(float py, RectF screen) {
        return screen.height() > 0 ? clamp01((py - screen.top) / screen.height()) : 0.5f;
    }

    private static float centroidX(MotionEvent e, int excludeIdx) {
        float sum = 0f;
        int n = 0;
        for (int i = 0; i < e.getPointerCount(); ++i) {
            if (i == excludeIdx) continue;
            sum += e.getX(i);
            ++n;
        }
        return n > 0 ? sum / n : 0f;
    }

    private static float centroidY(MotionEvent e, int excludeIdx) {
        float sum = 0f;
        int n = 0;
        for (int i = 0; i < e.getPointerCount(); ++i) {
            if (i == excludeIdx) continue;
            sum += e.getY(i);
            ++n;
        }
        return n > 0 ? sum / n : 0f;
    }

    private static float twoFingerDist(MotionEvent e) {
        if (e.getPointerCount() < 2) return 0f;
        float dx = e.getX(1) - e.getX(0);
        float dy = e.getY(1) - e.getY(0);
        return (float) Math.hypot(dx, dy);
    }

    private void cancelLongPress() {
        if (tpLongPress != null) {
            handler.removeCallbacks(tpLongPress);
            tpLongPress = null;
        }
    }

    private void flushPendingClick() {
        if (pendingClickRelease != null) {
            Runnable r = pendingClickRelease;
            pendingClickRelease = null;
            handler.removeCallbacks(r);
            r.run();
        }
    }

    private void schedulePointerClick(PanelLink link, long nanos, int flags, int button, float x, float y) {
        flushPendingClick();
        link.pointer(nanos, flags, button, x, y);
        final PanelLink l = link;
        pendingClickRelease = () -> {
            pendingClickRelease = null;
            l.pointer(0, flags, PanelLink.BTN_NONE, x, y);
        };
        handler.postDelayed(pendingClickRelease, 35);
    }

    private void triggerCtrlShortcut(PanelLink link, int arrowUsage) {
        if (link == null || arrowUsage == 0) return;
        if (pendingShortcutRelease != null) {
            Runnable r = pendingShortcutRelease;
            pendingShortcutRelease = null;
            handler.removeCallbacks(r);
            r.run();
        }
        final boolean needCtrl = modCtrl == 0;
        if (needCtrl) link.key(0x07, HID_CTRL_LEFT, true);
        link.key(0x07, arrowUsage, true);
        final PanelLink l = link;
        pendingShortcutRelease = () -> {
            pendingShortcutRelease = null;
            l.key(0x07, arrowUsage, false);
            if (needCtrl && modCtrl == 0) l.key(0x07, HID_CTRL_LEFT, false);
        };
        handler.postDelayed(pendingShortcutRelease, 45);
    }

    private void fireSwipeShortcut(PanelLink link, int swipeMask) {
        if (swipeMask == PanelLink.SWIPE_UP) {
            triggerCtrlShortcut(link, 0x52);  // Mission Control (Ctrl+Up)
        } else if (swipeMask == PanelLink.SWIPE_DOWN) {
            triggerCtrlShortcut(link, 0x51);  // App Exposé (Ctrl+Down)
        } else if (swipeMask == PanelLink.SWIPE_LEFT) {
            triggerCtrlShortcut(link, 0x4F);  // Next Space (Ctrl+Right)
        } else if (swipeMask == PanelLink.SWIPE_RIGHT) {
            triggerCtrlShortcut(link, 0x50);  // Previous Space (Ctrl+Left)
        }
    }

    private void cancelDirectTouch(PanelLink link, long nanos) {
        if (directPointerId >= 0) {
            link.touch(nanos, 0, PanelLink.CANCEL, directLastX, directLastY);
            directPointerId = -1;
        }
    }

    private void finishActiveGesture(PanelLink link, long nanos, boolean cancelled) {
        int endPhase = cancelled ? PanelLink.PHASE_CANCELLED : PanelLink.PHASE_ENDED;
        if (state == GestureState.TWO_SCROLL) {
            link.scroll(nanos, endPhase, PanelLink.SCROLL_PIXEL, 0f, 0f);
        } else if (state == GestureState.TWO_PINCH) {
            link.gesture(nanos, PanelLink.GESTURE_SCALE, endPhase, 0, 0, 0f, 0f);
        } else if (state == GestureState.MULTI_SWIPE) {
            if (!cancelled && !gSwipeTriggered && gSwipeTravel >= 28f * dp) {
                gSwipeTriggered = true;
                fireSwipeShortcut(link, gSwipeMask);
            }
            float progress = Math.min(1f, gSwipeTravel / (140f * dp));
            link.gesture(nanos, PanelLink.GESTURE_DOCK_SWIPE, endPhase, gSwipeMask, gSwipeMotion, progress, 0f);
        } else if (state == GestureState.TRACKPAD_ONE && tpDragging) {
            link.pointer(nanos, 0, PanelLink.BTN_NONE, 0f, 0f);
            tpDragging = false;
        }
        cancelLongPress();
        cancelDirectTouch(link, nanos);
        tpPointerId = -1;
        state = GestureState.IDLE;
    }

    void onDisconnected() {
        cancelLongPress();
        if (pendingClickRelease != null) {
            handler.removeCallbacks(pendingClickRelease);
            pendingClickRelease = null;
        }
        if (pendingShortcutRelease != null) {
            handler.removeCallbacks(pendingShortcutRelease);
            pendingShortcutRelease = null;
        }
        directPointerId = -1;
        tpPointerId = -1;
        tpDragging = false;
        gSwipeTriggered = false;
        state = GestureState.IDLE;
        modCtrl = modOpt = modCmd = 0;
    }

    void onTouchEvent(MotionEvent e, RectF screen, PanelLink link) {
        if (link == null || screen.isEmpty()) return;
        final int action = e.getActionMasked();
        final long nanos = timeOf(e);
        final int count = e.getPointerCount();

        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                flushPendingClick();
                float px = e.getX(0), py = e.getY(0);
                if (mode == Mode.DIRECT_TOUCH) {
                    state = GestureState.DIRECT_ONE;
                    directPointerId = e.getPointerId(0);
                    directLastX = normX(px, screen);
                    directLastY = normY(py, screen);
                    curX = directLastX;
                    curY = directLastY;
                    link.touch(nanos, 0, PanelLink.DOWN, directLastX, directLastY);
                } else {
                    state = GestureState.TRACKPAD_ONE;
                    tpPointerId = e.getPointerId(0);
                    tpDownX = tpLastX = px;
                    tpDownY = tpLastY = py;
                    tpDownTime = e.getEventTime();
                    tpMoved = false;
                    // Double-tap-and-hold starts drag immediately (standard laptop trackpad drag-lock).
                    if (tpDownTime - tpLastTapTime < 260) {
                        tpDragging = true;
                        link.pointer(nanos, 0, PanelLink.BTN_LEFT, 0f, 0f);
                    } else {
                        tpDragging = false;
                        final PanelLink l = link;
                        tpLongPress = () -> {
                            if (state == GestureState.TRACKPAD_ONE && !tpMoved && !tpDragging) {
                                tpDragging = true;
                                l.pointer(0, 0, PanelLink.BTN_LEFT, 0f, 0f);
                            }
                        };
                        handler.postDelayed(tpLongPress, 340);
                    }
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_DOWN: {
                flushPendingClick();
                cancelLongPress();
                if (state == GestureState.TRACKPAD_ONE && tpDragging) {
                    link.pointer(nanos, 0, PanelLink.BTN_NONE, 0f, 0f);
                    tpDragging = false;
                }
                cancelDirectTouch(link, nanos);
                if (count == 2) {
                    if (state == GestureState.TWO_SCROLL || state == GestureState.TWO_PINCH) break;
                    gStartCx = gLastCx = centroidX(e, -1);
                    gStartCy = gLastCy = centroidY(e, -1);
                    gStartDist = gLastDist = twoFingerDist(e);
                    gDownTime = e.getEventTime();
                    if (mode == Mode.DIRECT_TOUCH) {
                        // Position the cursor right under the two fingers so scroll/pinch/right-click
                        // targets the exact window being touched.
                        curX = normX(gStartCx, screen);
                        curY = normY(gStartCy, screen);
                        link.pointer(nanos, PanelLink.PTR_ABSOLUTE, PanelLink.BTN_NONE, curX, curY);
                    }
                    state = GestureState.TWO_PENDING;
                } else if (count >= 3) {
                    if (state == GestureState.TWO_SCROLL) {
                        link.scroll(nanos, PanelLink.PHASE_CANCELLED, PanelLink.SCROLL_PIXEL, 0f, 0f);
                    } else if (state == GestureState.TWO_PINCH) {
                        link.gesture(nanos, PanelLink.GESTURE_SCALE, PanelLink.PHASE_CANCELLED, 0, 0, 0f, 0f);
                    }
                    if (state != GestureState.MULTI_SWIPE) {
                        gStartCx = gLastCx = centroidX(e, -1);
                        gStartCy = gLastCy = centroidY(e, -1);
                        gSwipeTravel = 0f;
                        gSwipeMask = gSwipeMotion = 0;
                        gSwipeTriggered = false;
                        state = GestureState.MULTI_PENDING;
                    }
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (state == GestureState.DIRECT_ONE && count == 1) {
                    int idx = e.findPointerIndex(directPointerId);
                    if (idx < 0) break;
                    for (int h = 0; h <= e.getHistorySize(); ++h) {
                        boolean last = h == e.getHistorySize();
                        long at = last ? nanos : (Build.VERSION.SDK_INT >= 34
                                ? e.getHistoricalEventTimeNanos(h) : e.getHistoricalEventTime(h) * 1_000_000L);
                        float px = last ? e.getX(idx) : e.getHistoricalX(idx, h);
                        float py = last ? e.getY(idx) : e.getHistoricalY(idx, h);
                        directLastX = normX(px, screen);
                        directLastY = normY(py, screen);
                        curX = directLastX;
                        curY = directLastY;
                        link.touch(at, 0, PanelLink.MOVE, directLastX, directLastY);
                    }
                } else if (state == GestureState.TRACKPAD_ONE && count == 1) {
                    int idx = e.findPointerIndex(tpPointerId);
                    if (idx < 0) break;
                    float px = e.getX(idx), py = e.getY(idx);
                    if (!tpMoved && Math.hypot(px - tpDownX, py - tpDownY) > 12f * dp) {
                        tpMoved = true;
                        cancelLongPress();
                    }
                    if (tpMoved || tpDragging) {
                        float dx = (px - tpLastX) / dp * 1.45f;
                        float dy = (py - tpLastY) / dp * 1.45f;
                        curX = clamp01(curX + (px - tpLastX) * 1.45f / screen.width());
                        curY = clamp01(curY + (py - tpLastY) * 1.45f / screen.height());
                        link.pointer(nanos, 0,
                                tpDragging ? PanelLink.BTN_LEFT : PanelLink.BTN_NONE, dx, dy);
                    }
                    tpLastX = px;
                    tpLastY = py;
                } else if ((state == GestureState.TWO_PENDING || state == GestureState.TWO_SCROLL
                        || state == GestureState.TWO_PINCH) && count >= 2) {
                    float cx = centroidX(e, -1), cy = centroidY(e, -1);
                    float dist = twoFingerDist(e);
                    if (state == GestureState.TWO_PENDING) {
                        float moveDist = (float) Math.hypot(cx - gStartCx, cy - gStartCy);
                        float pinchDelta = Math.abs(dist - gStartDist);
                        if (pinchDelta > 18f * dp && pinchDelta > moveDist * 1.15f) {
                            state = GestureState.TWO_PINCH;
                            float dScale = gStartDist > 1f ? (dist - gLastDist) / gStartDist : 0f;
                            link.gesture(nanos, PanelLink.GESTURE_SCALE, PanelLink.PHASE_BEGAN, 0, 0, dScale, 0f);
                        } else if (moveDist > 8f * dp) {
                            state = GestureState.TWO_SCROLL;
                            float dx = (cx - gLastCx) / dp * 0.45f;
                            float dy = (cy - gLastCy) / dp * 0.45f;
                            link.scroll(nanos, PanelLink.PHASE_BEGAN, PanelLink.SCROLL_PIXEL, dx, dy);
                        }
                    } else if (state == GestureState.TWO_SCROLL) {
                        float dx = (cx - gLastCx) / dp * 0.45f;
                        float dy = (cy - gLastCy) / dp * 0.45f;
                        if (Math.abs(dx) > 0.02f || Math.abs(dy) > 0.02f) {
                            link.scroll(nanos, PanelLink.PHASE_CHANGED, PanelLink.SCROLL_PIXEL, dx, dy);
                        }
                    } else if (state == GestureState.TWO_PINCH) {
                        float dScale = gStartDist > 1f ? (dist - gLastDist) / gStartDist : 0f;
                        if (Math.abs(dScale) > 0.002f) {
                            link.gesture(nanos, PanelLink.GESTURE_SCALE, PanelLink.PHASE_CHANGED, 0, 0, dScale, 0f);
                        }
                    }
                    gLastCx = cx;
                    gLastCy = cy;
                    gLastDist = dist;
                } else if ((state == GestureState.MULTI_PENDING || state == GestureState.MULTI_SWIPE) && count >= 3) {
                    float cx = centroidX(e, -1), cy = centroidY(e, -1);
                    if (state == GestureState.MULTI_PENDING) {
                        float dx = cx - gStartCx, dy = cy - gStartCy;
                        float dist = (float) Math.hypot(dx, dy);
                        if (dist > 16f * dp) {
                            state = GestureState.MULTI_SWIPE;
                            if (Math.abs(dx) >= Math.abs(dy)) {
                                gSwipeMotion = PanelLink.MOTION_HORIZONTAL;
                                gSwipeMask = dx < 0 ? PanelLink.SWIPE_LEFT : PanelLink.SWIPE_RIGHT;
                                gSwipeTravel = Math.abs(dx);
                            } else {
                                gSwipeMotion = PanelLink.MOTION_VERTICAL;
                                gSwipeMask = dy < 0 ? PanelLink.SWIPE_UP : PanelLink.SWIPE_DOWN;
                                gSwipeTravel = Math.abs(dy);
                            }
                            float progress = Math.min(1f, gSwipeTravel / (140f * dp));
                            float step = gSwipeMotion == PanelLink.MOTION_HORIZONTAL
                                    ? (cx - gLastCx) / (140f * dp) : (cy - gLastCy) / (140f * dp);
                            link.gesture(nanos, PanelLink.GESTURE_DOCK_SWIPE, PanelLink.PHASE_BEGAN,
                                    gSwipeMask, gSwipeMotion, progress, step);
                        }
                    } else {
                        float step = gSwipeMotion == PanelLink.MOTION_HORIZONTAL
                                ? (cx - gLastCx) / (140f * dp) : (cy - gLastCy) / (140f * dp);
                        gSwipeTravel = gSwipeMotion == PanelLink.MOTION_HORIZONTAL
                                ? Math.abs(cx - gStartCx) : Math.abs(cy - gStartCy);
                        float progress = Math.min(1f, gSwipeTravel / (140f * dp));
                        link.gesture(nanos, PanelLink.GESTURE_DOCK_SWIPE, PanelLink.PHASE_CHANGED,
                                gSwipeMask, gSwipeMotion, progress, step);
                    }
                    if (state == GestureState.MULTI_SWIPE && !gSwipeTriggered && gSwipeTravel >= 44f * dp) {
                        gSwipeTriggered = true;
                        fireSwipeShortcut(link, gSwipeMask);
                    }
                    gLastCx = cx;
                    gLastCy = cy;
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                int remaining = count - 1;
                if (state == GestureState.TWO_PENDING && remaining == 1) {
                    // Two-finger tap -> native macOS right-click at cursor / tap midpoint.
                    long dt = e.getEventTime() - gDownTime;
                    if (dt < 320) {
                        if (mode == Mode.DIRECT_TOUCH) {
                            schedulePointerClick(link, nanos, PanelLink.PTR_ABSOLUTE, PanelLink.BTN_RIGHT, curX, curY);
                        } else {
                            schedulePointerClick(link, nanos, 0, PanelLink.BTN_RIGHT, 0f, 0f);
                        }
                    }
                    state = GestureState.IDLE;
                } else if ((state == GestureState.TWO_SCROLL || state == GestureState.TWO_PINCH) && remaining < 2) {
                    finishActiveGesture(link, nanos, false);
                } else if (state == GestureState.MULTI_SWIPE && remaining < 3) {
                    finishActiveGesture(link, nanos, false);
                } else if (state == GestureState.MULTI_PENDING && remaining < 3) {
                    state = GestureState.IDLE;
                }
                break;
            }
            case MotionEvent.ACTION_UP: {
                if (state == GestureState.DIRECT_ONE) {
                    int idx = e.findPointerIndex(directPointerId);
                    if (idx >= 0) {
                        directLastX = normX(e.getX(idx), screen);
                        directLastY = normY(e.getY(idx), screen);
                        curX = directLastX;
                        curY = directLastY;
                    }
                    link.touch(nanos, 0, PanelLink.UP, directLastX, directLastY);
                    directPointerId = -1;
                    state = GestureState.IDLE;
                } else if (state == GestureState.TRACKPAD_ONE) {
                    cancelLongPress();
                    if (tpDragging) {
                        link.pointer(nanos, 0, PanelLink.BTN_NONE, 0f, 0f);
                        tpDragging = false;
                    } else if (!tpMoved && e.getEventTime() - tpDownTime < 320) {
                        schedulePointerClick(link, nanos, 0, PanelLink.BTN_LEFT, 0f, 0f);
                        tpLastTapTime = e.getEventTime();
                    }
                    tpPointerId = -1;
                    state = GestureState.IDLE;
                } else {
                    finishActiveGesture(link, nanos, false);
                }
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                finishActiveGesture(link, nanos, true);
                break;
            default:
                break;
        }
    }
}
