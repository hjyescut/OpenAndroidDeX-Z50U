package com.ccrstech.openandroiddex.launcher;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;

/**
 * Invisible full-screen window on the external display while OAD is in mirror
 * mode. The mirror picture itself is a SurfaceControl layer owned by wmd and
 * sits above all app windows, so an input-capturing Activity cannot be seen:
 * it only receives touches/keys/mouse buttons that land on the mirrored phone
 * picture and forwards them to wmd (MIRRORTOUCH / MIRRORKEY), which injects
 * them into display 0 with the picture's aspect-fit mapping.
 *
 * <p>Separate task affinity so it lands above freeform app windows on the TV
 * display instead of joining the desktop's home task. It closes itself as soon
 * as wmd reports a mode other than mirror or the external display goes away.
 */
public class MirrorInputActivity extends Activity {

    private static final long POLL_MS = 400;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private WmClient wm;
    private boolean finishing;
    private boolean secondaryDown;
    private boolean tertiaryDown;
    /** v20.25: this touch stream targets the external mirror cast bar (tab/panel). */
    private boolean barTouching;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            if (finishing || wm == null) return;
            final int myDisplay = getWindowManager().getDefaultDisplay().getDisplayId();
            wm.post(() -> {
                String reply = wm.castState();
                PhoneCastBar.CastState s = PhoneCastBar.CastState.parse(reply);
                ui.post(() -> {
                    if (finishing) return;
                    if (s == null || !"mirror".equals(s.mode) || s.ext <= 0 || s.ext != myDisplay) {
                        finish();
                    } else {
                        ui.postDelayed(poll, POLL_MS);
                    }
                });
            });
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window w = getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        try {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } catch (Throwable ignored) {
        }
        View v = new View(this);
        v.setBackgroundColor(Color.TRANSPARENT);
        v.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(v);
        Z50UCompat.hideFreeformCaption(this);
        wm = new WmClient();
        ui.postDelayed(poll, 250);
    }

    @Override
    protected void onDestroy() {
        finishing = true;
        ui.removeCallbacksAndMessages(null);
        if (wm != null) wm.shutdown();
        super.onDestroy();
    }

    private void forwardTouch(int want, float x, float y) {
        final int ix = Math.round(x);
        final int iy = Math.round(y);
        wm.post(() -> wm.mirrorTouch(want, ix, iy));
    }

    private void forwardKey(boolean down, int code, int meta) {
        wm.post(() -> wm.mirrorKey(down, code, meta));
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (wm == null) return true;
        float x = ev.getX();
        float y = ev.getY();
        int action = ev.getActionMasked();
        // v20.25: the external mirror cast bar (tab + 投屏中心 panel) is drawn by the
        // launcher onto wmd root layers above the mirror; hit-test it here as well as in
        // the accessibility overlay, so a missing overlay token can never swallow taps.
        if (action == MotionEvent.ACTION_DOWN) {
            if (MirrorCastBar.handleExternalTouch(action, x, y)) {
                barTouching = true;
                return true;
            }
            barTouching = false;
        } else if (barTouching) {
            MirrorCastBar.handleExternalTouch(action, x, y);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                barTouching = false;
            }
            return true;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                secondaryDown = (ev.getButtonState() & MotionEvent.BUTTON_SECONDARY) != 0;
                tertiaryDown = (ev.getButtonState() & MotionEvent.BUTTON_TERTIARY) != 0;
                if (secondaryDown) {
                    forwardKey(true, KeyEvent.KEYCODE_BACK, 0);
                } else if (tertiaryDown) {
                    forwardKey(true, KeyEvent.KEYCODE_HOME, 0);
                } else {
                    forwardTouch(1, x, y);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (!secondaryDown && !tertiaryDown) forwardTouch(1, x, y);
                return true;
            case MotionEvent.ACTION_UP:
                if (secondaryDown) {
                    forwardKey(false, KeyEvent.KEYCODE_BACK, 0);
                    secondaryDown = false;
                } else if (tertiaryDown) {
                    forwardKey(false, KeyEvent.KEYCODE_HOME, 0);
                    tertiaryDown = false;
                } else {
                    forwardTouch(0, x, y);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                // v20.26: a cancel (e.g. wmd FOCUSANY pressTakenBack on the external display)
                // must not become a tap on the phone; call off the injected fingers instead.
                secondaryDown = false;
                tertiaryDown = false;
                forwardTouch(2, x, y);
                return true;
            default:
                return true;
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (wm != null) {
            int action = event.getAction();
            if (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP) {
                forwardKey(action == KeyEvent.ACTION_DOWN, event.getKeyCode(),
                        event.getMetaState());
            }
        }
        return true;
    }

    @Override
    public void onBackPressed() {
        // Back is forwarded to the phone by dispatchKeyEvent; never close here.
        forwardKey(true, KeyEvent.KEYCODE_BACK, 0);
        forwardKey(false, KeyEvent.KEYCODE_BACK, 0);
    }
}