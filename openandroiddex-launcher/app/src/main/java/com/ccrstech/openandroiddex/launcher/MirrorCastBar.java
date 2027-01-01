package com.ccrstech.openandroiddex.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * v20.25: mirror-mode cast bar on the EXTERNAL display.
 *
 * <p>The mirror picture is a SurfaceFlinger root layer above every WindowManager window, so
 * an ordinary overlay window would be hidden behind it. This controller renders its tab and
 * panel as bitmaps from ordinary launcher Views (real fonts/styling, real DPI of the external
 * display) and sends them to wmd, which composites them on root layers just above the mirror
 * layer (MirrorBarOverlay). Touches arrive through the existing full-screen MirrorInput
 * accessibility overlay; {@link #handleExternalTouch} hit-tests the same rectangles before
 * any touch is forwarded to the phone.
 */
final class MirrorCastBar {

    private static final int C_ACCENT = 0xFF2F6FED;
    private static final int C_TEXT = 0xFFE7ECF3;
    private static final int C_DIM = 0xFF9AA7B8;
    private static final int C_FAINT = 0xFF748093;
    private static final int C_PANEL = 0xF21B2230;
    private static final int C_CHIP = 0x22FFFFFF;

    private static MirrorCastBar instance;

    private final CaptionService service;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WmClient wm = new WmClient();

    private boolean attached, polling, panelOpen, tabSent, panelSent;
    private int ext = -1, uiW = 0, uiH = 0, uiDpi = 0;
    private Context ctx;
    private float density = 1f;
    private PhoneCastBar.CastState state;
    private String lastSig = "";

    private Hit tabHit;
    private Hit activeHit;
    private final List<Hit> panelHits = new ArrayList<>();

    private MirrorCastBar(CaptionService service) {
        this.service = service;
    }

    static void attach(CaptionService service) {
        if (instance != null) instance.stop();
        instance = new MirrorCastBar(service);
        instance.attached = true;
        instance.main.post(instance::poll);
    }

    static void detach() {
        MirrorCastBar b = instance;
        instance = null;
        if (b != null) b.stop();
    }

    /** Called by the external mirror input overlay before forwarding a touch to the phone. */
    static boolean handleExternalTouch(int action, float x, float y) {
        MirrorCastBar b = instance;
        return b != null && b.attached && b.ctx != null && b.touch(action, x, y);
    }

    private void stop() {
        attached = false;
        main.removeCallbacksAndMessages(null);
        clearAll();
        try {
            wm.shutdown();
        } catch (Throwable ignored) {
        }
    }

    private void poll() {
        if (!attached || polling) return;
        polling = true;
        wm.post(() -> {
            final String cast = wm.castState();
            main.post(() -> {
                polling = false;
                if (!attached) return;
                PhoneCastBar.CastState s = PhoneCastBar.CastState.parse(cast);
                apply(s);
                main.postDelayed(this::poll, 1100L);
            });
        });
    }

    private void apply(PhoneCastBar.CastState s) {
        if (!attached) return;
        if (s == null || !"mirror".equals(s.mode) || s.ext <= 0) {
            state = null;
            clearAll();
            return;
        }
        boolean geomChanged = ctx == null || s.ext != ext || s.extW != uiW || s.extH != uiH
                || s.extDpi != uiDpi;
        if (geomChanged) {
            clearAll();
            ext = s.ext;
            uiW = s.extW;
            uiH = s.extH;
            uiDpi = s.extDpi;
            ctx = displayContext(ext);
            if (ctx == null) return;
            density = ctx.getResources().getDisplayMetrics().density;
            state = s;
            renderTab();
            if (panelOpen) renderPanel();
            lastSig = sig(s);
            return;
        }
        state = s;
        String want = sig(s);
        if (!want.equals(lastSig)) {
            lastSig = want;
            if (panelOpen) renderPanel();
        } else if (panelOpen && !panelSent) {
            renderPanel();
        } else if (!panelOpen && panelSent) {
            clearPanel();
        }
    }

    private String sig(PhoneCastBar.CastState s) {
        return s.mode + "|" + s.ext + "|" + s.extW + "x" + s.extH + "@" + s.extDpi
                + "|" + s.rot + "|" + s.auto + "|" + s.lock + "|" + s.panel
                + "|" + s.phoneW + "x" + s.phoneH + "@" + s.phoneDpi + "|" + s.phoneOverride
                + "|" + s.physW + "x" + s.physH;
    }

    private Context displayContext(int displayId) {
        Context c = CaptionService.overlayContext(displayId);
        if (c != null) return c;
        try {
            DisplayManager dm = (DisplayManager) service.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(displayId);
            return d == null ? null : service.createDisplayContext(d);
        } catch (Throwable t) {
            return null;
        }
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    private GradientDrawable bg(int color, float radiusDp, int strokeColor, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(Math.max(1, dp(strokeDp)), strokeColor);
        return g;
    }

    private static final class ActionText extends TextView {
        Runnable action;

        ActionText(Context c) {
            super(c);
        }
    }

    /**
     * A chip drawn directly with Canvas/Paint. TextView text drawn into detached software
     * bitmaps came out blank inside the nested measured rows, while title/body TextViews were
     * fine; drawing the pulse here keeps the rendered panel identical to the hit rectangles.
     */
    private final class ChipView extends View {
        String label = "";
        Runnable action;
        boolean selected;

        final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);

        ChipView(Context c) {
            super(c);
            stroke.setStyle(Paint.Style.STROKE);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            text.setTextAlign(Paint.Align.LEFT);
            stylePaint();
        }

        void stylePaint() {
            fill.setColor(selected ? C_ACCENT : C_CHIP);
            stroke.setColor(selected ? 0x55FFFFFF : 0x22FFFFFF);
            stroke.setStrokeWidth(Math.max(1, dp(1)));
            text.setColor(selected ? Color.WHITE : C_TEXT);
            text.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11.5f,
                    getResources().getDisplayMetrics()));
        }

        void setOn(boolean on) {
            if (selected == on) return;
            selected = on;
            stylePaint();
            invalidate();
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int desiredW = (int) Math.ceil(text.measureText(label)) + dp(16);
            Paint.FontMetrics fm = text.getFontMetrics();
            int desiredH = (int) Math.ceil(fm.descent - fm.ascent) + dp(12);
            setMeasuredDimension(resolveSize(desiredW, widthSpec),
                    resolveSize(desiredH, heightSpec));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float r = dp(8);
            RectF box = new RectF(0, 0, w, h);
            canvas.drawRoundRect(box, r, r, fill);
            float inset = stroke.getStrokeWidth() / 2f;
            canvas.drawRoundRect(new RectF(inset, inset, w - inset, h - inset), r, r, stroke);
            Paint.FontMetrics fm = text.getFontMetrics();
            float tw = text.measureText(label);
            float tx = (w - tw) / 2f;
            float ty = h / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(label, tx, ty, text);
        }
    }

    private ChipView chip(String text, Runnable onClick) {
        ChipView t = new ChipView(ctx);
        t.label = text;
        t.action = onClick;
        t.stylePaint();
        return t;
    }

    private void style(ChipView t, boolean on) {
        if (t != null) t.setOn(on);
    }

    private TextView section(String text) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextColor(C_DIM);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        t.setPadding(dp(2), dp(7), dp(2), dp(3));
        return t;
    }

    private TextView note(String text) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextColor(C_FAINT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
        t.setLineSpacing(dp(1), 1.05f);
        t.setPadding(dp(2), dp(4), dp(2), 0);
        return t;
    }

    private LinearLayout hrow() {
        LinearLayout r = new LinearLayout(ctx);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private View glue() {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(4), 1));
        return v;
    }

    private static final class Hit {
        final int l, t, r, b;
        final Runnable action;

        Hit(int l, int t, int r, int b, Runnable action) {
            this.l = l;
            this.t = t;
            this.r = r;
            this.b = b;
            this.action = action;
        }

        boolean has(float x, float y) {
            return x >= l && x < r && y >= t && y < b;
        }
    }

    private Bitmap renderView(View v, int w, int h) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, w, h);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        v.draw(c);
        return bmp;
    }

    private static String encode(Bitmap bmp) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        bmp.recycle();
        return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
    }

    private void sendImage(int slot, int x, int y, int w, int h, String b64) {
        if (!attached) return;
        final int fslot = slot, fx = x, fy = y, fw = w, fh = h;
        final String fb = b64;
        wm.post(() -> wm.mirrorBar(fslot, fx, fy, fw, fh, fb));
    }

    private void clearSlot(int slot) {
        if (!attached) return;
        final int fs = slot;
        wm.post(() -> wm.mirrorBar(fs, 0, 0, 0, 0, "-"));
    }

    // ── tab ─────────────────────────────────────────────────────────────────

    private void renderTab() {
        int w = dp(26), h = dp(88);
        ActionText t = new ActionText(ctx);
        t.setText("▶\n投\n屏");
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, dp(4), 0, dp(4));
        t.setBackground(bg(0xE62F6FED, 11, 0x55FFFFFF, 1));
        t.action = this::togglePanel;
        Bitmap bmp = renderView(t, w, h);
        int x = 0, y = Math.max(0, (uiH - h) / 2);
        tabHit = new Hit(x, y, x + w, y + h, this::togglePanel);
        sendImage(0, x, y, w, h, encode(bmp));
        tabSent = true;
    }

    // ── panel ───────────────────────────────────────────────────────────────

    private LinearLayout buildPanel(int panelWidth) {
        PhoneCastBar.CastState s = state;
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(12), dp(10), dp(12), dp(11));
        root.setBackground(bg(C_PANEL, 13, 0x33FFFFFF, 1));

        LinearLayout header = hrow();
        TextView title = new TextView(ctx);
        title.setText("镜像投屏中心");
        title.setTextColor(C_TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(chip("收起 ▸", this::togglePanel));
        root.addView(header);

        TextView status = new TextView(ctx);
        status.setText("镜像模式 · " + s.extW + "×" + s.extH + " @" + s.extDpi + "dpi · 旋转 "
                + s.rot + "°" + (s.auto == 1 ? " · 跟随重力" : "") + (s.lock == 1 ? " · 锁定" : ""));
        status.setTextColor(C_DIM);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        status.setPadding(dp(2), dp(4), dp(2), dp(5));
        root.addView(status);

        LinearLayout phoneRow = hrow();
        ChipView panelBtn = chip(s.panel == 0 ? "点亮手机面板" : "熄灭手机面板", this::togglePanelPower);
        style(panelBtn, s.panel == 0);
        ChipView modeBtn = chip("切回 TV 桌面", this::switchToTv);
        phoneRow.addView(panelBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        phoneRow.addView(glue());
        phoneRow.addView(modeBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(phoneRow);
        root.addView(note("只熄内置手机面板，外接镜像继续显示。"));

        root.addView(section("外接屏旋转（物理 0° / 90° / 180° / 270°）"));
        LinearLayout rotRow = hrow();
        int[] degs = {0, 90, 180, 270};
        for (int i = 0; i < degs.length; i++) {
            final int deg = degs[i];
            ChipView c = chip(deg + "°", () -> rotate(deg));
            style(c, s.rot == deg);
            rotRow.addView(c, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (i < degs.length - 1) rotRow.addView(glue());
        }
        root.addView(rotRow);
        LinearLayout policy = hrow();
        ChipView autoBtn = chip(s.auto == 1 ? "跟随手机重力：开" : "跟随手机重力：关", this::toggleAuto);
        style(autoBtn, s.auto == 1);
        ChipView lockBtn = chip(s.lock == 1 ? "旋转锁定：开" : "旋转锁定：关", this::toggleLock);
        style(lockBtn, s.lock == 1);
        policy.addView(autoBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        policy.addView(glue());
        policy.addView(lockBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(policy);
        root.addView(note("跟随手机重力按手机竖/横/倒置切换外接屏物理角度；旋转锁定保持当前角度；手动点角度退出自动。"));

        // v20.26: audio output switch
        root.addView(section("声音输出（手机扬声器 / 显示器 / 蓝牙等）"));
        Context audioCtx = service != null ? service : ctx;
        String audioSel = AudioOutputs.selectedId(audioCtx);
        List<AudioOutputs.Out> audioOuts = AudioOutputs.list(audioCtx);
        TextView audioNow = new TextView(ctx);
        audioNow.setText("当前输出：" + AudioOutputs.selectedLabel(audioCtx, audioOuts));
        audioNow.setTextColor(C_DIM);
        audioNow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        audioNow.setPadding(dp(2), dp(2), dp(2), dp(4));
        root.addView(audioNow);
        for (int k = 0; k < audioOuts.size(); k += 3) {
            LinearLayout ar = hrow();
            int end = Math.min(k + 3, audioOuts.size());
            for (int j = k; j < end; j++) {
                final AudioOutputs.Out o = audioOuts.get(j);
                ChipView c = chip(o.label, () -> chooseAudio(o));
                style(c, o.id.equals(audioSel));
                ar.addView(c, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                if (j < end - 1) ar.addView(glue());
            }
            root.addView(ar);
        }
        root.addView(note("蓝牙 / 有线耳机 / USB 音频设备只列出当前已连接项；连接后在系统设置里连接后再打开面板刷新。"));

        root.addView(section("手机画面（分辨率 / DPI 自适应）"));
        TextView adaptState = new TextView(ctx);
        adaptState.setText("手机画面：" + s.phoneW + "×" + s.phoneH + " @" + s.phoneDpi
                + "dpi · " + (s.phoneOverride == 1 ? "已适配（临时）" : "跟随手机"));
        adaptState.setTextColor(C_DIM);
        adaptState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        adaptState.setPadding(dp(2), dp(2), dp(2), dp(4));
        root.addView(adaptState);

        int pw = s.physW > 0 ? s.physW : s.extW;
        int ph = s.physH > 0 ? s.physH : s.extH;
        LinearLayout adaptRow = hrow();
        ChipView follow = chip("跟随手机", this::resetAdapt);
        ChipView land = chip("横屏 " + pw + "×" + ph, () -> adapt(false));
        style(land, s.phoneOverride == 1 && s.phoneW == pw && s.phoneH == ph
                && s.phoneDpi == recommendedDpi(pw, ph));
        ChipView port = chip("竖屏 " + ph + "×" + pw + "+90°", () -> adapt(true));
        style(port, s.phoneOverride == 1 && s.phoneW == ph && s.phoneH == pw
                && s.phoneDpi == recommendedDpi(ph, pw) && s.rot == 90);
        adaptRow.addView(follow);
        adaptRow.addView(glue());
        adaptRow.addView(land);
        adaptRow.addView(glue());
        adaptRow.addView(port);
        root.addView(adaptRow);

        int[][] presets = {{1920, 1080}, {1080, 1920}, {2560, 1440},
                {1440, 2560}, {1280, 720}, {720, 1280}};
        for (int k = 0; k < presets.length; k += 3) {
            LinearLayout row = hrow();
            for (int j = k; j < Math.min(k + 3, presets.length); j++) {
                final int w = presets[j][0], h = presets[j][1];
                ChipView c = chip(w + "×" + h, () -> setPhoneSize(w, h));
                style(c, s.phoneOverride == 1 && s.phoneW == w && s.phoneH == h);
                row.addView(c, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                if (j < Math.min(k + 3, presets.length) - 1) row.addView(glue());
            }
            root.addView(row);
        }

        LinearLayout dpiRow1 = hrow();
        ChipView autoDpi = chip("自动 DPI", this::autoDpi);
        dpiRow1.addView(autoDpi);
        dpiRow1.addView(glue());
        int[] dpis1 = {160, 213, 240};
        for (int d : dpis1) {
            final int dpi = d;
            ChipView c = chip(String.valueOf(dpi), () -> setPhoneDpi(dpi));
            style(c, s.phoneOverride == 1 && s.phoneDpi == dpi);
            dpiRow1.addView(c, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            dpiRow1.addView(glue());
        }
        root.addView(dpiRow1);
        LinearLayout dpiRow2 = hrow();
        int[] dpis2 = {320, 480};
        for (int d : dpis2) {
            final int dpi = d;
            ChipView c = chip(String.valueOf(dpi), () -> setPhoneDpi(dpi));
            style(c, s.phoneOverride == 1 && s.phoneDpi == dpi);
            dpiRow2.addView(c, new LinearLayout.LayoutParams(1,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            if (d != dpis2[dpis2.length - 1]) dpiRow2.addView(glue());
        }
        root.addView(dpiRow2);
        root.addView(note("横屏=手机画面设为面板物理尺寸并旋转0°；竖屏时手机画面设为旋转后尺寸并物理旋转90°（1920×1080显示器→手机1080×1920），竖放满屏；退出镜像/点亮面板自动还原。"));
        return root;
    }

    private int recommendedDpi(int w, int h) {
        if (h <= 0) return 213;
        if (h >= 2000) return 320;
        if (h >= 1200) return 213;
        if (h >= 860) return 240;
        return 213;
    }

    private void renderPanel() {
        if (ctx == null || state == null) return;
        int pw = Math.min(dp(390), Math.max(dp(280), uiW - dp(24)));
        LinearLayout root = buildPanel(pw);
        root.measure(View.MeasureSpec.makeMeasureSpec(pw, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int ph = root.getMeasuredHeight();
        int px = uiW - pw - dp(8);
        int py = dp(28);
        root.layout(0, 0, pw, ph);
        Bitmap bmp = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        root.draw(c);
        panelHits.clear();
        collectHits(root, px, py, panelHits);
        sendImage(1, px, py, pw, ph, encode(bmp));
        panelSent = true;
    }

    private void collectHits(View v, int ox, int oy, List<Hit> out) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        int l = ox + v.getLeft();
        int t = oy + v.getTop();
        Runnable action = null;
        if (v instanceof ChipView) action = ((ChipView) v).action;
        else if (v instanceof ActionText) action = ((ActionText) v).action;
        if (action != null) out.add(new Hit(l, t, l + v.getWidth(), t + v.getHeight(), action));
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectHits(g.getChildAt(i), l, t, out);
            }
        }
    }

    private void clearPanel() {
        if (panelSent) clearSlot(1);
        panelSent = false;
        panelHits.clear();
    }

    private void clearAll() {
        clearPanel();
        if (tabSent && attached) {
            wm.post(() -> wm.mirrorBar(2, 0, 0, 0, 0, "-"));
        }
        tabSent = false;
        tabHit = null;
        activeHit = null;
        lastSig = "";
        ctx = null;
        density = 1f;
        ext = -1;
        panelOpen = false;
    }

    // ── touch routing (from MirrorTouchView) ────────────────────────────────

    private boolean touch(int action, float x, float y) {
        if (action == MotionEvent.ACTION_DOWN) {
            activeHit = null;
            if (panelOpen) {
                for (Hit h : panelHits) {
                    if (h.has(x, y)) {
                        activeHit = h;
                        return true;
                    }
                }
            }
            if (tabHit != null && tabHit.has(x, y)) {
                activeHit = tabHit;
                return true;
            }
            return false;
        }
        if (action == MotionEvent.ACTION_MOVE) return activeHit != null;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            Hit h = activeHit;
            activeHit = null;
            if (h != null && action == MotionEvent.ACTION_UP && h.has(x, y)) h.action.run();
            return h != null;
        }
        return false;
    }

    private void togglePanel() {
        panelOpen = !panelOpen;
        if (panelOpen) renderPanel();
        else clearPanel();
        if (state != null) lastSig = sig(state);
    }

    // ── actions ─────────────────────────────────────────────────────────────

    private void toast(String text) {
        try {
            if (ctx != null) Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private void refreshSoon(long ms) {
        main.postDelayed(() -> {
            if (attached && !polling) poll();
        }, ms);
    }

    private void togglePanelPower() {
        PhoneCastBar.CastState s = state;
        if (s == null) return;
        final boolean off = s.panel != 0;
        toast(off ? "手机面板已熄灭（外接镜像继续）" : "手机面板已点亮");
        wm.post(() -> wm.screen(!off));
        refreshSoon(450);
        refreshSoon(1000);
    }

    private void switchToTv() {
        toast("正在切换到 TV 桌面…");
        wm.post(() -> wm.castMode("tv"));
        refreshSoon(600);
        refreshSoon(1300);
    }

    private void rotate(int deg) {
        toast("外接屏旋转 " + deg + "°");
        wm.post(() -> wm.tvRot(deg));
        refreshSoon(350);
        refreshSoon(900);
    }

    private void toggleAuto() {
        PhoneCastBar.CastState s = state;
        if (s == null) return;
        final boolean on = s.auto == 0;
        toast(on ? "跟随手机重力：开" : "跟随手机重力：关");
        wm.post(() -> wm.rotAuto(on));
        refreshSoon(400);
        refreshSoon(1000);
    }

    private void toggleLock() {
        PhoneCastBar.CastState s = state;
        if (s == null) return;
        final boolean on = s.lock == 0;
        toast(on ? "旋转锁定：开" : "旋转锁定：关");
        wm.post(() -> wm.rotLock(on));
        refreshSoon(400);
    }

    private void resetAdapt() {
        toast("手机画面恢复跟随手机");
        wm.post(() -> wm.phoneReset());
        refreshSoon(800);
        refreshSoon(1600);
    }

    private void setPhoneSize(int w, int h) {
        int dpi = recommendedDpi(w, h);
        toast("手机画面 " + w + "×" + h + " @" + dpi + "dpi");
        wm.post(() -> {
            wm.phoneSize(w, h);
            wm.phoneDpi(dpi);
        });
        refreshSoon(900);
        refreshSoon(1800);
    }

    private void setPhoneDpi(int dpi) {
        toast("手机画面 DPI → " + dpi);
        wm.post(() -> wm.phoneDpi(dpi));
        refreshSoon(600);
    }

    private void autoDpi() {
        PhoneCastBar.CastState s = state;
        if (s == null || s.phoneW <= 0 || s.phoneH <= 0) return;
        setPhoneDpi(recommendedDpi(s.phoneW, s.phoneH));
    }

    // v20.26: external mirror panel audio output switch
    private void chooseAudio(AudioOutputs.Out o) {
        if (o == null || service == null) return;
        AudioOutputs.remember(service, o);
        toast("声音输出 → " + o.label);
        wm.post(() -> {
            boolean ok = AudioOutputs.apply(wm, o);
            main.post(() -> {
                if (!ok) toast("声音输出切换失败（wmd 未响应）");
                if (attached && panelOpen) renderPanel();
            });
        });
    }

    private void adapt(boolean portrait) {
        PhoneCastBar.CastState s = state;
        if (s == null) return;
        int pw = s.physW > 0 ? s.physW : s.extW;
        int ph = s.physH > 0 ? s.physH : s.extH;
        final int w = portrait ? ph : pw;
        final int h = portrait ? pw : ph;
        final int dpi = recommendedDpi(w, h);
        final int rot = portrait ? 90 : 0;
        toast("镜像适配 " + w + "×" + h + " @" + dpi + "dpi · 外接屏 " + rot + "°");
        wm.post(() -> {
            wm.phoneSize(w, h);
            wm.phoneDpi(dpi);
            wm.tvRot(rot);
        });
        refreshSoon(1000);
        refreshSoon(1900);
    }
}
