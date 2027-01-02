package com.ccrstech.openandroiddex.launcher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * v20.27: the phone-side home of OpenAndroidDeX — what the app icon enters now, and what
 * the notification-shade OAD tile opens.
 *
 * <p>Previously the phone app icon either opened a desktop shell on the phone or, when a
 * desktop was already running on the external screen, answered with a toast and vanished.
 * Neither reads like a normal app. This activity is the missing front door: it shows the
 * live OAD state (external display connected or not, TV/mirror mode, desktop/投屏条 alive,
 * guard on/off) and puts the cast-bar menu one tap away, with the guard switch, desktop
 * relaunch and a local "open desktop on the phone" fallback for when no monitor is attached.
 */
public class OadPhoneActivity extends Activity {
    private static final int BG = 0xFF0B1017;
    private static final int CARD = 0xFF151E29;
    private static final int TEXT = 0xFFF2F5FA;
    private static final int DIM = 0xFFAAB4C3;
    private static final int FAINT = 0xFF7C8798;
    private static final int ACCENT = 0xFF2F6FED;
    private static final int FIELD = 0xFF243041;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WmClient wm;
    private TextView statusView;
    private TextView guardState;
    private TextView guardBtn;
    private TextView extBtn;
    private PhoneCastBar.CastState cast;
    private boolean querying;

