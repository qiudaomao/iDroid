// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.util.Collections;
import java.util.List;

/**
 * Unified draggable translucent navigation pill drawn over PanelView for iOS and iPadOS.
 * Provides Home and App Switcher buttons without shrinking the guest screen or colliding
 * with Android's bottom gesture zone.
 */
final class FloatingNav extends FrameLayout {
    private static final String PREFS = "idroid";
    private static final String KEY_PILL_X = "nav_pill_x";
    private static final String KEY_PILL_Y = "nav_pill_y";

    private static final int PILL_FILL = 0x801C1C1E;
    private static final int PILL_STROKE = 0x45FFFFFF;
    private static final int ICON_COLOR = 0xFFE5E5EA;
    private static final int ICON_PRESSED = 0xFFFFFFFF;
    private static final int GRIP_COLOR = 0x66FFFFFF;

    private final RectF screen = new RectF();
    private final PillBar pillBar;
    private final SharedPreferences prefs;
    private final float dp;
    private final float touchSlopSq;
    private boolean hasBounds;
    private int cutoutTop, cutoutLeft, cutoutRight;
    private boolean hasPillPos;
    private float pillRelX = 1f;
    private float pillRelY = 0f;
    private boolean enabled;

    FloatingNav(Context context, Runnable onHome, Runnable onSwitcher) {
        super(context);
        dp = context.getResources().getDisplayMetrics().density;
        float slop = ViewConfiguration.get(context).getScaledTouchSlop();
        touchSlopSq = slop * slop;
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (prefs.contains(KEY_PILL_X) && prefs.contains(KEY_PILL_Y)) {
            hasPillPos = true;
            pillRelX = clamp01(prefs.getFloat(KEY_PILL_X, 1f));
            pillRelY = clamp01(prefs.getFloat(KEY_PILL_Y, 0f));
        }

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(PILL_FILL);
        bg.setCornerRadius(18 * dp);
        bg.setStroke(Math.max(1, Math.round(1f * dp)), PILL_STROKE);

        pillBar = new PillBar(context);
        pillBar.setOrientation(LinearLayout.HORIZONTAL);
        pillBar.setGravity(Gravity.CENTER_VERTICAL);
        pillBar.setBackground(bg);
        int padLeft = Math.round(6 * dp);
        int padRight = Math.round(8 * dp);
        int padV = Math.round(2 * dp);
        pillBar.setPadding(padLeft, padV, padRight, padV);
        // Consume stray taps on the pill so they do not leak into iOS/iPadOS underneath.
        pillBar.setClickable(true);
        pillBar.setFocusable(false);

        int btnW = Math.round(42 * dp);
        int btnH = Math.round(34 * dp);

        DragGrip grip = new DragGrip(context, dp);
        LinearLayout.LayoutParams gripLp = new LinearLayout.LayoutParams(Math.round(14 * dp), btnH);
        gripLp.rightMargin = Math.round(2 * dp);
        pillBar.addView(grip, gripLp);

        IconButton home = new IconButton(context, IconButton.Kind.HOME, onHome);
        home.setContentDescription(context.getString(R.string.nav_home));
        IconButton switcher = new IconButton(context, IconButton.Kind.SWITCHER, onSwitcher);
        switcher.setContentDescription(context.getString(R.string.nav_switcher));

        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(btnW, btnH);
        homeLp.rightMargin = Math.round(4 * dp);
        pillBar.addView(home, homeLp);
        pillBar.addView(switcher, new LinearLayout.LayoutParams(btnW, btnH));
        addView(pillBar, new LayoutParams(0, 0));
        setVisibility(GONE);
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    void setNavEnabled(boolean on) {
        if (enabled == on) return;
        enabled = on;
        setVisibility(enabled ? VISIBLE : GONE);
        layoutPill();
    }

    void setCutoutInsets(int top, int left, int right) {
        if (cutoutTop == top && cutoutLeft == left && cutoutRight == right) return;
        cutoutTop = top;
        cutoutLeft = left;
        cutoutRight = right;
        if (enabled) layoutPill();
    }

    /** Aligns the floating pill relative to PanelView's screen rectangle and the host viewport. */
    void setScreenBounds(RectF screenRect) {
        screen.set(screenRect);
        hasBounds = !screen.isEmpty();
        layoutPill();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (enabled && hasBounds) layoutPill();
    }

    private int[] floatingBounds(int pillW, int pillH) {
        int margin = Math.round(10 * dp);
        int viewW = getWidth() > 0 ? getWidth() : Math.round(screen.right);
        int viewH = getHeight() > 0 ? getHeight() : Math.round(screen.bottom);
        int minLeft = cutoutLeft + margin;
        int maxLeft = Math.max(minLeft, viewW - cutoutRight - margin - pillW);
        int minTop = Math.max(margin, cutoutTop + Math.round(6 * dp));
        int maxTop = Math.max(minTop, viewH - margin - pillH);
        return new int[] { minLeft, maxLeft, minTop, maxTop };
    }

    private void layoutPill() {
        if (!enabled || !hasBounds) {
            pillBar.setVisibility(GONE);
            pillBar.updateGestureExclusion();
            return;
        }
        int padLeft = Math.round(6 * dp);
        int padRight = Math.round(8 * dp);
        int padV = Math.round(2 * dp);
        int pillW = Math.round((14 + 2 + 42 * 2 + 4) * dp) + padLeft + padRight;
        int pillH = Math.round(34 * dp) + padV * 2;
        int[] b = floatingBounds(pillW, pillH);
        int minLeft = b[0], maxLeft = b[1], minTop = b[2], maxTop = b[3];
        int pillLeft, pillTop;
        if (hasPillPos) {
            pillLeft = Math.round(minLeft + pillRelX * (maxLeft - minLeft));
            pillTop = Math.round(minTop + pillRelY * (maxTop - minTop));
        } else {
            int margin = Math.round(14 * dp);
            int topOffset = Math.max(cutoutTop + Math.round(8 * dp), Math.round(36 * dp));
            int viewW = getWidth() > 0 ? getWidth() : Math.round(screen.right);
            boolean rightGutter = (viewW - cutoutRight - screen.right) >= pillW + margin * 2;
            int defaultLeft = rightGutter
                    ? Math.round(screen.right) + margin
                    : Math.round(screen.right) - pillW - margin;
            pillLeft = Math.max(minLeft, Math.min(maxLeft, defaultLeft));
            pillTop = Math.max(minTop, Math.min(maxTop, Math.round(screen.top) + topOffset));
        }
        placePill(pillLeft, pillTop, pillW, pillH);
        pillBar.setVisibility(VISIBLE);
        pillBar.updateGestureExclusion();
    }

    private void placePill(int left, int top, int width, int height) {
        LayoutParams lp = (LayoutParams) pillBar.getLayoutParams();
        if (lp.leftMargin != left || lp.topMargin != top || lp.width != width || lp.height != height) {
            lp.leftMargin = left;
            lp.topMargin = top;
            lp.width = width;
            lp.height = height;
            pillBar.setLayoutParams(lp);
        }
    }

    /** Bar container supporting drag-repositioning anywhere on the pill without firing button clicks. */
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
            if (enabled && getVisibility() == VISIBLE && getWidth() > 0 && getHeight() > 0) {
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
                        int minLeft = b[0], maxLeft = b[1], minTop = b[2], maxTop = b[3];
                        int newLeft = Math.max(minLeft, Math.min(maxLeft, Math.round(startLeft + dx)));
                        int newTop = Math.max(minTop, Math.min(maxTop, Math.round(startTop + dy)));
                        placePill(newLeft, newTop, lp.width, lp.height);
                        pillRelX = maxLeft > minLeft ? (float) (newLeft - minLeft) / (maxLeft - minLeft) : 1f;
                        pillRelY = maxTop > minTop ? (float) (newTop - minTop) / (maxTop - minTop) : 0f;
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

    /** Subtle 6-dot drag handle on the left edge of the floating pill. */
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
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float r = 1.25f * dp;
            float dx = 2.4f * dp;
            float dy = 4.4f * dp;
            for (int row = -1; row <= 1; ++row) {
                canvas.drawCircle(cx - dx, cy + row * dy, r, paint);
                canvas.drawCircle(cx + dx, cy + row * dy, r, paint);
            }
        }
    }

