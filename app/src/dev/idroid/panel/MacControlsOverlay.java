// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;

/**
 * macOS overlay drawn over PanelView:
 * - A compact, draggable translucent floating pill (Touch/Trackpad mode toggle + Soft Keyboard toggle).
 * - A slim macOS accessory bar docked directly above the Android soft keyboard (Esc, Tab,
 *   sticky Ctrl/Opt/Cmd modifiers, arrow keys, and dismiss) whenever the IME is visible.
 */
final class MacControlsOverlay extends FrameLayout {
    interface Callback {
        void onToggleInputMode();
        void onToggleKeyboard();
        void onHideKeyboard();
        void onTapKey(int hidUsage);
        void onToggleModifier(int hidUsage);
    }

    private static final String PREFS = "idroid_mac";
    private static final String KEY_PILL_X = "mac_pill_x";
    private static final String KEY_PILL_Y = "mac_pill_y";

    private static final int PILL_FILL = 0x8C1C1C1E;
    private static final int PILL_STROKE = 0x45FFFFFF;
    private static final int BAR_FILL = 0xE61C1C1E;
    private static final int KEY_FILL = 0xFF2C2C2E;
    private static final int KEY_ACTIVE = 0xFF0A84FF;
    private static final int KEY_LOCKED = 0xFF30D158;
    private static final int ICON_COLOR = 0xFFE5E5EA;
    private static final int ICON_ACTIVE = 0xFF5AC8FA;
    private static final int GRIP_COLOR = 0x66FFFFFF;

    private final SharedPreferences prefs;
    private final float dp;
    private final float touchSlopSq;
    private final RectF screen = new RectF();
    private final PillBar pill;
    private final ModeIconButton modeBtn;
    private final KeyboardIconButton kbBtn;
    private final LinearLayout keyBar;
    private final TextView ctrlKey, optKey, cmdKey;
    private int cutoutTop, cutoutLeft, cutoutRight;
    private int imeBottom;
    private boolean hasBounds;
    private boolean hasPillPos;
    private float pillRelX = 1f, pillRelY = 0.08f;

    MacControlsOverlay(Context context, Callback cb) {
        super(context);
        dp = context.getResources().getDisplayMetrics().density;
        float slop = ViewConfiguration.get(context).getScaledTouchSlop();
        touchSlopSq = slop * slop;
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs.contains(KEY_PILL_X) && prefs.contains(KEY_PILL_Y)) {
            hasPillPos = true;
            pillRelX = clamp01(prefs.getFloat(KEY_PILL_X, 1f));
            pillRelY = clamp01(prefs.getFloat(KEY_PILL_Y, 0.08f));
        }

        // ---- Floating pill (drag grip + Touch/Trackpad toggle + Keyboard toggle) ----
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(PILL_FILL);
        pillBg.setCornerRadius(18 * dp);
        pillBg.setStroke(Math.max(1, Math.round(1f * dp)), PILL_STROKE);

