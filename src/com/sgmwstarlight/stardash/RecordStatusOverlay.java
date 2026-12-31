package com.sgmwstarlight.stardash;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.drawable.GradientDrawable;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * A small draggable chip that shows whether the recorder is running. Position is saved so it stays
 * where the driver put it. Uses the same overlay permission as the floating camera views; must be
 * called on the main thread only. The window is WRAP_CONTENT, so the background grows with the text.
 */
final class RecordStatusOverlay {
    private static final String TAG = "StarDash";
    private static final int W_FALLBACK = 190, H_FALLBACK = 44, TOUCH_SLOP = 8;
    /** Background alpha (0..255); 50 keeps the chip readable without covering the camera view. */
    private static final int BG_ALPHA = 50;

    private final Context context;
    private final Config config;
    private final WindowManager wm;
    private LinearLayout view;
    private View dot;
    private TextView label;
    private String shown = "";
    private int shownColor;
    private float downX, downY;
    private int downLpX, downLpY;
    private boolean moved;

    RecordStatusOverlay(Context context, Config config) {
        this.context = context;
        this.config = config;
        this.wm = (WindowManager) context.getSystemService(Context.WINDOW_SERVICE);
    }

    /** Creates/updates/hides the chip. Text and colour are only applied when they changed. */
    void update(boolean enabled, String text, int color) {
        if (!enabled) {
            remove();
            return;
        }
        if (view == null && !create()) return;
        if (!text.equals(shown) || color != shownColor) {
            shown = text;
            shownColor = color;
            label.setText(text);
            dot.setBackground(dot(color));
            relayout(); // WRAP_CONTENT window must be re-measured when the text width changes
        }
    }

    /** Re-applies the palette after a day/night configuration change. */
    void applyTheme() {
        if (view == null) return;
        view.setBackground(chipBg());
        label.setTextColor(Ui.TEXT);
        relayout();
    }

    void remove() {
        if (view == null) return;
        try {
            wm.removeView(view);
        } catch (RuntimeException e) {
            Log.w(TAG, "status chip remove failed: " + e);
        }
        view = null;
        shown = "";
    }

    private boolean create() {
        view = new LinearLayout(context);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        view.setBackground(chipBg());
        view.setPadding(16, 6, 16, 6);

        dot = new View(context);
        view.addView(dot, new LinearLayout.LayoutParams(12, 12));

        label = Ui.text(context, "", 16, Ui.TEXT, true);
        label.setPadding(12, 0, 0, 0);
        label.setSingleLine(true);
        view.addView(label);

        int[] pos = config.statusOverlayPos();
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_SYSTEM_ALERT,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = pos[0];
        lp.y = pos[1];
        lp.setTitle("StarDashRecordStatus");
        clamp(lp);
        view.setOnTouchListener(this::onTouch);
        try {
            wm.addView(view, lp);
        } catch (RuntimeException e) {
            Log.w(TAG, "status chip overlay failed: " + e);
            view = null;
            return false;
        }
        return true;
    }

    /** Translucent chip background in the current palette. */
    private static GradientDrawable chipBg() {
        int c = Ui.CARD;
        return Ui.round(Color.argb(BG_ALPHA, Color.red(c), Color.green(c), Color.blue(c)), 14);
    }

    private void relayout() {
        if (view == null) return;
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) view.getLayoutParams();
        if (lp == null) return;
        clamp(lp);
        try {
            wm.updateViewLayout(view, lp);
        } catch (RuntimeException ignored) {
        }
    }

    private boolean onTouch(View v, MotionEvent e) {
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) v.getLayoutParams();
        if (lp == null) return false;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getRawX();
                downY = e.getRawY();
                downLpX = lp.x;
                downLpY = lp.y;
                moved = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                int dx = Math.round(e.getRawX() - downX), dy = Math.round(e.getRawY() - downY);
                if (Math.abs(dx) + Math.abs(dy) > TOUCH_SLOP) moved = true;
                if (!moved) return true;
                lp.x = downLpX + dx;
                lp.y = downLpY + dy;
                clamp(lp);
                try {
                    wm.updateViewLayout(v, lp);
                } catch (RuntimeException ignored) {
                }
                return true;
            case MotionEvent.ACTION_UP:
                if (moved) {
                    config.putStatusOverlayPos(lp.x, lp.y);
                } else {
                    context.startActivity(new Intent(context, MainActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                }
                return true;
            default:
                return false;
        }
    }

    /** Keeps the chip on screen when it is dragged or restored from a saved position. */
    private void clamp(WindowManager.LayoutParams lp) {
        int w = W_FALLBACK, h = H_FALLBACK;
        if (view != null) {
            view.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            if (view.getMeasuredWidth() > 0) w = view.getMeasuredWidth();
            if (view.getMeasuredHeight() > 0) h = view.getMeasuredHeight();
        }
        Point size = new Point();
        try {
            wm.getDefaultDisplay().getRealSize(size);
        } catch (RuntimeException e) {
            size.set(1920, 1080);
        }
        lp.x = Math.max(0, Math.min(Math.max(0, size.x - w), lp.x));
        lp.y = Math.max(0, Math.min(Math.max(0, size.y - h), lp.y));
    }

    private static GradientDrawable dot(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(6);
        d.setSize(12, 12);
        return d;
    }
}
