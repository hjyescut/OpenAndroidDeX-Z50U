package com.ccrstech.openandroiddex.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/**
 * v20.27: the upright, Douyin/红果-style volume bar shown beside the screen edge while the
 * user drags a volume slider in the OAD flyouts (and opened directly by the "大音量条" chip).
 *
 * <p>Touch anywhere on the bar and slide up/down: the whole window is the hit area, the
 * thumb is large, and the value is printed as "8 / 15". Pops up with a soft slide-in and
 * fades away after the finger leaves it (the activity owns that timer).
 */
final class VolumeHudView extends View {

    interface Listener {
        void onChanged(VolumeHudView v, int value);

        void onStop(VolumeHudView v, int value);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private int max = 15;
    private int value = 0;
    private int accent = 0xFF2F6FED;
    private int track = 0xFF39475C;
    private String label = "媒体音量";
    private Listener listener;
    private boolean touching;

    VolumeHudView(Context ctx, int accent, int track) {
        super(ctx);
        this.accent = accent;
        this.track = track;
        density = ctx.getResources().getDisplayMetrics().density;
        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        setFocusable(true);
        setClickable(true);
        setWillNotDraw(false);
    }

    void setRange(int max, int value, String label) {
        this.max = Math.max(1, max);
        this.value = clamp(value);
        if (label != null && !label.isEmpty()) this.label = label;
        invalidate();
    }

    void setValue(int value) {
        int v = clamp(value);
        if (v != this.value) {
            this.value = v;
            invalidate();
        }
    }

    int getValue() {
        return value;
    }

    int getMax() {
        return max;
    }

    void setListener(Listener l) {
        listener = l;
    }

    private int clamp(int v) {
        return Math.max(0, Math.min(max, v));
    }

    private float dp(float v) {
        return v * density;
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = Math.round(dp(72));
        int h = Math.round(dp(340));
        setMeasuredDimension(w, h);
    }

    private float trackTop() {
        return dp(58);
    }

    private float trackBottom() {
        return getHeight() - dp(58);
    }

    private float trackCenter() {
        return getWidth() / 2f;
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float cx = w / 2f;
        float top = trackTop(), bottom = trackBottom();
        float tw = dp(16);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(track);
        c.drawRoundRect(new RectF(cx - tw / 2f, top, cx + tw / 2f, bottom), tw / 2f, tw / 2f, paint);
        float t = max > 0 ? value / (float) max : 0f;
        float ty = bottom - (bottom - top) * t;
        if (bottom - ty > 1f) {
            paint.setColor(accent);
            c.drawRoundRect(new RectF(cx - tw / 2f, ty, cx + tw / 2f, bottom),
                    tw / 2f, tw / 2f, paint);
        }
        float r = touching ? dp(19) : dp(17);
        paint.setColor(0x33000000);
        c.drawCircle(cx, ty + dp(1.5f), r, paint);
        paint.setColor(0xFFF2F5FA);
        c.drawCircle(cx, ty, r, paint);
        paint.setColor(accent);
        c.drawCircle(cx, ty, r - dp(5), paint);

        text.setTextAlign(Paint.Align.CENTER);
        text.setColor(0xFFF2F5FA);
        text.setTextSize(dp(12));
        c.drawText(label, cx, dp(30), text);
        text.setColor(0xFFAAB4C3);
        text.setTextSize(dp(11.5f));
        c.drawText(value + " / " + max, cx, h - dp(24), text);
    }

    private void setFromY(float y) {
        float top = trackTop(), bottom = trackBottom();
        float t = (bottom - y) / Math.max(1f, bottom - top);
        t = Math.max(0f, Math.min(1f, t));
        int v = Math.round(t * max);
        if (v != value) {
            value = v;
            invalidate();
            if (listener != null) listener.onChanged(this, value);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touching = true;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                setFromY(ev.getY());
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                setFromY(ev.getY());
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                touching = false;
                invalidate();
                if (listener != null) listener.onStop(this, value);
                return true;
            default:
                return super.onTouchEvent(ev);
        }
    }
}