        pill = new PillBar(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(pillBg);
        int padH = Math.round(6 * dp), padV = Math.round(2 * dp);
        pill.setPadding(padH, padV, padH, padV);
        pill.setClickable(true);
        pill.setFocusable(false);

        int btnW = Math.round(42 * dp), btnH = Math.round(34 * dp);
        DragGrip grip = new DragGrip(context, dp);
        LinearLayout.LayoutParams gripLp = new LinearLayout.LayoutParams(Math.round(14 * dp), btnH);
        gripLp.rightMargin = Math.round(2 * dp);
        pill.addView(grip, gripLp);

        modeBtn = new ModeIconButton(context, dp, cb::onToggleInputMode);
        modeBtn.setContentDescription(context.getString(R.string.mac_input_mode_toggle));
        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(btnW, btnH);
        modeLp.rightMargin = Math.round(4 * dp);
        pill.addView(modeBtn, modeLp);

        kbBtn = new KeyboardIconButton(context, dp, cb::onToggleKeyboard);
        kbBtn.setContentDescription(context.getString(R.string.mac_keyboard_toggle));
        pill.addView(kbBtn, new LinearLayout.LayoutParams(btnW, btnH));
        addView(pill, new LayoutParams(0, 0));

        // ---- Slim macOS accessory bar docked directly above the Android soft keyboard ----
        keyBar = new LinearLayout(context);
        keyBar.setOrientation(LinearLayout.HORIZONTAL);
        keyBar.setGravity(Gravity.CENTER_VERTICAL);
        keyBar.setBackgroundColor(BAR_FILL);
        keyBar.setPadding(Math.round(8 * dp), Math.round(4 * dp), Math.round(8 * dp), Math.round(4 * dp));
        keyBar.setClickable(true);
        keyBar.setFocusable(false);
        keyBar.setVisibility(GONE);

        HorizontalScrollView scroll = new HorizontalScrollView(context);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFocusable(false);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        row.addView(makeKeyButton(context, "Esc", () -> cb.onTapKey(0x29)));
        row.addView(makeKeyButton(context, "Tab", () -> cb.onTapKey(0x2B)));
        row.addView(makeKeyButton(context, "↵", () -> cb.onTapKey(0x28)));
        ctrlKey = makeKeyButton(context, "⌃ Ctrl", () -> cb.onToggleModifier(MacInput.HID_CTRL_LEFT));
        optKey = makeKeyButton(context, "⌥ Opt", () -> cb.onToggleModifier(MacInput.HID_ALT_LEFT));
        cmdKey = makeKeyButton(context, "⌘ Cmd", () -> cb.onToggleModifier(MacInput.HID_META_LEFT));
        row.addView(ctrlKey);
        row.addView(optKey);
        row.addView(cmdKey);
        row.addView(makeKeyButton(context, "←", () -> cb.onTapKey(0x50)));
        row.addView(makeKeyButton(context, "↓", () -> cb.onTapKey(0x51)));
        row.addView(makeKeyButton(context, "↑", () -> cb.onTapKey(0x52)));
        row.addView(makeKeyButton(context, "→", () -> cb.onTapKey(0x4F)));
        row.addView(makeKeyButton(context, "Del", () -> cb.onTapKey(0x4C)));

        scroll.addView(row, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f);
        keyBar.addView(scroll, scrollLp);

        TextView hideBtn = makeKeyButton(context, "⌄", cb::onHideKeyboard);
        hideBtn.setContentDescription(context.getString(R.string.mac_keyboard_hide));
        keyBar.addView(hideBtn);

        LayoutParams barLp = new LayoutParams(LayoutParams.MATCH_PARENT, Math.round(42 * dp), Gravity.BOTTOM);
        addView(keyBar, barLp);
    }

