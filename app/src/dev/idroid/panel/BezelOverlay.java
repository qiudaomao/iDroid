// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

/**
 * An iPhone Mirroring-style chassis bezel and top bar drawn over PanelView.
 *
 * Keeps the iPhone's screen clear of Android's bottom system gesture zone and display cutout so
 * native iOS edge swipes work without conflict, masks the display's corners to match an iPhone's
 * rounded panel, and places Home and App Switcher buttons in the top-right bar.
 */
final class BezelOverlay extends FrameLayout {
    private static final int FRAME_COLOR = 0xFF1C1C1E;
    private static final int OUTER_STROKE = 0xFF3A3A3C;
    private static final int INNER_STROKE = 0xFF2C2C2E;
    private static final int ICON_COLOR = 0xFFD8D8DC;
    private static final int ICON_PRESSED = 0xFFFFFFFF;

    private final Paint blackMaskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outerStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint innerStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path outerMaskPath = new Path();
    private final Path bezelPath = new Path();
    private final Path outerPath = new Path();
    private final RectF screen = new RectF();
    private final RectF frame = new RectF();
    private final RectF outerStrokeRect = new RectF();
    private final LinearLayout topBar;
    private final float dp;
    private float innerRadius;
    private boolean hasBounds;

    BezelOverlay(Context context, Runnable onHome, Runnable onSwitcher) {
        super(context);
        setWillNotDraw(false);
        dp = context.getResources().getDisplayMetrics().density;

        blackMaskPaint.setStyle(Paint.Style.FILL);
        blackMaskPaint.setColor(Color.BLACK);

        fillPaint.setStyle(Paint.Style.FILL);
        fillPaint.setColor(FRAME_COLOR);

        outerStrokePaint.setStyle(Paint.Style.STROKE);
        outerStrokePaint.setColor(OUTER_STROKE);
        outerStrokePaint.setStrokeWidth(Math.max(1f, 1.25f * dp));

        innerStrokePaint.setStyle(Paint.Style.STROKE);
        innerStrokePaint.setColor(INNER_STROKE);
        innerStrokePaint.setStrokeWidth(Math.max(1f, 0.75f * dp));

        topBar = new LinearLayout(context);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        // Leave non-button areas non-clickable so downward swipes from the top bezel fall
        // through to PanelView (Control Center / Notification Center); PanelView absorbs stray taps.
        topBar.setClickable(false);
        topBar.setFocusable(false);
        topBar.setPadding(Math.round(12 * dp), 0, Math.round(12 * dp), 0);

        IconButton home = new IconButton(context, IconButton.Kind.HOME, onHome);
        home.setContentDescription(context.getString(R.string.nav_home));
        IconButton switcher = new IconButton(context, IconButton.Kind.SWITCHER, onSwitcher);
        switcher.setContentDescription(context.getString(R.string.nav_switcher));

        int btnW = Math.round(40 * dp);
        int btnH = Math.round(30 * dp);
        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(btnW, btnH);
        homeLp.rightMargin = Math.round(4 * dp);
        topBar.addView(home, homeLp);
        topBar.addView(switcher, new LinearLayout.LayoutParams(btnW, btnH));
        addView(topBar, new LayoutParams(0, 0));
    }

    /** Aligns the bezel frame and top bar to PanelView's computed screen and frame rectangles. */
    void setBounds(RectF screenRect, RectF frameRect) {
        if (screenRect.isEmpty() || frameRect.isEmpty()) {
            hasBounds = false;
            topBar.setVisibility(GONE);
            invalidate();
            return;
        }
        screen.set(screenRect);
        frame.set(frameRect);
        float sideBezel = Math.max(0f, screen.left - frame.left);
        float barH = Math.max(0f, screen.top - frame.top);
        innerRadius = screen.width() * 0.112f;
        float topOuterR = Math.min(18f * dp, barH * 0.45f);
        float bottomOuterR = innerRadius + sideBezel * 0.85f;
        float[] outerRadii = {
                topOuterR, topOuterR, topOuterR, topOuterR,
                bottomOuterR, bottomOuterR, bottomOuterR, bottomOuterR
        };

        // Mask any rectangular GPU layer corner that lies outside the rounded chassis to pure black.
        outerMaskPath.reset();
        outerMaskPath.setFillType(Path.FillType.EVEN_ODD);
        outerMaskPath.addRect(frame.left - 4f, frame.top - 4f, frame.right + 4f, frame.bottom + 4f, Path.Direction.CW);
        outerMaskPath.addRoundRect(frame, outerRadii, Path.Direction.CW);

        // EVEN_ODD fills only the chassis ring (including the top bar and rounded screen corner
        // masks), leaving the rounded display interior untouched and transparent.
        bezelPath.reset();
        bezelPath.setFillType(Path.FillType.EVEN_ODD);
        bezelPath.addRoundRect(frame, outerRadii, Path.Direction.CW);
        bezelPath.addRoundRect(screen, innerRadius, innerRadius, Path.Direction.CW);

        float halfOuter = outerStrokePaint.getStrokeWidth() * 0.5f;
        outerStrokeRect.set(frame.left + halfOuter, frame.top + halfOuter,
                frame.right - halfOuter, frame.bottom - halfOuter);
        outerPath.reset();
        outerPath.addRoundRect(outerStrokeRect, outerRadii, Path.Direction.CW);

        int barLeft = Math.round(frame.left);
        int barTop = Math.round(frame.top);
        int barWidth = Math.max(0, Math.round(frame.width()));
        int barHeight = Math.max(0, Math.round(barH));
        LayoutParams lp = (LayoutParams) topBar.getLayoutParams();
        if (lp.leftMargin != barLeft || lp.topMargin != barTop || lp.width != barWidth || lp.height != barHeight) {
            lp.leftMargin = barLeft;
            lp.topMargin = barTop;
            lp.width = barWidth;
            lp.height = barHeight;
            topBar.setLayoutParams(lp);
        }
        topBar.setVisibility(barHeight > 0 ? VISIBLE : GONE);
        hasBounds = true;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (!hasBounds) return;
        canvas.drawPath(outerMaskPath, blackMaskPaint);
        canvas.drawPath(bezelPath, fillPaint);
        canvas.drawPath(outerPath, outerStrokePaint);
        canvas.drawRoundRect(screen, innerRadius, innerRadius, innerStrokePaint);
    }

    /** Crisp vector icon button matching macOS iPhone Mirroring's Home and App Switcher icons. */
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
            mask.setCornerRadius(9 * dp);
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
            int color = isPressed() ? ICON_PRESSED : ICON_COLOR;
            paint.setColor(color);
            if (kind == Kind.HOME) {
                // 3x3 rounded grid (Home Screen)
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
                // Center card flanked by two smaller side cards (App Switcher / Multitasking)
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

                // Side card rails peeking from left and right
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
