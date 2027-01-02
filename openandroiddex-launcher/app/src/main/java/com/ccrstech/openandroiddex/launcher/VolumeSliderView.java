package com.ccrstech.openandroiddex.launcher;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

/**
 * v20.27: finger-friendly volume sliders for the OAD taskbar flyouts.
 *
 * <p>Android's stock {@code SeekBar} has a thin track and a small thumb that need pixel
 * accuracy with a fingertip, which made the OAD volume rows hard to use on the external
 * touchscreen. This custom view keeps the whole 52dp row as the hit area: tap anywhere to
 * jump, slide horizontally with one finger, mouse-wheel to nudge one step, and the current
 * value is printed beside the label. The companion {@link VolumeHudView} is the Douyin /
 * 红果 style upright volume bar that pops up at the screen edge while you slide.
 */
final class VolumeSliderView extends View {

    interface Listener {
        void onStart(VolumeSliderView v);

        void onChanged(VolumeSliderView v, int value, boolean fromUser);

        void onStop(VolumeSliderView v, int value);
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;
    private int max = 15;
    private int value = 0;
    private int accent = 0xFF2F6FED;
    private int track = 0xFF39475C;
    private int thumbColor = 0xFFF2F5FA;
    private Listener listener;
    private boolean tracking;
    private boolean moved;

    VolumeSliderView(Context ctx, int accent, int track, int thumb) {
        super(ctx);
        this.accent = accent;
        this.track = track;
        this.thumbColor = thumb;
        density = ctx.getResources().getDisplayMetrics().density;
        setFocusable(true);
        setClickable(true);
        setWillNotDraw(false);
        textPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
    }

    void setRange(int max, int value) {
        this.max = Math.max(1, max);
        this.value = clamp(value);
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
        int w = MeasureSpec.getSize(widthSpec);
        int h = Math.round(dp(52));
        setMeasuredDimension(resolveSize(Math.max(1, w), widthSpec),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        float pad = dp(14);
        float cy = h / 2f;
        float trackH = dp(12);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(track);
        c.drawRoundRect(new RectF(pad, cy - trackH / 2f, w - pad, cy + trackH / 2f),
                trackH / 2f, trackH / 2f, paint);
        float t = max > 0 ? value / (float) max : 0f;
        float tx = pad + (w - 2 * pad) * t;
        if (tx > pad + 1f) {
            paint.setColor(accent);
            c.drawRoundRect(new RectF(pad, cy - trackH / 2f, tx, cy + trackH / 2f),
                    trackH / 2f, trackH / 2f, paint);
        }
        float r = tracking ? dp(15) : dp(13);
        paint.setColor(0x33000000);
        c.drawCircle(tx, cy + dp(1.5f), r, paint);
        paint.setColor(thumbColor);
        c.drawCircle(tx, cy, r, paint);
        paint.setColor(accent);
        c.drawCircle(tx, cy, r - dp(4), paint);
    }

    private void setFromX(float x) {
        float w = getWidth();
        if (w <= 0 || max <= 0) return;
        float pad = dp(14);
        float t = (x - pad) / Math.max(1f, w - 2 * pad);
        t = Math.max(0f, Math.min(1f, t));
        int v = Math.round(t * max);
        if (v != value) {
            value = v;
            invalidate();
            if (listener != null) listener.onChanged(this, value, true);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!isEnabled()) return false;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                tracking = true;
                moved = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                if (listener != null) listener.onStart(this);
                setFromX(ev.getX());
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!tracking) return false;
                moved = true;
                setFromX(ev.getX());
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (!tracking) return false;
                tracking = false;
                moved = true;
                invalidate();
                if (listener != null) listener.onStop(this, value);
                return true;
            default:
                return super.onTouchEvent(ev);
        }
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_SCROLL) {
            float v = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
            if (v == 0f) v = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
            if (v != 0f) {
                int next = clamp(value + (v > 0 ? 1 : -1));
                if (next != value) {
                    value = next;
                    invalidate();
                    if (listener != null) {
                        listener.onChanged(this, value, true);
                        listener.onStop(this, value);
                    }
                }
                return true;
            }
        }
        return super.onGenericMotionEvent(ev);
    }
}