    private TextView makeKeyButton(Context context, String label, Runnable action) {
        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setTextColor(ICON_COLOR);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER);
        tv.setMinWidth(Math.round(42 * dp));
        tv.setPadding(Math.round(10 * dp), Math.round(6 * dp), Math.round(10 * dp), Math.round(6 * dp));
        tv.setClickable(true);
        tv.setFocusable(false);
        setKeyChipBg(tv, KEY_FILL);
        tv.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            action.run();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, Math.round(32 * dp));
        lp.leftMargin = Math.round(3 * dp);
        lp.rightMargin = Math.round(3 * dp);
        tv.setLayoutParams(lp);
        return tv;
    }

    private void setKeyChipBg(TextView tv, int fill) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(7 * dp);
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(7 * dp);
        tv.setBackground(new RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), bg, mask));
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    void updateState(MacInput input) {
        if (input == null) return;
        modeBtn.setTrackpad(input.mode() == MacInput.Mode.TRACKPAD);
        updateModChip(ctrlKey, input.ctrlState());
        updateModChip(optKey, input.optState());
        updateModChip(cmdKey, input.cmdState());
    }

    private void updateModChip(TextView tv, int state) {
        int fill = state == 2 ? KEY_LOCKED : state == 1 ? KEY_ACTIVE : KEY_FILL;
        setKeyChipBg(tv, fill);
        tv.setTextColor(state != 0 ? Color.WHITE : ICON_COLOR);
    }

    void setCutoutInsets(int top, int left, int right) {
        if (cutoutTop == top && cutoutLeft == left && cutoutRight == right) return;
        cutoutTop = top;
        cutoutLeft = left;
        cutoutRight = right;
        layoutPill();
    }

    void setImeBottom(int bottom) {
        if (imeBottom == bottom) return;
        imeBottom = Math.max(0, bottom);
        boolean open = imeBottom > 0;
        kbBtn.setActive(open);
        keyBar.setVisibility(open ? VISIBLE : GONE);
        LayoutParams lp = (LayoutParams) keyBar.getLayoutParams();
        if (lp.bottomMargin != imeBottom) {
            lp.bottomMargin = imeBottom;
            keyBar.setLayoutParams(lp);
        }
    }

    void setBounds(RectF screenRect) {
        screen.set(screenRect);
        hasBounds = !screen.isEmpty();
        layoutPill();
    }

    private int[] floatingBounds(int pillW, int pillH) {
        int margin = Math.round(10 * dp);
        int viewW = getWidth() > 0 ? getWidth() : Math.round(screen.right);
        int minLeft = Math.round(Math.max(screen.left + margin, cutoutLeft + margin));
        int maxLeft = Math.max(minLeft, Math.round(Math.min(screen.right - margin, viewW - cutoutRight - margin)) - pillW);
        int minTop = Math.round(Math.max(screen.top + margin, cutoutTop + Math.round(6 * dp)));
        int maxTop = Math.max(minTop, Math.round(screen.bottom - margin) - pillH);
        return new int[] { minLeft, maxLeft, minTop, maxTop };
    }

    private void layoutPill() {
        if (!hasBounds || getVisibility() != VISIBLE) {
            pill.setVisibility(GONE);
            pill.updateGestureExclusion();
            return;
        }
        int padH = Math.round(6 * dp), padV = Math.round(2 * dp);
        int pillW = Math.round((14 + 2 + 42 * 2 + 4) * dp) + padH * 2;
        int pillH = Math.round(34 * dp) + padV * 2;
        int[] b = floatingBounds(pillW, pillH);
        int minLeft = b[0], maxLeft = b[1], minTop = b[2], maxTop = b[3];
        int left, top;
        if (hasPillPos) {
            left = Math.round(minLeft + pillRelX * (maxLeft - minLeft));
            top = Math.round(minTop + pillRelY * (maxTop - minTop));
        } else {
            // Default: upper-right just below the macOS menu bar so it never blocks menus or the Dock.
            left = Math.max(minLeft, Math.min(maxLeft, Math.round(screen.right) - pillW - Math.round(14 * dp)));
            top = Math.max(minTop, Math.min(maxTop, Math.round(screen.top) + Math.round(44 * dp)));
        }
        placePill(left, top, pillW, pillH);
        pill.setVisibility(VISIBLE);
        pill.updateGestureExclusion();
    }

    private void placePill(int left, int top, int width, int height) {
        LayoutParams lp = (LayoutParams) pill.getLayoutParams();
        if (lp.leftMargin != left || lp.topMargin != top || lp.width != width || lp.height != height) {
            lp.leftMargin = left;
            lp.topMargin = top;
            lp.width = width;
            lp.height = height;
            pill.setLayoutParams(lp);
        }
    }

    private final class PillBar extends LinearLayout {
        private final Rect exclusionRect = new Rect();
        private final List<Rect> exclusionList = Collections.singletonList(exclusionRect);
        private float downRawX, downRawY;
        private int startLeft, startTop;
        private boolean dragging;

        PillBar(Context context) {
            super(context);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            updateGestureExclusion();
        }

        void updateGestureExclusion() {
            if (Build.VERSION.SDK_INT < 29) return;
            if (getVisibility() == VISIBLE && getWidth() > 0 && getHeight() > 0) {
                exclusionRect.set(0, 0, getWidth(), getHeight());
                setSystemGestureExclusionRects(exclusionList);
            } else {
                setSystemGestureExclusionRects(Collections.emptyList());
            }
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    startLeft = lp.leftMargin;
                    startTop = lp.topMargin;
                    dragging = false;
                    return false;
                }
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downRawX;
                    float dy = e.getRawY() - downRawY;
                    if (dx * dx + dy * dy > touchSlopSq) {
                        dragging = true;
                        return true;
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    return false;
                default:
                    return false;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
                    downRawX = e.getRawX();
                    downRawY = e.getRawY();
                    startLeft = lp.leftMargin;
                    startTop = lp.topMargin;
                    dragging = false;
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downRawX;
                    float dy = e.getRawY() - downRawY;
                    if (!dragging && dx * dx + dy * dy > touchSlopSq) dragging = true;
                    if (dragging) {
                        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) getLayoutParams();
                        int[] b = floatingBounds(lp.width, lp.height);
                        int newLeft = Math.max(b[0], Math.min(b[1], Math.round(startLeft + dx)));
                        int newTop = Math.max(b[2], Math.min(b[3], Math.round(startTop + dy)));
                        placePill(newLeft, newTop, lp.width, lp.height);
                        pillRelX = b[1] > b[0] ? (float) (newLeft - b[0]) / (b[1] - b[0]) : 1f;
                        pillRelY = b[3] > b[2] ? (float) (newTop - b[2]) / (b[3] - b[2]) : 0f;
                        hasPillPos = true;
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (dragging) {
                        dragging = false;
                        prefs.edit().putFloat(KEY_PILL_X, pillRelX).putFloat(KEY_PILL_Y, pillRelY).apply();
                    }
                    return true;
                default:
                    return super.onTouchEvent(e);
            }
        }
    }

    private static final class DragGrip extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float dp;

        DragGrip(Context context, float dp) {
            super(context);
            this.dp = dp;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(GRIP_COLOR);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            float r = 1.25f * dp, dx = 2.4f * dp, dy = 4.4f * dp;
            for (int row = -1; row <= 1; ++row) {
                canvas.drawCircle(cx - dx, cy + row * dy, r, paint);
                canvas.drawCircle(cx + dx, cy + row * dy, r, paint);
            }
        }
    }

    /** Crisp vector toggle icon: touch ripples (Direct Touch) vs arrow pointer (Trackpad). */
    private static final class ModeIconButton extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();
        private final float dp;
        private boolean trackpad;

        ModeIconButton(Context context, float dp, Runnable action) {
            super(context);
            this.dp = dp;
            setClickable(true);
            setFocusable(false);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(14 * dp);
            setBackground(new RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), null, mask));
            setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                action.run();
            });
        }

        void setTrackpad(boolean trackpad) {
            if (this.trackpad == trackpad) return;
            this.trackpad = trackpad;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            paint.setColor(trackpad ? ICON_ACTIVE : ICON_COLOR);
            if (trackpad) {
                // Classic macOS pointer arrow.
                paint.setStyle(Paint.Style.FILL);
                arrow.reset();
                arrow.moveTo(cx - 4.5f * dp, cy - 7.5f * dp);
                arrow.lineTo(cx - 4.5f * dp, cy + 6.5f * dp);
                arrow.lineTo(cx - 0.8f * dp, cy + 3.0f * dp);
                arrow.lineTo(cx + 2.2f * dp, cy + 7.5f * dp);
                arrow.lineTo(cx + 4.2f * dp, cy + 6.4f * dp);
                arrow.lineTo(cx + 1.2f * dp, cy + 2.0f * dp);
                arrow.lineTo(cx + 5.8f * dp, cy + 2.0f * dp);
                arrow.close();
                canvas.drawPath(arrow, paint);
            } else {
                // Direct touch concentric touch point icon.
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(1.5f * dp);
                canvas.drawCircle(cx, cy, 7.2f * dp, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy, 3.0f * dp, paint);
            }
        }
    }

    /** Crisp vector keyboard icon. */
    private static final class KeyboardIconButton extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float dp;
        private boolean active;

        KeyboardIconButton(Context context, float dp, Runnable action) {
            super(context);
            this.dp = dp;
            setClickable(true);
            setFocusable(false);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(14 * dp);
            setBackground(new RippleDrawable(ColorStateList.valueOf(0x38FFFFFF), null, mask));
            setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                action.run();
            });
        }

        void setActive(boolean active) {
            if (this.active == active) return;
            this.active = active;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() * 0.5f, cy = getHeight() * 0.5f;
            int col = active ? ICON_ACTIVE : ICON_COLOR;
            paint.setColor(col);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f * dp);
            float w = 18f * dp, h = 12.5f * dp;
            canvas.drawRoundRect(cx - w * 0.5f, cy - h * 0.5f, cx + w * 0.5f, cy + h * 0.5f, 2.5f * dp, 2.5f * dp, paint);
            paint.setStyle(Paint.Style.FILL);
            float kw = 2.0f * dp, kh = 2.0f * dp;
            for (int c = -2; c <= 2; ++c) {
                float x = cx + c * 3.0f * dp - kw * 0.5f;
                canvas.drawRect(x, cy - 3.6f * dp, x + kw, cy - 3.6f * dp + kh, paint);
            }
            for (int c = -1; c <= 1; ++c) {
                float x = cx + c * 3.2f * dp - kw * 0.5f;
                canvas.drawRect(x, cy - 0.6f * dp, x + kw, cy - 0.6f * dp + kh, paint);
            }
            canvas.drawRoundRect(cx - 4.5f * dp, cy + 2.4f * dp, cx + 4.5f * dp, cy + 4.1f * dp, 0.8f * dp, 0.8f * dp, paint);
        }
    }
}