    private final Runnable refreshTick = new Runnable() {
        @Override
        public void run() {
            refresh();
            main.postDelayed(this, 2500L);
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(DexLocale.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // v20.27: a QS tile / app icon click from the launcher process can land on the
        // display of the process's top activity — the external desktop (14), not the phone.
        // Move the entry to the phone display explicitly (the phone app home belongs there).
        int here = getWindowManager().getDefaultDisplay().getDisplayId();
        if (here != android.view.Display.DEFAULT_DISPLAY) {
            DexLog.step("guard", "OadPhoneActivity opened on display " + here
                    + " — relocating to phone display 0");
            try {
                android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
                opts.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
                startActivity(new Intent(this, OadPhoneActivity.class)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                                        | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                        opts.toBundle());
            } catch (Throwable t) {
                DexLog.warn("guard", "cannot relocate OadPhoneActivity to display 0", t);
            }
            finish();
            return;
        }
        buildUi();
        if (wm == null) wm = new WmClient();
    }

    @Override
    protected void onResume() {
        super.onResume();
        PhoneCastBar.setEntryForeground(true);
        main.removeCallbacks(refreshTick);
        main.post(refreshTick);
        applyGuardUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
        PhoneCastBar.setEntryForeground(false);
        main.removeCallbacks(refreshTick);
    }

    @Override
    protected void onDestroy() {
        main.removeCallbacks(refreshTick);
        if (wm != null) {
            wm.shutdown();
            wm = null;
        }
        super.onDestroy();
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics()));
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v,
                getResources().getDisplayMetrics());
    }

    private GradientDrawable fill(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private TextView action(String text, int bg, int fg, Runnable onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(fg);
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15));
        b.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(14), dp(13), dp(14), dp(13));
        b.setBackground(fill(bg, 13));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(26), dp(20), dp(24));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("OpenAndroidDeX");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(24));
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        root.addView(title);
        TextView sub = new TextView(this);
        sub.setText("OAD 手机控制中心");
        sub.setTextColor(FAINT);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        sub.setPadding(0, dp(2), 0, dp(16));
        root.addView(sub);

        // live state card
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(fill(CARD, 16));
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        TextView cardHead = new TextView(this);
        cardHead.setText("当前状态");
        cardHead.setTextColor(FAINT);
        cardHead.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        card.addView(cardHead);
        statusView = new TextView(this);
        statusView.setText("正在读取 OAD 状态…");
        statusView.setTextColor(TEXT);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        statusView.setLineSpacing(dp(3), 1f);
        statusView.setPadding(0, dp(8), 0, 0);
        card.addView(statusView);
        root.addView(card, lpMatch(dp(14)));

        // primary: cast-bar menu
        root.addView(action("打开投屏中心（投屏条菜单）", ACCENT, 0xFFFFFFFF, () -> {
            if (!PhoneCastBar.showPanelFromEntry()) {
                Toast.makeText(this, "OAD 投屏条未就绪：请确认守护已开启或稍候重试",
                        Toast.LENGTH_SHORT).show();
            }
        }), lpMatch(dp(12)));

        // guard card
        LinearLayout guardCard = new LinearLayout(this);
        guardCard.setOrientation(LinearLayout.VERTICAL);
        guardCard.setBackground(fill(CARD, 16));
        guardCard.setPadding(dp(16), dp(14), dp(16), dp(14));
        LinearLayout guardRow = new LinearLayout(this);
        guardRow.setOrientation(LinearLayout.HORIZONTAL);
        guardRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView guardLabel = new TextView(this);
        guardLabel.setText("守护 OAD 进程");
        guardLabel.setTextColor(TEXT);
        guardLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15));
        guardRow.addView(guardLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        guardState = new TextView(this);
        guardState.setTextColor(DIM);
        guardState.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12));
        guardState.setPadding(0, 0, dp(10), 0);
        guardRow.addView(guardState);
        guardBtn = action("开启", FIELD, TEXT, this::toggleGuard);
        guardRow.addView(guardBtn, new LinearLayout.LayoutParams(dp(84),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        guardCard.addView(guardRow);
        TextView guardNote = new TextView(this);
        guardNote.setText("开启后前台保活投屏条与桌面，失联自动拉起；关机/强杀后由 Magisk 守护兜底恢复。");
        guardNote.setTextColor(FAINT);
        guardNote.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        guardNote.setLineSpacing(dp(2), 1f);
        guardNote.setPadding(0, dp(8), 0, 0);
        guardCard.addView(guardNote);
        root.addView(guardCard, lpMatch(dp(12)));

        // desktop actions
        extBtn = action("重新拉起 / 检查 OAD 桌面", FIELD, TEXT, this::ensureDesktop);
        root.addView(extBtn, lpMatch(dp(10)));
        root.addView(action("切到外接桌面（键鼠焦点）", FIELD, TEXT, this::focusExternal),
                lpMatch(dp(8)));
        root.addView(action("在手机屏幕打开 OAD 桌面（无外接屏时）", FIELD, DIM, () -> {
            try {
                startActivity(new Intent(this, LauncherActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Throwable t) {
                Toast.makeText(this, "无法打开桌面：" + t, Toast.LENGTH_SHORT).show();
            }
        }), lpMatch(dp(8)));

        TextView foot = new TextView(this);
        foot.setText("提示：外接屏上的 OAD 投屏中心面板、任务栏 投屏 入口与这里控制的是同一套设置。");
        foot.setTextColor(FAINT);
        foot.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        foot.setPadding(dp(2), dp(16), dp(2), 0);
        root.addView(foot);

        setContentView(scroll);
    }

    private LinearLayout.LayoutParams lpMatch(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMargin;
        return lp;
    }

    private void applyGuardUi() {
        boolean on = OadGuard.isEnabled(this);
        guardState.setText(on ? "已开启" : "已关闭");
        guardState.setTextColor(on ? 0xFF22C55E : FAINT);
        guardBtn.setText(on ? "关闭" : "开启");
        guardBtn.setBackground(fill(on ? FIELD : ACCENT, 13));
        guardBtn.setTextColor(on ? TEXT : 0xFFFFFFFF);
    }

    private void toggleGuard() {
        boolean next = !OadGuard.isEnabled(this);
        OadGuard.setEnabled(this, next);
        applyGuardUi();
        Toast.makeText(this, next ? "OAD 守护已开启" : "OAD 守护已关闭", Toast.LENGTH_SHORT).show();
    }

    private void refresh() {
        if (querying) return;
        if (wm == null) wm = new WmClient();
        final WmClient client = wm;
        querying = true;
        client.post(() -> {
            final String st = client.castState();
            final boolean bar = PhoneCastBar.isRunning();
            final int desk = CaptionService.desktopDisplay();
            final PhoneCastBar.CastState parsed = PhoneCastBar.CastState.parse(st);
            runOnUiThread(() -> {
                querying = false;
                cast = parsed;
                applyCastUi(parsed, bar, desk);
            });
        });
    }

    private void applyCastUi(PhoneCastBar.CastState s, boolean bar, int desktop) {
        if (statusView == null) return;
        StringBuilder b = new StringBuilder();
        if (s == null) {
            b.append("wmd 未响应：无法读取 OAD 状态\n");
        } else {
            boolean ext = s.ext > 0;
            b.append(ext ? "外接显示器：已连接 (display " + s.ext + " · " + s.physW + "×" + s.physH + ")\n"
                    : "外接显示器：未连接\n");
            if (ext) {
                b.append("投屏模式：").append("mirror".equals(s.mode) ? "镜像模式" : "TV 桌面模式")
                        .append(" · ").append(s.extW).append("×").append(s.extH)
                        .append(" @").append(s.extDpi).append("dpi")
                        .append(s.rot != 0 ? " · 旋转 " + s.rot + "°" : "").append('\n');
                b.append("桌面任务：").append(desktop > 0 ? "运行中 (display " + desktop + ")" : "未检测到")
                        .append(bar ? " · 手机投屏条在线" : " · 手机投屏条未就绪").append('\n');
                b.append("手机面板：").append(s.panel == 0 ? "已熄灭（仅外接）" : "点亮")
                        .append(" · 当前前台：").append(s.extPkg.isEmpty() ? "桌面" : s.extPkg);
            } else {
                b.append("手机投屏条：").append(bar ? "在线" : "未就绪").append('\n');
                b.append("未检测到 HDMI / 外接屏。连接后点“重新拉起 / 检查 OAD 桌面”。");
            }
        }
        statusView.setText(b.toString());
        if (extBtn != null) extBtn.setEnabled(true);
    }

    private void ensureDesktop() {
        if (wm == null) wm = new WmClient();
        final WmClient client = wm;
        Toast.makeText(this, "正在检查 / 拉起 OAD 桌面…", Toast.LENGTH_SHORT).show();
        client.post(() -> {
            final String r = client.oadEnsure();
            runOnUiThread(() -> {
                if (r != null) {
                    Toast.makeText(this, "OAD 桌面已就绪（外接屏）", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "未检测到已就绪的外接屏，或 wmd 未响应",
                            Toast.LENGTH_SHORT).show();
                }
                refresh();
            });
        });
    }

    private void focusExternal() {
        final int ext = cast != null ? cast.ext : -1;
        if (ext <= 0) {
            Toast.makeText(this, "没有连接外接显示器", Toast.LENGTH_SHORT).show();
            return;
        }
        if (wm == null) wm = new WmClient();
        final WmClient client = wm;
        client.post(() -> {
            final boolean ok = client.focusAny(ext);
            runOnUiThread(() -> Toast.makeText(this,
                    ok ? "键鼠焦点已切到外接桌面" : "切换失败：wmd 未响应",
                    Toast.LENGTH_SHORT).show());
        });
    }
}