    /** Crisp vector icon button for Home and App Switcher. */
    private static final class IconButton extends View {
        enum Kind { HOME, SWITCHER }

        private final Kind kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float dp;

        IconButton(Context context, Kind kind, Runnable action) {
            super(context);
            this.kind = kind;
            this.dp = context.getResources().getDisplayMetrics().density;
            setClickable(true);
            setFocusable(true);
            GradientDrawable mask = new GradientDrawable();
            mask.setColor(Color.WHITE);
            mask.setCornerRadius(14 * dp);
            setBackground(new RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x38FFFFFF), null, mask));
            setOnClickListener(v -> {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                action.run();
            });
        }

        @Override
        protected void drawableStateChanged() {
            super.drawableStateChanged();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            paint.setColor(isPressed() ? ICON_PRESSED : ICON_COLOR);
            if (kind == Kind.HOME) {
                paint.setStyle(Paint.Style.FILL);
                float cell = 3.6f * dp;
                float gap = 2.4f * dp;
                float step = cell + gap;
                float total = 3 * cell + 2 * gap;
                float x0 = cx - total * 0.5f;
                float y0 = cy - total * 0.5f;
                float r = 0.9f * dp;
                for (int row = 0; row < 3; ++row) {
                    for (int col = 0; col < 3; ++col) {
                        float x = x0 + col * step;
                        float y = y0 + row * step;
                        canvas.drawRoundRect(x, y, x + cell, y + cell, r, r, paint);
                    }
                }
            } else {
                paint.setStyle(Paint.Style.STROKE);
                float stroke = 1.5f * dp;
                paint.setStrokeWidth(stroke);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStrokeJoin(Paint.Join.ROUND);

                float mainW = 9.2f * dp;
                float mainH = 15.6f * dp;
                float mainR = 2.2f * dp;
                float ml = cx - mainW * 0.5f;
                float mt = cy - mainH * 0.5f;
                canvas.drawRoundRect(ml, mt, ml + mainW, mt + mainH, mainR, mainR, paint);

                float sideOffset = 3.4f * dp;
                float sideHalfH = mainH * 0.36f;
                float lx = ml - sideOffset;
                float rx = ml + mainW + sideOffset;
                canvas.drawLine(lx, cy - sideHalfH, lx, cy + sideHalfH, paint);
                canvas.drawLine(rx, cy - sideHalfH, rx, cy + sideHalfH, paint);
            }
        }
    }
}
