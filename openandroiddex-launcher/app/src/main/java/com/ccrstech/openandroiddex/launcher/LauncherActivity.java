package com.ccrstech.openandroiddex.launcher;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.PixelFormat;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.location.LocationManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.Editable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.RelativeSizeSpan;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Desktop shell for the Open Android DeX virtual display: an icon grid
 * ({@link DesktopGrid}), an app launcher surface and a taskbar.
 *
 * It wears one of two shells, chosen in Settings and read from
 * {@link DexPrefs#KEY_SHELL}:
 *
 * - DeX (the default). Nav cluster (back · home · open apps) on the left, apps
 *   toggle + OPEN apps in the center, clock/date with a calendar popup on the
 *   right; the apps button opens a full-surface drawer.
 * - Windows 11. Back alone on the left (Android needs a Back key and Windows
 *   has nowhere to put one), a centred Start · Search · Task view · Desktop
 *   cluster with the open apps beside it, the same tray on the right; Start
 *   opens a floating Start menu — pinned tiles, Recommended, an account strip
 *   and a power button — instead of a drawer.
 *
 * The two share everything below the layout: the same app list, the same
 * open-apps strip, the same tray flyouts, the same drag onto the desktop grid.
 * What differs is where the controls sit and, through {@link DexTheme}, what
 * they are painted in — so a shell is a switch here rather than a second
 * launcher to keep in step.
 *
 * The open-apps row mirrors what is actually running on this display — the PC
 * side broadcasts the task list (ACTION_RUNNING) on every poll, and
 * launches/closes done from here update the row optimistically so there is no
 * visible lag.
 *
 * Holding an icon in the drawer (or in the Start menu) closes it and hands the
 * gesture to the drag layer, which drops the app onto the desktop grid — see
 * startDesktopDrag.
 */
public class LauncherActivity extends Activity implements WidgetLaunch.Desktop {

    static final String PREFS = "openandroiddex";
    /** Package-visible: the factory-reset flow clears it by name. */
    static final String KEY_RECENTS = "recents";
    private static final int MAX_RECENTS = 10;
    /**
     * Taskbar height. NOT a preference: the PC side computes the bounds a
     * maximized window gets as "the display minus 52dp" (scrcpy.rs,
     * taskbar_px), so a taskbar of any other height would leave maximized
     * windows either overlapping the bar or short of it.
     */
    static final int TASKBAR_DP = 52;

    /**
     * Height of the phone dock — the bar's replacement on the phone's own
     * screen ({@link #onPhone}). Taller than the taskbar because nothing on
     * the other side of the glass is aiming a pointer at it: these are finger
     * targets, and 56dp is the platform's own floor for one.
     *
     * Free to differ from {@link #TASKBAR_DP}: the 52 there is a contract with
     * the PC, which sizes maximized windows against it, and there is no PC on
     * this display.
     */
    static final int DOCK_DP = 56;

    /**
     * How long the PC may go quiet before the phone stops assuming one is
     * there. Generous against the heartbeat it is measured on: that is every
     * fiftieth poll of a loop that ticks between 50 and 300ms, so ~15s at its
     * slowest, and being wrong here costs an exit that closes only the phone's
     * window.
     */
    static final long PC_SILENCE_MS = 30_000L;

    /**
     * Below this display width the shell lays its chrome out compactly — see
     * {@link #compact()}. 600dp is the platform's own handset/tablet line, and
     * it is also where the taskbar's three clusters stop fitting side by side.
     */
    static final int COMPACT_WIDTH_DP = 600;

    /**
     * v20.20: the desktop taskbar needs its own tight mode. At 480dpi a 2160px TV is only
     * 720dp wide — above COMPACT_WIDTH_DP, so the shell itself stays in its normal look, yet
     * far too narrow for the taskbar's three absolute clusters (left nav + centred apps +
     * right tray) in a FrameLayout: the tray painted straight over the centred app strip.
     * Below this width the taskbar alone switches to its elastic row layout with tight
     * cluster sizes (see {@link #barCompact}); the centred DeX-style bar returns on wider
     * displays. 900dp covers 480dpi (720dp) and 400dpi (864dp) while leaving 213/240dpi TVs
     * (1500-1600dp) untouched.
     */
    static final int TASKBAR_TIGHT_DP = 900;

    static final class AppEntry {
        final CharSequence label;
        final Drawable icon;
        final ComponentName component;
        /**
         * A Linux app, opened as a window of its own on this desktop
         * (LinuxWindows) rather than as an activity; null for an Android app.
         * Its component is {@link #LINUX_PKG}/its .desktop id, which keeps it
         * in recents and on the desktop grid like any other.
         */
        final LinuxApps.App linux;

        AppEntry(CharSequence label, Drawable icon, ComponentName component) {
            this(label, icon, component, null);
        }

        AppEntry(CharSequence label, Drawable icon, ComponentName component, LinuxApps.App linux) {
            this.label = label;
            this.icon = icon;
            this.component = component;
            this.linux = linux;
        }
    }

    /** The package a Linux app's entry carries: no Android package is called that. */
    static final String LINUX_PKG = "linux";

    /** PC-side enforcer pushes the display's open apps via this broadcast. */
    public static final String ACTION_RUNNING = "com.ccrstech.openandroiddex.launcher.RUNNING";

    /** CaptionService pushes the set of minimised (open but hidden) packages. */
    public static final String ACTION_MINIMISED =
            "com.ccrstech.openandroiddex.launcher.MINIMISED";

    /** Ask CaptionService to un-minimise a package. */
    public static final String ACTION_RESTORE =
            "com.ccrstech.openandroiddex.launcher.RESTORE";

    /** Ask CaptionService to hide every window, or bring them all back. */
    public static final String ACTION_SHOW_DESKTOP =
            "com.ccrstech.openandroiddex.launcher.SHOW_DESKTOP";
    /** Which way ACTION_SHOW_DESKTOP goes: the toggle, or the app drawer's two halves (CaptionService). */
    public static final String EXTRA_DESKTOP_WAY = "way";
    public static final int DESKTOP_TOGGLE = 0;
    public static final int DESKTOP_CLEAR_FOR_DRAWER = 1;
    public static final int DESKTOP_BACK_FROM_DRAWER = 2;

    /**
     * A touchpad gesture the PC recognised, as {@code --es action <what>}.
     *
     * Only the actions that need shell UI arrive this way. Window moves and
     * raises go straight from the PC to the window daemon, which is an order
     * of magnitude quicker and needs nothing from this process.
     */
    public static final String ACTION_GESTURE =
            "com.ccrstech.openandroiddex.launcher.GESTURE";

    /**
     * The desktop's Default density moved, as {@code --ei base_dpi <dpi>}:
     * the PC window went to a screen of another scale. Sent just before the
     * density that goes with it (scrcpy.rs, watch_window_scale).
     */
    public static final String ACTION_DEFAULT_DENSITY =
            "com.ccrstech.openandroiddex.launcher.DEFAULT_DENSITY";

    /**
     * "Your caption's ✕ was pressed" — sent to one of OUR OWN windows instead
     * of closing its task, so the window can put a question in front of the
     * close. Only the Linux window wants one: closing it ends a container the
     * user may have work inside, and a task removal gives the activity no
     * chance to ask. Extra: "activity".
     */
    public static final String ACTION_CLOSE_WINDOW =
            "com.ccrstech.openandroiddex.launcher.CLOSE_WINDOW";

    /**
     * A file dragged from the PC onto the desktop window. The drop is taken by
     * scrcpy over there — its window is this desktop — so the PC is the only
     * side that knows a transfer is happening, and it narrates it here. See
     * {@link TransferHud} and transfer.rs.
     */
    public static final String ACTION_TRANSFER =
            "com.ccrstech.openandroiddex.launcher.TRANSFER";

    /**
     * The computer's file service is up: which OS it is ({@code os}), and the
     * credential the File transfer window presents when it connects
     * ({@code token}).
     *
     * <p>Sent with {@code -p}, unlike RUNNING and TRANSFER, because it carries
     * a secret: those two are deliberately unaddressed so any receiver of ours
     * can hear them, and a token on an unaddressed broadcast is a token every
     * app on the phone is handed. See {@link HostLink}, which is where it
     * lands, and files.rs on the PC side, which mints it.
     *
     * <p>The port is NOT sent. It is a compile-time constant on both sides, so
     * a forged beacon can waste a connection attempt but cannot redirect one.
     */
    public static final String ACTION_FILES =
            "com.ccrstech.openandroiddex.launcher.FILES";

    /**
     * The live desktop, so {@link WidgetDetourActivity} can tell whether there
     * is still a flow to report to — a detour restored after the process died
     * has none, and takes its whole task down instead. Weak: recreate() leaves
     * the old instance behind for a moment, and a static strong reference to
     * an Activity holds its entire view tree.
     */
    private static WeakReference<LauncherActivity> live;
    /** Z50U: package waiting for the desktop activity to finish starting. */
    private static String queuedCastPkg;
    /** v20.12: its cast mode: window | max | full. */
    private static String queuedCastMode;

    static boolean hasLiveDesktop() {
        return liveDesktop() != null;
    }

    /** Z50U: phone-side "cast this app to TV" entry (CaptionService / overlay menu). */
    static void castAppFromPhone(String pkg) {
        castAppFromPhone(pkg, "max");
    }

    /** v20.12: cast the phone foreground app to the TV display as a window, maximised or fullscreen. */
    static void castAppFromPhone(String pkg, String mode) {
        if (pkg == null || pkg.isEmpty()) return;
        final String m = (mode == null || mode.isEmpty()) ? "max" : mode;
        LauncherActivity d = liveDesktop();
        if (d == null) {
            queuedCastPkg = pkg;
            queuedCastMode = m;
            return;
        }
        d.runOnUiThread(() -> d.openCastApp(pkg, m));
    }

    private static LauncherActivity liveDesktop() {
        LauncherActivity a = live == null ? null : live.get();
        return a != null && !a.isDestroyed() && !a.isFinishing() ? a : null;
    }

    /**
     * The live desktop, for {@link LinuxWindows}: the window a Linux app's
     * task is started from, on this display, with this display's shape.
     */
    static LauncherActivity desktopShell() {
        return liveDesktop();
    }

    /**
     * A bind/configure detour finished. The widget id is the whole staleness
     * test: the detour names the widget it was opened for even when the system
     * hands back a data-less RESULT_CANCELED, which is the one case the old
     * in-task onActivityResult could not attribute and needed a counter for.
     */
    static void onDetourResult(int widgetId, boolean ok) {
        LauncherActivity desktop = liveDesktop();
        if (desktop == null) return;    // releaseOrphanedAdd frees the id instead
        if (widgetId != desktop.pendingWidgetId) {
            // a superseded flow reporting in: abandonPendingWidget has already
            // released its id, but never delete one that made it onto the
            // desktop — the same forgiveness releaseOrphanedAdd applies to an
            // id that outlived its marker
            if (widgetId >= 0 && !desktop.isRecordedWidget(widgetId)) {
                try {
                    desktop.widgetHost.deleteAppWidgetId(widgetId);
                } catch (Exception ignored) {
                }
            }
            return;
        }
        if (ok) desktop.placePendingWidget();
        else desktop.abandonPendingWidget();
    }

    private final List<AppEntry> allApps = new ArrayList<>();
    private final List<AppEntry> shownApps = new ArrayList<>();
    /** Launch history (persisted) — feeds the Recents popup. */
    private final LinkedHashSet<String> recents = new LinkedHashSet<>();
    /** Packages currently open on this display — feeds the taskbar row. */
    private final LinkedHashSet<String> runningPkgs = new LinkedHashSet<>();
    /** Packages whose fresh desktop launch is waiting for wmd's FORCESTOP to finish. */
    private final LinkedHashSet<String> launchingPkgs = new LinkedHashSet<>();
    private BaseAdapter adapter;
    private TextView clockView;
    private TextView dateView;
    private LinearLayout openAppsRow;
    private EditText searchField;
    /** Drawer window root: the panel plus the drag layer painted over it. */
    private DrawerRoot drawer;
    /** The drawer's visible chrome — hidden for the duration of a drag. */
    private LinearLayout drawerPanel;
    /** The full app list, shared by the DeX drawer and the Start menu's "All apps". */
    private GridView appGrid;
    private DragLayer dragLayer;

    // ── Windows 11 Start menu (null under the DeX shell) ──
    /** Holds the pinned/recommended page and the app list, one visible at a time. */
    private FrameLayout startContent;
    private ScrollView startPinnedScroll;
    private LinearLayout startPinnedGrid;
    private LinearLayout startRecommended;
    private TextView startHeader;
    private TextView startAllAppsButton;
    /**
     * The menu is showing its app list rather than its pinned tiles.
     *
     * Reset by {@link #hideDrawer}, so Start always opens on Pinned the way
     * Windows does — a menu that reopens two pages deep is a menu people stop
     * trusting to be where they left it.
     */
    private boolean startAllApps;
    private boolean drawerShown = false;
    /** The drawer opened inside the desktop put the windows away (showDrawer); hideDrawer brings them back. */
    private boolean drawerClearedDesktop;
    /** When this desktop last started anything — an app, a window of ours. */
    private long lastLaunchUptime;
    /** true while the drawer is attached as its own always-on-top window. */
    private boolean drawerOverlay = false;
    private FrameLayout rootFrame;
    /** Desktop icon grid — the drop target for drags out of the drawer. */
    private DesktopGrid desktopGrid;
    /** Desktop corner title; shifted below the taskbar when it docks at the top. */
    private TextView deskTitleView;
    /** App being dragged out of the drawer; non-null only during that drag. */
    private AppEntry dragApp;
    /** Cell the drag is currently over, or null when it is off the grid. */
    private int[] dragCell;
    private final Rect dragCellRect = new Rect();
    /** Latest pointer position seen by the drawer window, in screen pixels. */
    private float drawerRawX, drawerRawY;
    private View taskbarView;
    /** Desktop taskbar edge (DexPrefs.EDGE_*); the phone dock always stays at the bottom. */
    private int taskbarEdge = DexPrefs.EDGE_BOTTOM;
    /** v20.20: taskbar drawer tucked away (left edge › handle is wmd's overlay). */
    private boolean taskbarCollapsed;
    /** v20.20: play the drawer slide-in when the taskbar is rebuilt expanded. */
    private boolean animateTaskbarIn;
    /** True while the desktop taskbar is a side rail (left/right). */
    private boolean taskbarVertical;
    /** Taskbar drag-to-dock gesture state (raw screen coordinates). */
    private float tbDragDownX, tbDragDownY;
    private boolean tbDragMoved;
    private boolean tbScrollCanScroll;
    private boolean taskbarOverlay = false;
    /** What added the taskbar's window, and so what moves and removes it. */
    private WindowManager taskbarWm;
    /** The caption service whose accessibility overlay the taskbar is, or null. */
    private CaptionService taskbarService;
    /** The phone dock's Mouse button, so it can show the touchpad's state. */
    private TextView padButton;
    /** The phone's touchpad and pointer; null until asked for. See {@link DexPointer}. */
    /** How long a click may wait on the daemon before it is called a failure. */
    /** The geometry of the most recent shapeForDesktop, for the launch path that loses it. */
    private Rect lastShapedBounds;

    private static final long DAEMON_LAUNCH_TIMEOUT_MS = 2500L;

    private DexPointer pointer;
    /** Back/Home/Close over the apps, on phones that get no titlebars. Null above API 34. */
    private PopupWindow padPopup;
    private PopupWindow homePopup;
    private PopupWindow recentsPopup;
    private PopupWindow calendarPopup;
    private PopupWindow batteryPopup;
    private PopupWindow qsPopup;
    private PopupWindow notifPopup;
    private PopupWindow exitPopup;
    private PopupWindow widgetPicker;
    private PopupWindow mediaPopup;
    /** Z50U: tray sound flyout — output switch + volume sliders. */
    private PopupWindow audioPopup;
    /** v20.27: Douyin-style upright volume HUD shown at the screen edge while sliding. */
    private PopupWindow volumeHudPopup;
    private VolumeHudView volumeHudView;
    private int volumeHudStream = AudioManager.STREAM_MUSIC;
    private VolumeSliderView volumeHudPeer;
    private long volumeHudTouchedAt;
    private final Runnable volumeHudHide = () -> {
        if (volumeHudPopup != null && volumeHudPopup.isShowing()
                && SystemClock.uptimeMillis() - volumeHudTouchedAt >= 1400L) {
            hideVolumeHud();
        }
    };
    /** v20.27: 网络连接 flyout (Wi-Fi scan/connect through wmd's root wifi backend). */
    private PopupWindow networkPopup;
    private LinearLayout netPanel;
    private TextView netStatusView;
    private TextView netWifiToggle;
    private TextView netPwdTitle;
    private LinearLayout netListView;
    private boolean netWifiOn;
    private LinearLayout netPwdBox;
    private EditText netPassEdit;
    private String netPwdSsid = "";
    private String netPwdSec = "wpa2";
    private int netRefreshSeq;
    private boolean netBusy;
    /** v20.27: taskbar layout flyout (yes this comment sits beside the network fields). */
    private PopupWindow layoutPopup;
    /** v20.27: packages with running tasks / processes on the phone display (taskbar icons). */
    private final LinkedHashSet<String> phonePkgs = new LinkedHashSet<>();
    /** Subset of phonePkgs that actually holds a task on display 0 (not just a live process). */
    private final LinkedHashSet<String> phoneTaskPkgs = new LinkedHashSet<>();
    /**
     * v20.28: taskbar icons temporarily hidden from the long-press menu ("临时隐藏").
     * Memory only; a package drops out of the set as soon as it is closed & reopened (or the
     * desktop restarts), so the icon returns on the next run — always-on background apps
     * can be decluttered without closing them.
     */
    private final LinkedHashSet<String> tempHiddenPkgs = new LinkedHashSet<>();
    private final Runnable phoneAppPoll = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed() || onPhone()) return;
            if (qsWm == null) qsWm = new WmClient();
            final WmClient client = qsWm;
            final int disp = displayId();
            final String imePkg = defaultImePkg();
            client.post(() -> {
                final List<WmClient.Task> extTasks = client.list(disp);
                final List<WmClient.PhoneApp> apps = client.phoneApps();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    // Keep the external running set converged even if CaptionService's first
                    // ACTION_RUNNING broadcast raced the activity's receiver registration.
                    if (extTasks != null) {
                        LinkedHashSet<String> nextRun = new LinkedHashSet<>();
                        for (WmClient.Task t : extTasks) {
                            if (!t.visible) continue;
                            String p = t.pkg == null ? "" : t.pkg;
                            if (p.isEmpty() || "?".equals(p)) continue;
                            if (p.equals(getPackageName())) continue;
                            nextRun.add(p);
                        }
                        nextRun.addAll(minimisedPkgs);
                        if (!nextRun.equals(runningPkgs)) {
                            runningPkgs.clear();
                            runningPkgs.addAll(nextRun);
                            refreshOpenApps();
                        }
                    }                    if (apps == null) return;
                    LinkedHashSet<String> next = new LinkedHashSet<>();
                    LinkedHashSet<String> nextTasks = new LinkedHashSet<>();
                    for (WmClient.PhoneApp a : apps) {
                        if (a.pkg == null || a.pkg.isEmpty()) continue;
                        if (a.pkg.equals(imePkg)) continue;
                        if (isSystemApp(a.pkg)) continue;
                        if (findByPackage(a.pkg) == null) continue;
                        next.add(a.pkg);
                        if (a.taskId > 0) nextTasks.add(a.pkg);
                    }
                    if (!next.equals(phonePkgs) || !nextTasks.equals(phoneTaskPkgs)) {
                        phonePkgs.clear();
                        phonePkgs.addAll(next);
                        phoneTaskPkgs.clear();
                        phoneTaskPkgs.addAll(nextTasks);
                        refreshOpenApps();
                    }
                    // v20.28: a temporarily hidden taskbar icon returns once its app closes
                    // (no longer in running or phone sets), so "hidden once" is never sticky.
                    if (!tempHiddenPkgs.isEmpty()) {
                        boolean changed = false;
                        java.util.Iterator<String> it = tempHiddenPkgs.iterator();
                        while (it.hasNext()) {
                            String p = it.next();
                            if (!runningPkgs.contains(p) && !phonePkgs.contains(p)) {
                                it.remove();
                                changed = true;
                            }
                        }
                        if (changed) refreshOpenApps();
                    }
                });
            });
            handler.postDelayed(this, 3000L);
        }
    };

    /** v20.27: the active IME package is never shown as a phone-side background app. */
    private String defaultImePkg() {
        try {
            String ime = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
            if (ime != null) {
                int slash = ime.indexOf('/');
                if (slash > 0) return ime.substring(0, slash);
            }
        } catch (Throwable ignored) {
        }
        return "";
    }
    /** v20.20: desktop 投屏中心 flyout — same cast/display controls as the phone cast bar. */
    private PopupWindow castCenterPopup;
    private PhoneCastBar.CastState ccState;
    private TextView[] ccRotChips = new TextView[4];
    private TextView ccStatus, ccModeTv, ccModeMirror, ccFitBtn, ccResBtn, ccDpiBtn;
    private TextView ccTouchAssist;
    private TextView ccMirrorWin;
    private TextView ccBurnShade, ccPanelBtn, ccAutoBtn, ccFocusPhone, ccFocusExt;
    private TextView ccPhoneLabel, ccExtLabel, ccCastBtn;
    private TextView ccAudioNow;
    private final java.util.List<TextView> ccAudioChips = new java.util.ArrayList<>();
    private final java.util.List<AudioOutputs.Out> ccAudioList = new java.util.ArrayList<>();
    private LinearLayout ccResDrop, ccDpiDrop, ccCastModeRow;
    private boolean ccShadeOn;
    /** Z50U v20: overlay desktop backdrop + stack preservation for taskbar flyouts/drawer. */
    private WmClient overlayWm;
    private TaskbarInputClient taskbarInput;
    private boolean overlayBackdropActive;
    private Drawable overlaySavedBg;
    private Drawable overlaySavedWindowBg;
    private boolean drawerPending;
    private boolean overlayLaunchPending;
    private Runnable overlayExitRunnable;
    private long shieldDownTime;
    private int shieldButtons;
    private boolean shieldTouchActive;
    private boolean shieldContextClick;
    /** Z50U: taskbar right-click menu opened over an app window (shield path):
     *  show it as TaskbarMenuActivity above the app instead of a PopupMenu that
     *  would be clipped by the freeform window covering the desktop. */
    private boolean taskbarMenuAsWindow;
    /** Z50U: package that the phone asked to cast to the TV desktop. */
    private String pendingCastPkg;

    // ── desktop widgets (AppWidgetHost) ──
    private DexWidgetHost widgetHost;
    private AppWidgetManager widgetManager;
    /**
     * The widget mid-add. Adding detours through up to two system activities
     * (bind confirmation, the provider's configure screen), both of them run
     * by {@link WidgetDetourActivity} in a task of its own; this is what
     * detourReceiver picks the flow back up with — or releases, so a cancelled
     * add never leaks an allocated id.
     */
    private int pendingWidgetId = -1;
    private AppWidgetProviderInfo pendingWidgetInfo;
    private int pendingWidgetCol, pendingWidgetRow;
    /**
     * The pending id, mirrored to prefs for the whole detour. The in-memory
     * fields die with the process — and the process DOES die mid-detour: the
     * session-end force-stop, LMK (stateNotNeeded, nothing is saved), or
     * recreate() on a language change. An id that was already allocated (and
     * possibly bound) server-side would then have no record anywhere and leak
     * forever; onCreate reconciles this key instead (see releaseOrphanedAdd).
     */
    private static final String KEY_PENDING_WIDGET = "widget_pending_id";
    /** Tray battery pill ("⚡ 87%") — refreshed by batteryReceiver. */
    private TextView batteryPill;
    /** Tray fullscreen toggle — glyph mirrors the PC window's state. */
    private TextView fsButton;
    private boolean pcFullscreen = false;
    /** Latest ACTION_BATTERY_CHANGED sticky intent — feeds pill + flyout. */
    private Intent lastBattery;
    private boolean torchOn = false;
    private CameraManager.TorchCallback torchCallback;
    /** Tray "Phone screen" tile — lit while the phone's own panel is lit. */
    private boolean phoneScreenOn = true;
    /** Lazy: the one tray tile whose work is a daemon call rather than a shell command. */
    private WmClient qsWm;

    // ── notifications ──
    /** The flyout and the call banner both live in here — see {@link NotificationPanel}. */
    private NotificationPanel notifications;
    /** Tray bell, and the count drawn over it. Null while the tray is being rebuilt. */
    private View bellButton;
    private TextView bellBadge;

    /**
     * The desktop's ear on the phone's notifications.
     *
     * Registering REPLACES nothing — the registry is a set — so this is paired
     * with an explicit clear in onDestroy. Without that pair a density-driven
     * relaunch of the desktop leaves a listener pointing at a dead activity
     * behind on every pass, exactly as {@link OwnWindows} warns.
     */
    private final DexNotifications.Listener notificationListener =
            new DexNotifications.Listener() {
                @Override
                public void onNotificationsChanged() {
                    // Off the binder thread and onto ours: this touches the
                    // tray badge, and on a busy phone it arrives several times
                    // a second.
                    handler.post(() -> {
                        updateBellBadge();
                        // A flyout standing open while notifications arrive
                        // behind it goes stale, and its rows would fire actions
                        // for entries that have since been replaced. Rebuilding
                        // in place is not worth it for a surface that is open
                        // for seconds — but leaving it wrong is not an option
                        // either, so it is rebuilt from the same code that
                        // opened it.
                        if (notifPopup != null && notifPopup.isShowing()) {
                            dismissPopups();
                            toggleNotificationsPopup();
                        }
                    });
                }

                @Override
                public void onHeadsUp(DexNotifications.Item item) {
                    handler.post(() -> {
                        if (!DexNotifications.enabled(LauncherActivity.this)) return;
                        notificationPanel().showHeadsUp(item);
                    });
                }

                @Override
                public void onIncomingCall(DexNotifications.Item call) {
                    handler.post(() -> {
                        if (!DexNotifications.enabled(LauncherActivity.this)) return;
                        notificationPanel().showCall(call);
                    });
                }

                @Override
                public void onCallEnded(String key) {
                    handler.post(() -> {
                        if (notifications != null) notifications.hideCall(key);
                    });
                }
            };
    private final Handler handler = new Handler(Looper.getMainLooper());
    private int cascade = 0;
    /** Last broadcast seq applied — the PC fires broadcasts without waiting,
     *  so they can arrive out of order. */
    private int lastSeq = -1;
    /**
     * uptime of the last word from the PC, or 0 if it has never spoken.
     *
     * The running-apps broadcast doubles as the PC's heartbeat: it is re-sent
     * every fiftieth poll even when nothing has changed, so silence here means
     * silence on the whole channel. Only {@link #pcAlive} reads it.
     */
    private long pcSeenAt;

    private final BroadcastReceiver runningReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            pcSeenAt = SystemClock.uptimeMillis();
            // The first word from a computer is what says the phone's screen is free to
            // be its touchpad. A field compare on every later beat.
            maybeOfferTouchpad();
            int seq = intent.getIntExtra("seq", -1);
            if (seq >= 0) {
                // drop stale in-flight broadcasts; a much smaller seq means
                // the PC side restarted — accept and resync from those
                if (lastSeq >= 0 && seq < lastSeq && lastSeq - seq < 100) return;
                lastSeq = seq;
            }
            // authoritative PC-window fullscreen state rides along
            if (intent.hasExtra("fs")) {
                setPcFullscreen(intent.getBooleanExtra("fs", pcFullscreen));
            }
            // …and so does whether that computer has a touchpad we can read.
            // Stored rather than acted on: the only consumer is the Settings
            // window, which may not be open, and which cannot ask the PC
            // anything itself — the request queue only runs the other way.
            if (intent.hasExtra("tp")) {
                DexPrefs.put(LauncherActivity.this, DexPrefs.KEY_HOST_TOUCHPAD,
                        intent.getBooleanExtra("tp", false));
            }
            String csv = intent.getStringExtra("pkgs");
            LinkedHashSet<String> next = new LinkedHashSet<>();
            if (csv != null) {
                for (String p : csv.split(",")) {
                    if (!p.trim().isEmpty()) next.add(p.trim());
                }
            }
            // Minimised apps are still open. The PC builds this list from visibility, and
            // a minimised window is not visible, so it would otherwise vanish from the
            // taskbar the moment it is minimised — indistinguishable from being closed.
            next.addAll(minimisedPkgs);
            // keep icon order stable: surviving entries keep their slot,
            // newly opened apps append on the right
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            for (String p : runningPkgs) {
                if (next.contains(p)) merged.add(p);
            }
            merged.addAll(next);
            if (!merged.equals(runningPkgs)) {
                runningPkgs.clear();
                runningPkgs.addAll(merged);
                refreshOpenApps();
            }
        }
    };

    /**
     * The Default density the desktop app moved the display to. Kept, and
     * nothing else: the density that goes with it is the PC's to apply, and
     * comes next. Exported, because the sender is the PC's `adb shell` — but
     * unlike the receivers around it, only to a sender holding
     * WRITE_SECURE_SETTINGS, which that shell has and no ordinary app can: a
     * Default kept here is applied by the next re-creation of the desktop.
     */
    private final BroadcastReceiver defaultDensityReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            int base = intent.getIntExtra("base_dpi", -1);
            // the PC's own bounds on a Default (scrcpy.rs)
            if (base < 80 || base > 960) return;
            rememberBaseDpi(intent);
            // A re-creation (a language picked, a reset) reads the Default
            // from the intent this desktop was started with, which still has
            // the old one.
            Intent start = getIntent();
            if (start != null) start.putExtra("base_dpi", base);
        }
    };

    /**
     * A three-finger gesture on the computer's touchpad.
     *
     * Exported, like the running-apps and file-transfer receivers above and for
     * the same reason: the sender is `adb shell am broadcast` from the PC,
     * which is a different uid. Nothing here does more than a taskbar button
     * already does unprompted, which is the bar these receivers are held to.
     */
    private final BroadcastReceiver gestureReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String action = intent.getStringExtra("action");
            if (action == null) return;
            switch (action) {
                case "openapps":
                    toggleRecentsPopup();
                    break;
                case "drawer":
                    toggleDrawer();
                    break;
                // The wire value predates the notification centre and still
                // means quick settings — renaming it would silently retarget
                // every gesture already configured. The centre has a slot of
                // its own below.
                case "notifications":
                    toggleQuickSettingsPopup();
                    break;
                case "notifcentre":
                    toggleNotificationsPopup();
                    break;
                case "showdesktop":
                    // Owned by CaptionService: it holds the live window list
                    // and the record of what has already been hidden, and the
                    // toggle needs both. v20.23: if the accessibility service is not
                    // bound (killed by a recents clear), raising the desktop directly
                    // still performs the gesture instead of silently doing nothing.
                    if (!CaptionService.showDesktopFromGesture()) {
                        if (!onPhone()) goHome();
                    }
                    break;
                case "home":
                    // The phone touchpad's ○ (and a gesture of its set to
                    // Home): the taskbar's own, not a key — see Touchpad#act.
                    // Not this launcher as the phone's own home, which hears
                    // the same broadcast: raised there, it would be what the
                    // pad's watch takes as the phone in use, and close it.
                    if (!onPhone()) goHome();
                    break;
                // The desktop window's own ◁ and ▢ on the computer (deskbar.rs): the
                // taskbar's buttons, from up there, for when an app covers the taskbar.
                case "back":
                    if (!onPhone()) taskbarBack();
                    break;
                case "recents":
                    if (!onPhone()) recentApps();
                    break;
                case "close":
                    // Not a gesture: the computer's "Close the front app", when
                    // the window in front is one of ours.
                    closeOwnWindow(intent.getIntExtra("task", -1),
                            intent.getStringExtra("activity"));
                    break;
                default:
                    break;
            }
        }
    };

    /**
     * Close one of our windows as its caption's ✕ would: asked first where
     * closing ends something running, else its task removed. The computer sends
     * these here rather than removing the task itself because only this side
     * knows which of our windows have to be asked — and below Android 14 there
     * is no caption to press, which leaves this as the computer's way to close
     * one. The desktop itself is never closed.
     */
    private void closeOwnWindow(int taskId, String activity) {
        if (taskId < 0 || activity == null || activity.equals(LauncherActivity.class.getName())) {
            return;
        }
        if (OwnWindows.askToClose(this, taskId, activity)) return;
        final int display = displayId();
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            if (display >= 0) client.unstrip(display, taskId);
            client.close(taskId);
        });
    }

    /** Our own windows opened or closed — rebuild their taskbar tiles. */
    private final OwnWindows.Listener ownWindowsListener = this::refreshOpenApps;
    /** Linux apps' windows come and go, and change their titles and icons. */
    private final LinuxWindows.Listener linuxWindowsListener = this::refreshOpenApps;

    /** Packages CaptionService has minimised — open, but deliberately not visible. */
    private final LinkedHashSet<String> minimisedPkgs = new LinkedHashSet<>();
    /**
     * The per-window view of the same set: top activity class names. The
     * package set cannot tell our own two windows (Settings, Linux) apart, and
     * a tile that restores the WRONG own-package window instead of opening its
     * own is the result — so own-package tiles route on this one.
     */
    private final LinkedHashSet<String> minimisedActivities = new LinkedHashSet<>();

    private final BroadcastReceiver minimisedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String csv = intent.getStringExtra("pkgs");
            LinkedHashSet<String> next = new LinkedHashSet<>();
            if (csv != null) {
                for (String p : csv.split(",")) {
                    if (!p.trim().isEmpty()) next.add(p.trim());
                }
            }
            LinkedHashSet<String> nextActs = new LinkedHashSet<>();
            String activitiesCsv = intent.getStringExtra("activities");
            if (activitiesCsv != null) {
                for (String a : activitiesCsv.split(",")) {
                    if (!a.trim().isEmpty()) nextActs.add(a.trim());
                }
            }
            // Two of our OWN windows share one package, so the package set can
            // stay identical while the set of minimised windows changes — react
            // to the activity set too, or the taskbar misses a minimised
            // Settings/Linux swap.
            if (next.equals(minimisedPkgs) && nextActs.equals(minimisedActivities)) return;
            minimisedActivities.clear();
            minimisedActivities.addAll(nextActs);
            minimisedPkgs.clear();
            minimisedPkgs.addAll(next);
            // Show a newly minimised app straight away rather than waiting for the PC's
            // next running-broadcast. A restored one is NOT dropped here — it is running
            // and visible, so the next running-broadcast carries it on its own merit.
            runningPkgs.addAll(minimisedPkgs);
            refreshOpenApps();
        }
    };

    /** Drop progress + the confirmation that follows it. Built on first use. */
    private TransferHud transferHud;

    /** The screenshot flash and the preview it leaves behind. Built on first use. */
    private ShotHud shotHud;

    /**
     * The PC's file-service beacon. Nothing is rebuilt when it lands: the File
     * transfer tile is gated on {@link #onPhone()}, which is true from the
     * first frame and never depends on a broadcast arriving. A beacon that
     * never comes therefore shows up where it can be acted on — as
     * "the computer is not answering" INSIDE the window — instead of as a tile
     * that silently fails to appear.
     */
    private final BroadcastReceiver filesReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            HostLink.seen(intent.getStringExtra("os"), intent.getStringExtra("token"));
        }
    };

    private final BroadcastReceiver transferReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (isFinishing()) return;
            if (transferHud == null) transferHud = new TransferHud(LauncherActivity.this);
            transferHud.onBroadcast(intent);
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            lastBattery = intent;
            updateBatteryPill();
        }
    };

    private final Runnable clockTick = new Runnable() {
        @Override
        public void run() {
            updateClock();
            handler.postDelayed(this, 30_000);
        }
    };

    /** Shared by the tray gauge and the Task Manager — see {@link SysStats}. */
    SysStats sysStats;
    private TextView[] perfLabels;
    private ProgressBar[] perfBars;
    private View perfGaugeView;
    /** The gauge's FPS column, shown only while the desktop is being streamed. */
    private View perfFpsColumn;
    /** What a full FPS bar is: the phone panel's top rate, which the desktop is paced by. */
    private int perfFpsTop = 60;

    /**
     * Driven from onStart/onStop, not onResume/onPause like the clock: a
     * freeform window on the desktop pauses this activity while the taskbar
     * overlay stays on screen, and a performance gauge that stops moving the
     * moment you open an app is worse than none.
     */
    private final Runnable perfTick = new Runnable() {
        @Override
        public void run() {
            updatePerfGauge();
            // wmd can be restarted independently (watchdog, adb, boot order). Re-push the
            // saved dock edge while the external desktop is alive so a fresh daemon does
            // not rewind a top/left/right taskbar to its built-in bottom default.
            if (!onPhone()) applyCaptionBarPref();
            handler.postDelayed(this, 2_000);
        }
    };

    /**
     * Density the current view tree was built for. All sizing (dp/sp) is
     * computed from this instead of Resources: a `wm density` change is
     * delivered to Resources only while the activity is foreground —
     * behind a focused app window (exactly where the Settings window puts
     * us) that delivery is deferred indefinitely, and views built from
     * Resources would come out at the old scale.
     */
    private int uiDensity = 160;

    /** Display width in px the view tree was built for — see refreshDisplayMetrics. */
    private int uiWidthPx;

    /**
     * Display the view tree — and the taskbar's overlay window with it — was
     * built on. See refreshDisplayMetrics.
     */
    private int uiDisplayId = Display.INVALID_DISPLAY;

    /** True when that width is too narrow for the full desktop chrome. */
    private boolean compact;
    /** v20.20: taskbar-only tight mode (compact || desktop width < TASKBAR_TIGHT_DP). */
    private boolean barCompact;

    /** Palette + surface geometry for this build of the view tree. */
    private DexTheme theme;

    /**
     * A setting moved in the Settings window. Everything the desktop draws
     * comes out of {@link DexTheme}/{@link DexPrefs}, so the honest response
     * to most of them is to build the shell again — it costs a few
     * milliseconds and cannot leave a stale colour behind.
     */
    private final BroadcastReceiver settingsReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            String key = intent.getStringExtra(DexPrefs.EXTRA_KEY);
            // the display listener owns the density, whichever key moved it
            if (DexPrefs.KEY_SIZE_INDEX.equals(key) || DexPrefs.KEY_SIZE_FACTOR.equals(key)
                    || DexPrefs.KEY_BASE_DPI.equals(key)) return;
            // Not a shell setting — nothing here is drawn from it — but the desktop is
            // what puts the touchpad's notification up, so it is what takes it down.
            if (DexPrefs.KEY_PAD_NOTICE.equals(key)) {
                maybeOfferTouchpad();
                return;
            }
            if (!DexPrefs.affectsShell(key)) return;        // a desktop-app setting
            if (DexPrefs.KEY_LANGUAGE.equals(key) || "*".equals(key)) {
                // Resources were resolved against the old locale in
                // attachBaseContext; only a restart re-resolves them.
                recreate();
                return;
            }
            // The call banner and the pop-up cards are overlay WINDOWS, so a
            // shell rebuild leaves them standing — in the old theme's colours,
            // and in the case of a switch just turned off, with nothing left
            // that would ever take them down. Both are transient by nature, so
            // dropping them is the whole fix: the next notification builds new
            // ones against the new palette.
            if (notifications != null) notifications.detach();
            rebuildShell();
        }
    };

    private final android.hardware.display.DisplayManager.DisplayListener displayListener =
            new android.hardware.display.DisplayManager.DisplayListener() {
                @Override public void onDisplayAdded(int displayId) {}
                /**
                 * The display the shell was built for, gone while the shell is on
                 * another: the taskbar went with it (see refreshDisplayMetrics). On
                 * the desktop's own display this is just the session ending, and
                 * refreshDisplayMetrics finds nothing moved.
                 */
                @Override
                public void onDisplayRemoved(int displayId) {
                    if (displayId == uiDisplayId) maybeRebuildForDisplay();
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (getDisplay() != null && displayId == getDisplay().getDisplayId()) {
                        maybeRebuildForDisplay();
                        // TV resolution / mirror fit change the panel size under a
                        // desktop task that was laid out for the old size — the
                        // DisplayListener fires without a task bounds update, so
                        // ask the daemon for the panel's full bounds again.
                        ensureMyOsDesktopBounds("display");
                        // A desktop that follows its window changes size and, on a
                        // screen of another scale, density: Linux's windows follow.
                        LinuxWindows.get(LauncherActivity.this).desktopChanged();
                    }
                }
            };

    /** The desktop carries its own language — see {@link DexLocale}. */
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(DexLocale.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        refreshDisplayMetrics();
        Z50UCompat.prepareStandalone(this);
        // v20: the external desktop can become translucent while a tray flyout or the
        // drawer floats over the freeform apps; keep a translucent surface for its life.
        if (!onPhone()) {
            try { getWindow().setFormat(PixelFormat.TRANSLUCENT); } catch (Throwable ignored) {}
        }
        // First line the PC sees from us: which display we actually landed on
        // (it asked for one specific id), at what scale, and which of the two
        // chrome layouts that width bought.
        DexLog.step("launcher", "onCreate on display " + getDisplay().getDisplayId()
                + " at " + uiDensity + "dpi, " + displayWidthDp() + "dp wide"
                + (compact ? " — compact chrome" : ""));
        theme = DexTheme.of(this);
        loadRecents();
        rememberBaseDpi(getIntent());
        reapplyDensity();
        reapplyPerfMode();
        reapplyPointerSpeed();
        // before buildUi — the desktop grid rebuilds its widget views from
        // these on every reload()
        widgetManager = AppWidgetManager.getInstance(this);
        widgetHost = new DexWidgetHost(this);
        // Before any createView — that call copies the host's handler onto the
        // view and applies the provider's first RemoteViews in one go, so this
        // is the last moment a widget's own clicks can be claimed.
        WidgetLaunch.install(widgetHost, this);
        try {
            // for the activity's whole life, not onStart..onStop: the desktop
            // spends most of a session STOPPED behind maximized app windows,
            // and it is exactly then that its widgets stay visible beside them
            widgetHost.startListening();
        } catch (Exception e) {
            DexLog.warn("widgets", "startListening failed — widgets will not update", e);
        }
        live = new WeakReference<>(this);
        // A recreate() (language change) leaves the previous instance's detour
        // task standing, and releaseOrphanedAdd is about to free the id that
        // dialog is bound to. Close it first, so the release is honest. The
        // forget covers the other direction: an entry from a life that ended
        // without an onDestroy can name a task id nothing will ever retire.
        WidgetDetourActivity.dismiss();
        WidgetDetourActivity.forgetTasks();
        releaseOrphanedAdd();
        buildUi();
        setupTaskbar();
        taskbarInput = new TaskbarInputClient(handler, this::onShieldEvent);
        taskbarInput.start();
        // After the dock, which is what its button reports into.
        restorePad();
        // Posted, and late: this is a flyout anchored to the dock, and onCreate
        // is the one moment the dock may still be an in-activity bar waiting on
        // the overlay app-op (see scheduleOverlayUpgrade).
        handler.postDelayed(this::maybeOfferHome, 1500);
        loadApps();
        if (queuedCastPkg != null) {
            final String pkg = queuedCastPkg;
            final String qm = queuedCastMode == null ? "max" : queuedCastMode;
            queuedCastPkg = null;
            queuedCastMode = null;
            handler.post(() -> openCastApp(pkg, qm));
        }
        IntentFilter filter = new IntentFilter(ACTION_RUNNING);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(runningReceiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(runningReceiver, filter);
        }
        // Our own windows report themselves directly — no broadcast, they are
        // in this very process. Registering REPLACES any earlier listener, so a
        // density-driven relaunch of the desktop cannot leave a dead one behind.
        OwnWindows.setListener(ownWindowsListener);
        LinuxWindows.get(this).addListener(linuxWindowsListener);
        // Same again for the notification listener: it is a service in this
        // very process, so it reports directly rather than over a broadcast.
        // Registered whether or not the grant is in place — the service binds
        // whenever the user (or the PC's deploy) turns access on, which can
        // happen mid-session, and this is what picks it up without a relaunch.
        DexNotifications.setListener(notificationListener);
        // Same process, so not exported.
        IntentFilter minimisedFilter = new IntentFilter(ACTION_MINIMISED);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(minimisedReceiver, minimisedFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(minimisedReceiver, minimisedFilter);
        }
        IntentFilter settingsFilter = new IntentFilter(DexPrefs.ACTION_CHANGED);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(settingsReceiver, settingsFilter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(settingsReceiver, settingsFilter);
        }
        IntentFilter gestureFilter = new IntentFilter(ACTION_GESTURE);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(gestureReceiver, gestureFilter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(gestureReceiver, gestureFilter);
        }
        // From the PC (adb), like the running-apps broadcast: exported.
        IntentFilter transferFilter = new IntentFilter(ACTION_TRANSFER);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(transferReceiver, transferFilter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(transferReceiver, transferFilter);
        }
        // Also from the PC (adb), so exported for the same reason.
        IntentFilter filesFilter = new IntentFilter(ACTION_FILES);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(filesReceiver, filesFilter, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(filesReceiver, filesFilter);
        }
        // And again, from the shell alone (see the receiver).
        IntentFilter defaultDensityFilter = new IntentFilter(ACTION_DEFAULT_DENSITY);
        String shellOnly = android.Manifest.permission.WRITE_SECURE_SETTINGS;
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(defaultDensityReceiver, defaultDensityFilter, shellOnly, null,
                    Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(defaultDensityReceiver, defaultDensityFilter, shellOnly, null);
        }
        // sticky: returns the latest battery snapshot immediately
        lastBattery = registerReceiver(batteryReceiver,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        updateBatteryPill();
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            torchCallback = new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    torchOn = enabled;
                }
            };
            cm.registerTorchCallback(torchCallback, handler);
        } catch (Exception ignored) {
        }
        // Fires on every display config change regardless of lifecycle
        // state — the reliable signal that `wm density` landed.
        android.hardware.display.DisplayManager dm =
                (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
        dm.registerDisplayListener(displayListener, handler);
        DexLog.step("launcher", "desktop ready — " + allApps.size() + " apps, taskbar "
                + taskbarWhere());
        maybeOfferTouchpad();
    }


    /**
     * Every activity this desktop starts passes through here, and the display may
     * refuse it.
     *
     * On a display that cannot be TRUSTED — every Android below 11, and any later one
     * whose manufacturer withholds it — ActivityTaskManager refuses a start that names
     * a display when the caller is an ordinary app uid, and says so in the log as
     * "Permission Denial: … with launchDisplayId=N". Nothing about the ActivityOptions
     * can satisfy it. Only a system-level caller may put an activity on such a display,
     * and the daemon at uid 2000 is one.
     *
     * OVERRIDDEN here rather than repaired at each call site because there are ten of
     * them — every installed app, and every one of our own screens: Task Manager,
     * Settings, Linux, Docker, the web viewer — and the eleventh would otherwise be
     * written without the fallback and fail only on the phones nobody tests on.
     *
     * A failure the daemon cannot undo is rethrown untouched, so each caller still
     * shows the message it was going to show.
     */
    @Override
    public void startActivity(Intent intent, Bundle options) {
        lastLaunchUptime = SystemClock.uptimeMillis();
        try {
            super.startActivity(intent, options);
            return;
        } catch (SecurityException e) {
            if (!refusedByDisplay(e)) throw e;
            // THE DAEMON FIRST, because it is the only one of the two ways below that
            // keeps the window where the launcher put it. It starts the activity ON
            // this display, so the bounds and the freeform mode in the options are
            // still the ones that apply.
            if (launchViaDaemon(intent)) {
                DexLog.step("launch", intent.getComponent() + " — opened by the daemon");
                // …which is not the same as "opened HERE". `am start --display` is a
                // request, not a guarantee: an app whose task already exists elsewhere
                // is brought to the front where it already was, and one that answers
                // with a trampoline (Chrome's first-run screen) lands wherever that
                // activity's task belongs. Both end up on the phone. The reclaim is
                // what makes the display stick, and it is a no-op when the window is
                // already in the right place.
                reclaimOntoDesktop(intent);
                return;
            }
            // AND ONLY THEN without naming the display, which is all that is left for
            // our own screens: they are not exported, and an activity that is not
            // exported may be started by its own app and by nobody else, uid 2000
            // included ("not exported from uid 10225").
            //
            // This way costs something, which is why it is second. Unnamed, the
            // platform may put the activity on the DEFAULT display instead of ours,
            // and it arrives without the geometry the click chose — so it is followed
            // by a reclaim, and the bounds are re-applied from the ones the caller
            // last asked for.
            try {
                super.startActivity(intent, withoutLaunchDisplay(options));
                DexLog.step("launch", intent.getComponent()
                        + " — this display refuses a named launch, opened without one");
                reclaimOntoDesktop(intent);
                return;
            } catch (SecurityException ignored) {
                // Nothing left to try; the caller's own message is the honest answer.
            }
            throw e;
        }
    }

    /**
     * Ask the daemon to move a just-started activity onto the desktop.
     *
     * Fire and forget, off the main thread: the daemon waits for the task to appear and
     * the answer changes nothing here — if it never turns up, the window is on the phone
     * and saying so in a toast would be noise about something the user can see.
     */
    private void reclaimOntoDesktop(Intent intent) {
        final ComponentName component = intent.getComponent();
        final int display = displayId();
        if (component == null || display < 0) return;
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            int moved = client.reclaim(display, component.flattenToShortString());
            DexLog.step("launch", component.flattenToShortString()
                    + (moved > 0 ? " — pulled onto the desktop (task " + moved + ")"
                    : moved == 0 ? " — nothing to pull back"
                    : " — the window daemon did not answer"));
        });
    }

    /**
     * The same options minus the display id, which is the only part being refused.
     *
     * Rebuilt rather than edited: setLaunchDisplayId(-1) does not mean "unset" to the
     * framework, it means display -1, and the launch would then have nowhere to go.
     */
    private Bundle withoutLaunchDisplay(Bundle options) {
        // The bounds come from the last shapeForDesktop rather than from this bundle,
        // because ActivityOptions.fromBundle is hidden and there is no other way to
        // read them back. Every caller shapes its options immediately before starting,
        // on this one thread, so "the last ones asked for" and "this call's" are the
        // same thing — and without them the window opens wherever the platform feels
        // like putting it, which is what a person reports as apps appearing in the
        // corner of the screen.
        return shapeForDesktop(ActivityOptions.makeBasic(), lastShapedBounds, -1).toBundle();
    }

    /** The one refusal the daemon can undo: this display will not take our launches. */
    private static boolean refusedByDisplay(SecurityException e) {
        return String.valueOf(e.getMessage()).contains("launchDisplayId");
    }

    /**
     * Hand the start to the daemon and wait for its answer.
     *
     * Blocking on purpose: the caller has to know whether to report a failure, and this
     * is a tap someone is already waiting on. The socket may not be touched from the
     * main thread, so the round trip happens on a thread of its own — with a bound on
     * it, because a daemon that has gone away must turn a click into a message rather
     * than into a frozen desktop.
     *
     * An intent with no component cannot be handed over: `am` needs a name, and an
     * implicit intent has none. Those keep the platform's answer.
     */
    private boolean launchViaDaemon(Intent intent) {
        final ComponentName component = intent.getComponent();
        final int display = displayId();
        if (component == null || display < 0) return false;
        final boolean[] done = {false};
        Thread worker = new Thread(() -> {
            WmClient client = new WmClient();
            try {
                done[0] = client.launch(display, component.flattenToShortString());
            } finally {
                client.shutdown();
            }
        }, "wmd-launch");
        worker.start();
        try {
            worker.join(DAEMON_LAUNCH_TIMEOUT_MS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return done[0];
    }
    private boolean castTouchActive;

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (PhoneCastBar.mirrorActive && isExternalDisplayForCast()) {
            int action = ev.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    int buttons = ev.getButtonState();
                    if ((buttons & MotionEvent.BUTTON_SECONDARY) != 0) {
                        mirrorKeyTap(KeyEvent.KEYCODE_BACK);
                        return true;
                    }
                    if ((buttons & MotionEvent.BUTTON_TERTIARY) != 0) {
                        mirrorKeyTap(KeyEvent.KEYCODE_HOME);
                        return true;
                    }
                    castTouchActive = true;
                    mirrorTouchForward(1, ev.getX(), ev.getY());
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    if (castTouchActive) mirrorTouchForward(1, ev.getX(), ev.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (castTouchActive) {
                        castTouchActive = false;
                        mirrorTouchForward(0, ev.getX(), ev.getY());
                    }
                    return true;
                default:
                    return true;
            }
        }
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (PhoneCastBar.mirrorActive && isExternalDisplayForCast()) {
            int action = event.getAction();
            if (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP) {
                final boolean down = action == KeyEvent.ACTION_DOWN;
                final int code = event.getKeyCode();
                final int meta = event.getMetaState();
                if (qsWm == null) qsWm = new WmClient();
                final WmClient client = qsWm;
                client.post(() -> client.mirrorKey(down, code, meta));
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean isExternalDisplayForCast() {
        Display d = getDisplay();
        return d != null && d.getDisplayId() != Display.DEFAULT_DISPLAY;
    }

    private void mirrorTouchForward(int want, float x, float y) {
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        final int px = Math.round(x);
        final int py = Math.round(y);
        final int w = want;
        client.post(() -> client.mirrorTouch(w, px, py));
    }

    private void mirrorKeyTap(int code) {
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            client.mirrorKey(true, code, 0);
            client.mirrorKey(false, code, 0);
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // Drops the sampler's view references. The gauge lives in the
        // activity's own view tree now, so it goes with the window either way.
        detachPerfGauge();
        if (taskbarInput != null) {
            taskbarInput.stop();
            taskbarInput = null;
        }
        if (overlayWm != null) {
            overlayWm.shutdown();
            overlayWm = null;
        }
        if (qsWm != null) qsWm.shutdown();
        try {
            if (widgetHost != null) widgetHost.stopListening();
        } catch (Exception ignored) {
        }
        try {
            android.hardware.display.DisplayManager dm =
                    (android.hardware.display.DisplayManager) getSystemService(DISPLAY_SERVICE);
            dm.unregisterDisplayListener(displayListener);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(runningReceiver);
        } catch (Exception ignored) {
        }
        OwnWindows.clearListener(ownWindowsListener);
        LinuxWindows.get(this).removeListener(linuxWindowsListener);
        DexNotifications.clearListener(notificationListener);
        // The call banner is an overlay window, so — like the taskbar and the
        // transfer card — it outlives this activity unless it is taken down
        // here. A banner left standing over a dead desktop cannot be dismissed
        // by anything.
        if (notifications != null) notifications.detach();
        try {
            unregisterReceiver(minimisedReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(settingsReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(gestureReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(transferReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(filesReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(defaultDensityReceiver);
        } catch (Exception ignored) {
        }
        try {
            unregisterReceiver(batteryReceiver);
        } catch (Exception ignored) {
        }
        if (transferHud != null) transferHud.detach();
        if (shotHud != null) shotHud.detach();
        if (live != null && live.get() == this) live = null;
        // never end a session — or a recreate — with a detour task standing
        // on the display, waiting for a desktop that is going away
        WidgetDetourActivity.dismiss();
        try {
            if (torchCallback != null) {
                ((CameraManager) getSystemService(CAMERA_SERVICE))
                        .unregisterTorchCallback(torchCallback);
            }
        } catch (Exception ignored) {
        }
        dismissPopups();
        hideDrawer();
        // The pad and the pointer are overlay WINDOWS: nothing takes them down
        // with the activity, and a leaked one is a cursor floating over the
        // phone's own home screen with no way left to dismiss it.
        if (pointer != null) pointer.detach();
        // The phone's screen as this desktop's touchpad goes with the desktop: its
        // notification, and the pad itself if it is up. Not for a recreate, which is
        // the same desktop a moment later (a language change). Decided by what this
        // desktop offered rather than by onPhone(): a pulled cable has already taken
        // the display, and a desktop with no display reads as the phone's.
        if (touchpadOffered && !isChangingConfigurations()) {
            TouchpadNotice.hide(this);
            Touchpad.closeAll();
        }
        if (taskbarOverlay) detachTaskbar();
    }

    @Override
    protected void onStart() {
        super.onStart();
        handler.post(perfTick);
        handler.removeCallbacks(phoneAppPoll);
        handler.postDelayed(phoneAppPoll, 1200L);
        OadGuard.resumeIfEnabled(this);
        TouchAssist.syncToWmd(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        handler.removeCallbacks(perfTick);
        handler.removeCallbacks(phoneAppPoll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(clockTick);
        // Back in front, possibly on a display other than the one the shell was
        // built for — a move nothing else announced (see refreshDisplayMetrics).
        maybeRebuildForDisplay();
        // MyOS's desktop mode shrinks the desktop's own task to a phone-sized
        // freeform column when the first app window opens over it (438..843 x 720
        // for a 1280x720 display on NX712J). Put it back whenever the desktop
        // returns to the front; without this, Home leaves a narrow desktop column.
        ensureMyOsDesktopBounds("resume");
        Z50UCompat.hideFreeformCaption(this);
        applyCaptionBarPref();
    }

    /** v9/v10: push the user's caption/title-bar height and taskbar edge to wmd. */
    private void applyCaptionBarPref() {
        final int dp = DexPrefs.captionBarDp(this);
        final boolean external = !onPhone();
        // v20.24: while collapsed, still tell wmd where the hidden taskbar is docked so
        // its reveal handle sits at that corner/edge (bottom/top -> left corner).
        final String edgeName = DexPrefs.taskbarEdgeName(DexPrefs.taskbarEdge(this));
        final String edge = external
                ? (DexPrefs.taskbarCollapsed(this) ? "none " + edgeName : edgeName) : null;
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        final boolean bottom = DexPrefs.captionBarBottom(this);
        client.post(() -> {
            client.captionBar(dp);
            // Only the external desktop owns the dock edge and bar position. The phone
            // activity runs at boot too and must not overwrite the saved desktop state.
            if (edge != null) {
                client.captionBottom(bottom);
                client.taskbarDock(edge);
            }
        });
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // A translucent SettingsActivity can leave this activity RESUMED (so
        // onResume does not run when Home brings it forward again); the focus
        // change is what actually tells us the desktop is in front once more.
        if (hasFocus) ensureMyOsDesktopBounds("focus");
    }

    /**
     * Z50U/MyOS only: keep the desktop task at the display's full bounds.
     *
     * MyOS 13's freeform desktop arranges the previous freeform task into a
     * standard portrait window when the first real window opens, and the task
     * stays that size after the app closes or Home is pressed. The window daemon
     * can set the task bounds directly (BOUNDS); ask it only when our task no
     * longer matches the panel's real size. On every other device this is a no-op.
     */
    private void ensureMyOsDesktopBounds(String why) {
        if (isFinishing() || isDestroyed()) return;
        Display display = getWindowManager().getDefaultDisplay();
        if (!Z50UCompat.isMyOsSecondaryDisplay(display)) return;
        final Point real = new Point();
        display.getRealSize(real);
        final int displayId = displayId();
        final int taskId = getTaskId();
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            List<WmClient.Task> tasks = client.list(displayId);
            if (tasks == null) return;
            for (WmClient.Task t : tasks) {
                if (t.taskId != taskId) continue;
                if (t.left == 0 && t.top == 0 && t.right == real.x && t.bottom == real.y) return;
                DexLog.step("z50u", "restoring desktop task " + taskId + " from "
                        + t.left + "," + t.top + "," + t.right + "," + t.bottom
                        + " to 0,0," + real.x + "," + real.y + " (" + why + ")");
                client.bounds(displayId, taskId, 0, 0, real.x, real.y);
                return;
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(clockTick);
    }

    @Override
    public void onBackPressed() {
        if (drawerShown) hideDrawer();
        // the desktop is the bottom of the stack — never finish it
    }

    /**
     * Make sure the display is at the user's Display size: the Default density
     * times their multiple. The desktop app bakes exactly that into every
     * display it makes, so this is normally a no-op — it is here for a display
     * that came up at anything else (the phone's own ~340+ dpi, which reads as
     * absurdly zoomed on a monitor), and for a size this phone chose that the
     * computer has not heard of.
     */
    private void reapplyDensity() {
        int want = DisplaySize.dpiFor(SettingsActivity.defaultDensity(this),
                DexPrefs.sizeFactor(this));
        if (want != currentDisplayDensity()) {
            RequestProvider.enqueue("density", String.valueOf(want));
        }
    }

    /**
     * Keep the Default density the desktop app gave us ({@code base_dpi}): one
     * dp per point of the computer's UI, worked out from its screen, which
     * nothing on the phone can know. The Display size presets are multiples of
     * it. It comes with every start of the desktop and, when the PC window
     * goes to a screen of another scale, ahead of the density that follows
     * ({@link #defaultDensityReceiver}).
     *
     * Never worked out from the density instead: the density is the Default
     * times the Display size only up to the PC's 960 dpi, where it is held,
     * and dividing a held one by the size gives a Default too small.
     */
    private boolean rememberBaseDpi(Intent intent) {
        int base = intent == null ? -1 : intent.getIntExtra("base_dpi", -1);
        if (base <= 0) return false;
        if (DexPrefs.getInt(this, DexPrefs.KEY_BASE_DPI, -1) != base) {
            DexPrefs.prefs(this).edit().putInt(DexPrefs.KEY_BASE_DPI, base).apply();
            DexLog.step("launcher", "the desktop's Default density is " + base + " dpi");
        }
        return true;
    }

    /**
     * A start while we are already running (singleTask): the desktop app setting
     * the desktop up again, which says the Default density of the display it made.
     *
     * A start from another display is also what MOVES this task there, so the
     * display is checked as well (see refreshDisplayMetrics) — posted, so it is
     * read once everything this start delivered has been applied.
     */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (rememberBaseDpi(intent)) reapplyDensity();
        handler.post(this::maybeRebuildForDisplay);
    }

    /**
     * Re-arm the half of "Reduce quality" that lives off the phone.
     *
     * The platform's animation scales are global state that Exit DeX puts back
     * — deliberately, since leaving a phone with its animations switched off is
     * not something a desktop session gets to do. So every fresh session has to
     * ask for them again, exactly like {@link #reapplyDensity()} does.
     *
     * Only ever asks for "on". Off is the phone's own business: nothing here
     * has anything to restore, and the PC already restored it at the end of
     * the last session.
     */
    private void reapplyPerfMode() {
        if (DexPrefs.getBool(this, DexPrefs.KEY_PERF, DexPrefs.DEF_PERF)) {
            RequestProvider.enqueue("perf", "on");
        }
    }

    /**
     * Ask the PC for the pointer speed again, for the same reason
     * {@link #reapplyPerfMode()} asks for the animation scales.
     *
     * It is a Settings.System row that Exit DeX puts back — leaving a phone
     * with a desktop's pointer speed on it is not something a session gets to
     * do — so every fresh session has to raise it once more.
     *
     * Only when it is not the platform default: "0" is what the PC restored to
     * anyway on a phone that never had its own value, and re-sending it would
     * make the PC snapshot and write for nothing.
     */
    private void reapplyPointerSpeed() {
        int speed = DexPrefs.getInt(this, DexPrefs.KEY_CURSOR_SPEED, DexPrefs.DEF_CURSOR_SPEED);
        if (speed != DexPrefs.DEF_CURSOR_SPEED) {
            RequestProvider.enqueue("cursor", "speed." + speed);
        }
    }

    /** The display's live logical density — fresh even when Resources lag. */
    private int currentDisplayDensity() {
        android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(dm);
        return dm.densityDpi;
    }

    /**
     * Re-read the density and width the view tree has to match, and say whether
     * either moved — or the display under it did.
     *
     * Width counts as much as density here: rotating the phone leaves the
     * density alone but carries the shell across {@link #COMPACT_WIDTH_DP},
     * and the tree on screen was built for the other side of that line.
     *
     * The display counts whatever its size, because of the taskbar. It is an
     * overlay WINDOW, added to the display this activity was on when the tree
     * was built, and the window manager does not take it along when the
     * activity's task moves. A desktop moved to another display of the same
     * size and density — a start of this singleTask shell from that display is
     * all it takes — gets no configuration change at all, so nothing rebuilt
     * it: the desktop arrived bare, the bar stayed on the old display and went
     * when that display did, and since taskbarOverlay still said it was up,
     * nothing ever put it back. Measured on an S25 Ultra between two
     * 2464x1296/160 displays.
     */
    private boolean refreshDisplayMetrics() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        int density = currentDisplayDensity();
        int display = displayId();
        boolean changed = density != uiDensity || size.x != uiWidthPx || display != uiDisplayId;
        uiDensity = density;
        uiWidthPx = size.x;
        uiDisplayId = display;
        int widthDp = Math.round(size.x * 160f / Math.max(1, density));
        compact = widthDp < COMPACT_WIDTH_DP;
        barCompact = compact || widthDp < TASKBAR_TIGHT_DP;
        return changed;
    }

    /**
     * Rebuild every view for the display's current density and width, if either
     * moved — or for the display the shell is on now, if that did. Asked from
     * every place a move can show up (see refreshDisplayMetrics), since none of
     * them sees every move. Never once destroyed: a posted check can outlive us,
     * and a rebuild then would put a taskbar up for a desktop that is gone.
     */
    private void maybeRebuildForDisplay() {
        if (isFinishing() || isDestroyed()) return;
        if (!refreshDisplayMetrics()) return;
        rebuildShell();
    }

    /**
     * Throw the whole view tree away and build it again — the one path that
     * cannot leave a stale colour, radius, font or scale behind. Used for both
     * a display-size change and any settings change that repaints the shell.
     */
    private void rebuildShell() {
        if (isFinishing()) return;
        theme = DexTheme.of(this);
        // A `wm density` change moves the pointer's size with everything else
        // and arrives here WITHOUT a settings write, so the cursor cache is
        // dropped on this path too rather than only on DexPrefs.broadcast.
        DexCursors.invalidate();
        dismissPopups();
        hideDrawer();
        // Built at the old density, in the old palette, and possibly parented
        // to the rootFrame that is about to be thrown away.
        if (transferHud != null) {
            transferHud.detach();
            transferHud = null;
        }
        // Same reason as the card above: built at the old density, in the old
        // palette, and parented to a rootFrame that is about to be replaced.
        if (shotHud != null) {
            shotHud.detach();
            shotHud = null;
        }
        detachTaskbar();
        buildUi();
        setupTaskbar();
        // The pad and the pointer are windows of their own — buildUi cannot
        // reach them, so a palette or density change would leave the touchpad
        // painted in the shell's last theme until it was toggled off and on.
        if (pointer != null) pointer.refresh();
        relayoutDock();
        refreshOpenApps();
        updateClock();
    }

    /** Config-change fast path (foreground); the DisplayListener covers the rest. */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        Z50UCompat.hideFreeformCaption(this);
        maybeRebuildForDisplay();
        ensureMyOsDesktopBounds("config");
    }

    /** dp → px from uiDensity, NOT Resources (see uiDensity docs). */
    int dp(float v) {
        return Math.round(v * uiDensity / 160f);
    }

    /** The density the view tree was built for — the grid sizes widgets by it. */
    int uiDensity() {
        return uiDensity;
    }

    /** The shell's main-thread handler, for anything posting onto the UI. */
    Handler handler() {
        return handler;
    }

    /**
     * The desktop's root. Null between rebuilds — anything parenting a view
     * here has to cope with that.
     */
    FrameLayout rootFrame() {
        return rootFrame;
    }

    DexWidgetHost widgetHost() {
        return widgetHost;
    }

    AppWidgetManager widgetManager() {
        return widgetManager;
    }

    /** sp → px for setTextSize — fontScale intentionally ignored. */
    float sp(float v) {
        return v * uiDensity / 160f;
    }

    /**
     * A painted surface: rounded by the "Item rounding" setting, and grained
     * in Paper mode.
     */
    Drawable roundedFill(int color, float radiusDp) {
        return theme.surface(color, dp(theme.radius(radiusDp)));
    }

    /**
     * The same shape with no grain — for the transient layers of a button
     * (hover tint, ripple mask). Grain belongs to the surface underneath;
     * repeating it in every overlay just stacks noise on noise.
     */
    private GradientDrawable plainFill(int color, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(theme.radius(radiusDp)));
        return d;
    }

    /**
     * True when text painted straight onto the wallpaper should be light ink.
     * This follows the WALLPAPER, not the theme: those pixels sit on the
     * backdrop, not on any of our surfaces, so a light theme over a dark
     * wallpaper still needs white labels.
     */
    boolean deskLightInk() {
        return Wallpapers.lightInk(this,
                DexPrefs.wallpaper(this),
                DexPrefs.getInt(this, DexPrefs.KEY_WALL_DIM, DexPrefs.DEF_WALL_DIM));
    }

    /** Logical width of this display in dp — the number the layout branches on. */
    /** The shell's display width in px — what a flyout has to fit inside. */
    int uiWidthPx() {
        return uiWidthPx;
    }

    int displayWidthDp() {
        return Math.round(uiWidthPx * 160f / Math.max(1, uiDensity));
    }

    /**
     * True when the shell is on a display too narrow for the desktop chrome —
     * the phone's own screen, or a desktop display driven at a phone-like
     * "Display size".
     *
     * This is a LAYOUT switch, not a feature switch. Every control the desktop
     * bar and drawer have is still built in compact; they are drawn tighter and
     * arranged so they cannot overlap. Hiding controls below a width would make
     * the phone shell a different product from the desktop one, and the width
     * changes under us on every rotation.
     */
    boolean compact() {
        return compact;
    }

    /**
     * True when the shell is drawn on the phone's OWN screen rather than on a
     * display of its own.
     *
     * <p>Unlike {@link #compact()} this IS a feature switch, and the only one
     * in the shell. A desktop display is a picture on a computer with a mouse
     * and a keyboard in front of it; the phone's screen is a touchscreen the
     * user is holding, with its own back gesture, its own clock, its own
     * battery icon and no pointer at all. The taskbar's three clusters are
     * either duplicated by the phone's own chrome (clock, battery, nav keys)
     * or aimed at a computer that is not there (the fullscreen toggle drives
     * the PC's scrcpy window) — so on this display the bar is replaced by a
     * dock of the three things that still mean something: the drawer, the
     * touchpad, and the way out. See {@link #buildPhoneDock}.
     *
     * <p>By DISPLAY and not by width, for the reason {@link #compact()} gives:
     * a desktop display driven at a phone-like "Display size" is narrow and
     * still a desktop. A null display is a window on its way out; treat it as
     * the phone, which is the branch that assumes nothing.
     */
    boolean onPhone() {
        Display display = getDisplay();
        return display == null || display.getDisplayId() == Display.DEFAULT_DISPLAY;
    }

    /**
     * Height of the system's own bottom bar (gesture pill or nav keys) on this
     * display, in px.
     *
     * For views inside the ACTIVITY window only. targetSdk 35 runs that window
     * edge to edge, so nothing else insets what we draw in it. Our overlay
     * WINDOWS must NOT add these: WindowManager already lays an
     * APPLICATION_OVERLAY out inside the safe area — measured on a 1080x2400
     * phone screen, parent=[0,121][1080,2337] against a 121/63 status/nav pair
     * — and adding the inset a second time floats the bar a whole gesture pill
     * clear of the edge it is anchored to.
     *
     * Zero on a desktop display, which has no system bars — measured: an
     * overlay there gets parent=[0,0][1920,1080], the whole surface. So this
     * asks the display rather than the compact flag. A phone screen turned
     * landscape is past 600dp and still has a status bar; gating on width
     * would slide the desktop's own chrome underneath it.
     */
    int bottomSystemInset() {
        return systemInset(false);
    }

    /** Same, for the status bar / cutout at the top. */
    int topSystemInset() {
        return systemInset(true);
    }

    private int systemInset(boolean top) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return 0;
        try {
            android.graphics.Insets in = getWindowManager().getCurrentWindowMetrics()
                    .getWindowInsets()
                    .getInsets(android.view.WindowInsets.Type.systemBars()
                            | android.view.WindowInsets.Type.displayCutout());
            return top ? in.top : in.bottom;
        } catch (Exception e) {
            return 0;
        }
    }

    /** Icon edge in dp for app tiles, from the "Desktop icons" setting. */
    int iconDp() {
        switch (DexPrefs.getString(this, DexPrefs.KEY_ICON_SIZE, DexPrefs.DEF_ICON_SIZE)) {
            case "small":
                return 42;
            case "large":
                return 62;
            default:
                return 50;
        }
    }

    /**
     * Background for a taskbar control: a resting fill, a brighter fill while
     * the pointer hovers — this desktop is mouse-driven over scrcpy, so hover
     * reads as much as press — and a ripple that animates on tap. The mask
     * clips the ripple to the same rounded rect so it never bleeds outside
     * the button. Views get hover/pressed state for free once they are
     * clickable, which setOnClickListener does.
     */
    Drawable tapBackground(int restColor, int hoverColor, float radiusDp) {
        StateListDrawable content = new StateListDrawable();
        content.addState(new int[]{android.R.attr.state_hovered}, plainFill(hoverColor, radiusDp));
        content.addState(new int[0], plainFill(restColor, radiusDp));
        return new RippleDrawable(
                ColorStateList.valueOf(theme.ripple), content, plainFill(0xFFFFFFFF, radiusDp));
    }

    /** Hover shade for a button that is already painted in a solid colour. */
    private static int lighten(int color) {
        return Color.argb(Color.alpha(color),
                Math.min(255, Color.red(color) + 24),
                Math.min(255, Color.green(color) + 24),
                Math.min(255, Color.blue(color) + 24));
    }

    /**
     * Empty icon-over-label tile — child 0 is the ImageView, child 1 the label.
     * Shared by the drawer grid, the drawer's pinned row and the desktop grid so
     * an app looks identical wherever it appears. Callers fill in the drawable
     * and the text.
     *
     * The label is fixed at two lines: without it a long name overflows and is
     * clipped at BOTH ends by the center gravity ("ACE Money Transfer" → "CE
     * Money Transfe"), and cells in a row stop lining up.
     */
    LinearLayout newIconTile(int iconDp) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(6), dp(10), dp(6), dp(10));
        // hover highlight + tap ripple, same feedback as the taskbar controls
        tile.setBackground(tapBackground(0x00000000, theme.hover, 14));

        ImageView icon = new ImageView(this);
        tile.addView(icon, new LinearLayout.LayoutParams(dp(iconDp), dp(iconDp)));

        TextView label = new TextView(this);
        label.setTextColor(theme.textDim);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12));
        label.setGravity(Gravity.CENTER_HORIZONTAL);
        label.setLines(2);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setPadding(dp(2), dp(6), dp(2), 0);
        tile.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Tiles are made lazily by the drawer's adapter, long after buildUi's
        // one-shot pass over the tree — so the chosen font and pointer are
        // applied here.
        DexFonts.applyTo(this, tile);
        DexCursors.apply(tile, DexCursors.ROLE_HAND);
        return tile;
    }

    /**
     * Taskbar as a window of its own: floats above the app windows, so it is
     * usable while apps are maximized — an accessibility overlay of the
     * caption service where it can be, a TYPE_APPLICATION_OVERLAY otherwise
     * (see attachTaskbarOverlay). Falls back to an in-activity bar with
     * neither (the overlay permission is granted by the PC via appops).
     */
    private void setupTaskbar() {
        // Survives a density rebuild: the CPU figure is a delta between two
        // readings, and a fresh sampler would have to throw the first one away.
        if (sysStats == null) sysStats = new SysStats(this);
        taskbarEdge = onPhone() ? DexPrefs.EDGE_BOTTOM : DexPrefs.taskbarEdge(this);
        taskbarCollapsed = !onPhone() && DexPrefs.taskbarCollapsed(this);   // v20.20 drawer
        taskbarVertical = !onPhone() && !taskbarCollapsed
                && (taskbarEdge == DexPrefs.EDGE_LEFT || taskbarEdge == DexPrefs.EDGE_RIGHT);
        // Frames are counted for a desktop display only: the phone's own screen is
        // not streamed anywhere, so it has no FPS to show.
        sysStats.setFpsDisplay(displayId() > 0 ? displayId() : -1);
        setupPerfGauge();
        if (taskbarCollapsed) {
            // v20.20: the bar is tucked into the left edge; wmd draws the › pull handle
            // (TASKBAR none -> EDGE_NONE: full-display work area + floating reveal overlay).
            taskbarView = null;
            return;
        }
        taskbarView = buildTaskbar();
        // Its own window, an overlay of either kind, so the activity's pointers
        // do not reach it — a PointerIcon resolves inside one ViewRootImpl and
        // no further. Done here rather than after attachTaskbarOverlay so the
        // in-activity fallback is covered by the same line.
        DexCursors.decorate(taskbarView);
        if (attachTaskbarOverlay()) return;
        // No overlay permission yet: show an in-activity bar so the desktop is
        // usable, but keep watching. The PC grants the app-op over adb, and if
        // it lands late this upgrades to the floating bar instead of leaving
        // the taskbar stuck underneath every app window. Not where overlays
        // are buried: there the permission arriving changes nothing.
        addTaskbarToActivity();
        if (!overlaysBuried() && !Z50UCompat.isMyOsSecondaryDisplay(getDisplay())) {
            scheduleOverlayUpgrade(0);
        }
    }

    private void addTaskbarToActivity() {
        if (onPhone()) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(DOCK_DP),
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            // targetSdk 35 runs the activity window edge to edge, so on the phone's
            // own screen this would otherwise land under the gesture pill.
            lp.bottomMargin = bottomSystemInset() + dockLift();
            rootFrame.addView(taskbarView, lp);
            return;
        }
        // Desktop: pin to the physical edge with zero margin. The old code used
        // bottomSystemInset() here too; on MyOS that inset can briefly be stale
        // (or report a nav bar after display recreation), which lifted the bar
        // off the bottom edge. A desktop taskbar belongs flush to its chosen edge.
        FrameLayout.LayoutParams lp = desktopTaskbarParams();
        rootFrame.addView(taskbarView, lp);
        maybeAnimateTaskbarIn();   // v20.20: drawer slide-in after expanding
    }

    /** In-activity desktop taskbar params for the current dock edge. */
    private FrameLayout.LayoutParams desktopTaskbarParams() {
        int bar = dp(TASKBAR_DP);
        FrameLayout.LayoutParams lp;
        switch (taskbarEdge) {
            case DexPrefs.EDGE_TOP:
                lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, bar,
                        Gravity.TOP);
                break;
            case DexPrefs.EDGE_LEFT:
                lp = new FrameLayout.LayoutParams(bar, ViewGroup.LayoutParams.MATCH_PARENT,
                        Gravity.START);
                break;
            case DexPrefs.EDGE_RIGHT:
                lp = new FrameLayout.LayoutParams(bar, ViewGroup.LayoutParams.MATCH_PARENT,
                        Gravity.END);
                break;
            default:
                lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, bar,
                        Gravity.BOTTOM);
                break;
        }
        lp.leftMargin = lp.topMargin = lp.rightMargin = lp.bottomMargin = 0;
        return lp;
    }

    /** {@code Display.FLAG_TRUSTED}, hidden in the SDK; this value since Android 11. */
    private static final int DISPLAY_FLAG_TRUSTED = 1 << 7;

    /**
     * Can an overlay window of ours be SEEN on this desktop's display? Every
     * overlay we own — the taskbar, the Start menu, the notification cards, the
     * HUDs — asks this rather than {@link Settings#canDrawOverlays} alone, and
     * takes its in-activity fallback when the answer is no.
     */
    boolean overlaysUsable() {
        if (!Settings.canDrawOverlays(this) || overlaysBuried()) return false;
        // MyOS 13 hides every TYPE_APPLICATION_OVERLAY window on a secondary
        // display (mForceHideNonSystemOverlayWindow=true), so the drawer, the
        // notification cards and the HUDs must use their in-activity fallbacks
        // there. The taskbar is the exception and has its own accessibility
        // overlay path in attachTaskbarOverlay().
        if (Z50UCompat.isMyOsSecondaryDisplay(getDisplay())) return false;
        return true;
    }

    /**
     * True where the permission is granted and the overlay is drawn UNDER the
     * apps anyway.
     *
     * Samsung, on a virtual display that is not trusted: the window manager's
     * own tree has the overlay above the apps, but One UI parents the display's
     * whole app layer (DefaultTaskDisplayArea) to a RootWrapper above the Root
     * that every overlay lives in. The overlay is added, reported shown, and
     * never composited — the full-screen desktop covers it. Measured on a
     * Galaxy A13 (One UI 4, Android 12) as SurfaceFlinger's layer tree for the
     * scrcpy display; the phone's own screen keeps overlays above apps.
     *
     * Trusted displays (Android 13+, where scrcpy can ask for one) are not
     * affected — that is the S25 Ultra the desktop is built on — and neither is
     * MIUI, which draws overlays above apps on the same untrusted display. From
     * Android 11 because that is where both the display-area hierarchy and the
     * trusted flag begin.
     */
    private boolean overlaysBuried() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && overlaysBuried(getDisplay());
    }

    /** {@link #overlaysBuried()} for any display: the phone touchpad's pointer asks too. */
    static boolean overlaysBuried(Display display) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        if (!"samsung".equalsIgnoreCase(Build.MANUFACTURER)) return false;
        return display != null
                && display.getDisplayId() != Display.DEFAULT_DISPLAY
                && (display.getFlags() & DISPLAY_FLAG_TRUSTED) == 0;
    }

    /**
     * Add the taskbar as an always-on-top window of its own; false if no such
     * window can be had.
     *
     * On a desktop display that is an accessibility overlay of the caption
     * service, and an application overlay only while the service is down.
     * Android hides every application overlay, on every display, for as long
     * as any window that asks it to is showing — a permission prompt, an app
     * lock's PIN screen (HIDE_NON_SYSTEM_OVERLAY_WINDOWS). Those open on the
     * phone's own screen, out of sight of the computer, and the bar was gone
     * from the desktop until the phone was answered (issue #11: an app lock
     * asking for its PIN each time the gallery opened). Accessibility overlays
     * are not hidden — the touchpad's arrow stands on the same exemption — and
     * need no overlay permission either. The service is restarted on every
     * connect and its overlays go with it, so {@link #retakeTaskbarWindow}
     * moves the bar each time.
     *
     * That puts the bar above the input method too, where it would cover the
     * keyboard's bottom row — if one ever opened on this display. It does not:
     * with our shell the PC leaves force_desktop_mode_on_external_displays off
     * (adb_prepare_desktop), and the keyboard goes to the phone.
     *
     * The phone's own dock stays an application overlay on purpose: there the
     * prompt is on the same screen, and hiding what could cover it is the
     * point of the rule.
     */
    private boolean attachTaskbarOverlay() {
        if (overlaysBuried()) {
            DexLog.step("taskbar", "overlays draw under apps on this display (Samsung, "
                    + "untrusted) — the taskbar goes inside the desktop instead");
            return false;
        }
        // MyOS 13 on the Z50U also composites overlays under the desktop on a
        // secondary display: WindowManager reports the TYPE_ACCESSIBILITY_OVERLAY
        // as visible at layer 311000, but SurfaceFlinger parents its WindowToken
        // under WindowedMagnification (z 0) while the desktop task sits in the
        // FullscreenMagnification/DefaultTaskDisplayArea branch above it. The
        // buffer is drawn and then covered by the opaque LauncherActivity, which
        // is exactly the missing taskbar seen on the external monitor. Keep the
        // bar inside the activity; apps launched here reserve bottomChrome(), so
        // the strip stays visible below freeform windows. CaptionService remains
        // enabled for window tracking/minimise, but must not host the taskbar.
        if (Z50UCompat.isMyOsSecondaryDisplay(getDisplay())) {
            DexLog.warn("taskbar", "[z50u] overlay is composited under the desktop on this MyOS display — "
                    + "taskbar stays inside the activity");
            return false;
        }
        if (!onPhone() && addTaskbarToCaptionService()) return true;
        if (!android.provider.Settings.canDrawOverlays(this)) {
            DexLog.warn("taskbar", "no overlay permission yet — app windows will cover the bar");
            return false;
        }
        try {
            getWindowManager().addView(taskbarView,
                    taskbarParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY));
        } catch (Exception e) {
            DexLog.warn("taskbar", "overlay window rejected", e);
            return false;
        }
        taskbarWm = getWindowManager();
        taskbarService = null;
        taskbarOverlay = true;
        return true;
    }

    /**
     * The taskbar as an accessibility overlay of {@link CaptionService}, on this
     * desktop's display; false while the service is down or will not host it.
     *
     * The touchpad arrow's two hosts, in its order (DesktopPointer#addArrow):
     * the service's window context, which Android 14 and later take, then its
     * display context, which carries the service's overlay token for the
     * display below that. Android 11 and later only, as Activity#getDisplay
     * and window contexts are.
     */
    private boolean addTaskbarToCaptionService() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false;
        CaptionService service = CaptionService.live();
        Display display = getDisplay();
        if (service == null || display == null) return false;
        return addTaskbarTo(CaptionService.overlayContext(display.getDisplayId()), service)
                || addTaskbarTo(service.createDisplayContext(display), service);
    }

    private boolean addTaskbarTo(Context host, CaptionService service) {
        if (host == null) return false;
        WindowManager wm = host.getSystemService(WindowManager.class);
        try {
            // Fresh params for each try: a refused addView has already stamped
            // the host's token on the ones it was handed.
            wm.addView(taskbarView,
                    taskbarParams(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY));
        } catch (RuntimeException e) {
            DexLog.step("taskbar", "refused as an accessibility overlay ("
                    + e.getMessage() + ") — trying the next way");
            return false;
        }
        taskbarWm = wm;
        taskbarService = service;
        taskbarOverlay = true;
        // Of two accessibility overlays the later is on top, and the arrow
        // has to stay above the bar it is pointing at.
        DesktopPointer.raise();
        return true;
    }

    /** The taskbar's window: the full-width strip on a desktop, the floating dock on the phone. */
    private WindowManager.LayoutParams taskbarParams(int type) {
        boolean dock = onPhone();
        int bar = dp(TASKBAR_DP);
        int w = ViewGroup.LayoutParams.MATCH_PARENT;
        int h = bar;
        int gravity = Gravity.BOTTOM;
        if (dock) {
            w = ViewGroup.LayoutParams.WRAP_CONTENT;
            h = dp(DOCK_DP);
            gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        } else if (taskbarVertical) {
            w = bar;
            h = ViewGroup.LayoutParams.MATCH_PARENT;
            gravity = taskbarEdge == DexPrefs.EDGE_LEFT
                    ? (Gravity.START | Gravity.TOP) : (Gravity.END | Gravity.TOP);
        } else if (taskbarEdge == DexPrefs.EDGE_TOP) {
            gravity = Gravity.TOP;
        }
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                w, h, type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        // No y offset for the gesture pill here, unlike addTaskbarToActivity:
        // an overlay window is already laid out inside the safe area (see
        // bottomSystemInset). The dock's own offset is the touchpad above it.
        lp.gravity = gravity;
        lp.y = dock ? dockLift() : 0;
        return lp;
    }

    /** Take the taskbar off whichever window holds it: one of its own, or the activity's. */
    private void detachTaskbar() {
        if (taskbarView == null) return;
        if (taskbarOverlay) {
            try {
                taskbarWm.removeViewImmediate(taskbarView);
            } catch (Exception ignored) {
            }
        } else if (taskbarView.getParent() instanceof ViewGroup) {
            ((ViewGroup) taskbarView.getParent()).removeView(taskbarView);
        }
        taskbarOverlay = false;
        taskbarWm = null;
        taskbarService = null;
    }

    /**
     * The caption service came up or went away; it says so from both ends, and
     * the PC restarts it on every connect. An accessibility overlay goes with
     * the service that holds it, so the taskbar moves now rather than vanish.
     */
    static void captionServiceChanged() {
        LauncherActivity desktop = liveDesktop();
        if (desktop != null) desktop.handler.post(desktop::retakeTaskbarWindow);
    }

    private void retakeTaskbarWindow() {
        if (isFinishing() || isDestroyed() || taskbarView == null || onPhone()) return;
        // On the Z50U's MyOS secondary display the taskbar deliberately stays
        // inside the activity (overlays are composited under the desktop), so
        // CaptionService coming up or going away must not move it.
        if (Z50UCompat.isMyOsSecondaryDisplay(getDisplay())) return;
        CaptionService service = CaptionService.live();
        // Settled on the service that is up now — by instance: a restart can
        // land both of its ends before this runs — or, with none up, on no
        // service at all.
        boolean settled = taskbarOverlay
                ? taskbarService == service
                : service == null || overlaysBuried();
        if (settled) return;
        detachTaskbar();
        if (!attachTaskbarOverlay()) {
            addTaskbarToActivity();
            // Inside the activity for want of the permission: keep watching for it, as
            // the first seating does (a chain already running stops at the upgrade).
            if (!overlaysBuried() && !Z50UCompat.isMyOsSecondaryDisplay(getDisplay())) {
                scheduleOverlayUpgrade(0);
            }
        }
        DexLog.step("taskbar", "caption service " + (service != null ? "up" : "gone")
                + " — taskbar re-seated " + taskbarWhere());
    }

    /** Where the taskbar is, for the log. */
    private String taskbarWhere() {
        if (!taskbarOverlay) return "inside the activity";
        return taskbarService != null ? "as an accessibility overlay" : "as an overlay window";
    }

    /**
     * How far the phone dock floats off the bottom edge, in px.
     *
     * <p>A gap always, because the dock is a pill and a pill flush to the edge
     * reads as a bar that failed to reach it — plus the whole touchpad when
     * one is up, so the dock is never the thing your thumb hits while aiming
     * for the pad. Zero on a desktop display, where the bar IS the edge.
     */
    private int dockLift() {
        if (!onPhone()) return 0;
        int pad = 0;
        if (pointer != null && pointer.showing()) {
            Point size = new Point();
            getWindowManager().getDefaultDisplay().getRealSize(size);
            pad = DexPointer.heightPx(this, size.y);
        }
        return dp(10) + pad;
    }

    /**
     * Height at the bottom of the display that belongs to the shell's own
     * chrome, in px — what every full-surface panel and every launched window
     * has to stop short of.
     *
     * On a desktop display that is the taskbar and nothing else, which is why
     * this used to be {@code dp(TASKBAR_DP)} spelled out at each call site. On
     * the phone it is the dock, and the touchpad underneath it when one is up:
     * a window sized against the taskbar's 52dp there would put its bottom
     * quarter under a pad the user is dragging a finger across.
     *
     * <p>NOT the system's own bars — those are {@link #bottomSystemInset},
     * which some callers owe and others (anything already laid out inside the
     * safe area) do not.
     */
    private int bottomChrome() {
        if (onPhone()) return dockLift() + dp(DOCK_DP);
        // v20.20: a collapsed taskbar (drawer tucked into the left edge) reserves nothing;
        // wmd's work area is the whole panel in that state (TASKBAR none).
        if (taskbarCollapsed) return 0;
        // Desktop: only a bottom-docked taskbar eats bottom space. A top or
        // side rail is accounted for by the dedicated dock insets below and by
        // wmd's work rectangle.
        return taskbarEdge == DexPrefs.EDGE_BOTTOM ? dp(TASKBAR_DP) : 0;
    }

    /** Horizontal/vertical space a desktop side/top taskbar takes, in px. */
    private int dockInsetLeft() {
        return !onPhone() && !taskbarCollapsed && taskbarEdge == DexPrefs.EDGE_LEFT
                ? dp(TASKBAR_DP) : 0;
    }

    private int dockInsetRight() {
        return !onPhone() && !taskbarCollapsed && taskbarEdge == DexPrefs.EDGE_RIGHT
                ? dp(TASKBAR_DP) : 0;
    }

    private int dockInsetTop() {
        return !onPhone() && !taskbarCollapsed && taskbarEdge == DexPrefs.EDGE_TOP
                ? dp(TASKBAR_DP) : 0;
    }

    /**
     * The same reserve in DISPLAY coordinates, which is a different number.
     *
     * {@link #bottomChrome} measures our own chrome from where it is drawn, and
     * the dock is drawn inside the safe area — the window manager lays an
     * APPLICATION_OVERLAY out above the gesture pill. A launch rect is in raw
     * display pixels, where that pill is real estate like any other, so it owes
     * the system inset on top. Measured on a 1080x2340 phone: chrome 187px,
     * pill 43px, and a window sized against the first alone runs 43px under the
     * dock.
     *
     * <p>Identical to {@link #bottomChrome} on a desktop display, which has no
     * system bars at all.
     */
    private int bottomReserve() {
        return bottomSystemInset() + bottomChrome();
    }

    /** What the icon grid owes the chrome below it, in px. */
    private int deskBottomInset() {
        return bottomReserve() + dp(onPhone() ? 8 : 14);
    }

    /** Re-seat the desktop grid and corner title around the current taskbar edge. */
    private void applyDesktopInsets() {
        int topStripDp = DexPrefs.desktopTopDp(this);
        int left = dp(compact ? 10 : 18) + dockInsetLeft();
        int top = topSystemInset() + dockInsetTop()
                + dp(compact ? Math.min(34, topStripDp) : topStripDp);
        int right = dp(compact ? 10 : 18) + dockInsetRight();
        if (desktopGrid != null) desktopGrid.setPadding(left, top, right, deskBottomInset());
        if (deskTitleView != null) {
            deskTitleView.setPadding(dp(compact ? 14 : 28) + dockInsetLeft(),
                    topSystemInset() + dockInsetTop()
                            + dp(compact ? 10 : Math.max(6, Math.round(topStripDp * 0.32f))),
                    0, 0);
        }
    }

    /** App-drawer panel padding for its host and the current taskbar edge. */
    private void styleDrawerPanel(LinearLayout panel, int pad, boolean overlayHost) {
        if (panel == null) return;
        if (overlayHost) {
            panel.setPadding(pad, drawerTopPad(), pad, dp(12));
            return;
        }
        panel.setPadding(pad + dockInsetLeft(),
                topSystemInset() + drawerTopPad() + dockInsetTop(),
                pad + dockInsetRight(), bottomReserve() + dp(12));
    }

    /** Re-seat the dock and the icon grid after the touchpad came or went. */
    private void relayoutDock() {
        if (!onPhone()) return;
        if (desktopGrid != null) {
            desktopGrid.setPadding(desktopGrid.getPaddingLeft(), desktopGrid.getPaddingTop(),
                    desktopGrid.getPaddingRight(), deskBottomInset());
        }
        if (taskbarView == null) return;
        try {
            if (taskbarOverlay) {
                WindowManager.LayoutParams lp =
                        (WindowManager.LayoutParams) taskbarView.getLayoutParams();
                lp.y = dockLift();
                taskbarWm.updateViewLayout(taskbarView, lp);
            } else if (taskbarView.getLayoutParams() instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp =
                        (FrameLayout.LayoutParams) taskbarView.getLayoutParams();
                lp.bottomMargin = bottomSystemInset() + dockLift();
                taskbarView.setLayoutParams(lp);
            }
        } catch (Exception e) {
            DexLog.warn("pointer", "cannot re-seat the dock", e);
        }
    }

    /**
     * The performance gauge, top right, in the desktop's OWN view tree.
     *
     * It began as a TYPE_APPLICATION_OVERLAY window, so it would stay visible
     * over app windows. That put it above everything — including the title bar
     * of any app window in the top-right corner, whose close and maximise
     * controls it sat on top of and swallowed the taps for. A status readout
     * is not worth a window control, so it lives on the desktop layer instead:
     * on the desktop it reads like a widget, and an app window covers it, which
     * is where it belongs.
     *
     * Consequence, and it is the intended one: the gauge is visible on the
     * desktop only. The Task Manager it opens is the surface for looking at
     * load while something else is in front.
     */
    private void setupPerfGauge() {
        detachPerfGauge();
        // buildUi() always runs first (see onCreate and the density rebuild),
        // so this is the fresh root — but never assume a view tree exists.
        if (rootFrame == null) return;
        perfGaugeView = buildPerfGauge();
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        int topStripDp = DexPrefs.desktopTopDp(this);
        lp.topMargin = topSystemInset() + dockInsetTop()
                + dp(Math.max(4, Math.round(topStripDp * 0.21f)));
        lp.rightMargin = dp(12) + dockInsetRight();
        // Added last, so it draws over the icon grid rather than under it.
        rootFrame.addView(perfGaugeView, lp);
    }

    private void detachPerfGauge() {
        if (perfGaugeView != null && perfGaugeView.getParent() instanceof ViewGroup) {
            ((ViewGroup) perfGaugeView.getParent()).removeView(perfGaugeView);
        }
        perfGaugeView = null;
        perfLabels = null;
        perfBars = null;
        perfFpsColumn = null;
    }

    private void scheduleOverlayUpgrade(int attempt) {
        // Every second for the first ten, then every five seconds up to two minutes: the
        // permission can come late. MIUI took it back after an update of this app, and the
        // computer gives it again a few seconds on (adb.rs), after the first ten were spent
        // (Redmi Note 7, 2026-11-24): the bar stayed under the windows for the session.
        if (attempt >= 32 || taskbarOverlay) return;
        handler.postDelayed(() -> {
            if (taskbarOverlay || isFinishing()) return;
            if (overlaysUsable()) {
                rootFrame.removeView(taskbarView);
                if (!attachTaskbarOverlay()) addTaskbarToActivity();
            } else {
                scheduleOverlayUpgrade(attempt + 1);
            }
        }, attempt < 10 ? 1000 : 5000);
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        rootFrame = root;
        root.setBackground(Wallpapers.drawable(this,
                DexPrefs.wallpaper(this),
                DexPrefs.getInt(this, DexPrefs.KEY_WALL_DIM, DexPrefs.DEF_WALL_DIM),
                theme.grainAlpha, theme.paperTexture));

        // ── desktop layer: the icon grid fills the canvas, inset above the
        // taskbar strip and below the title / the grid's own "Remove" pill ──
        taskbarEdge = onPhone() ? DexPrefs.EDGE_BOTTOM : DexPrefs.taskbarEdge(this);
        taskbarCollapsed = !onPhone() && DexPrefs.taskbarCollapsed(this);   // v20.20 drawer
        taskbarVertical = !onPhone() && !taskbarCollapsed
                && (taskbarEdge == DexPrefs.EDGE_LEFT || taskbarEdge == DexPrefs.EDGE_RIGHT);
        desktopGrid = new DesktopGrid(this);
        // The insets are 0 on a desktop display, which has no system bars of
        // its own; on the phone's screen they are what keeps the first row of
        // icons out from under the status bar and the gesture pill.
        root.addView(desktopGrid, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // drawn over the grid but never clickable, so taps fall through to it
        TextView title = new TextView(this);
        deskTitleView = title;
        title.setText(getString(R.string.app_name));
        // over the wallpaper, not over a panel — ink follows the backdrop
        title.setTextColor(deskLightInk() ? 0x88e7ecf3 : 0x99101828);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        root.addView(title, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        applyDesktopInsets();

        // The drawer is built here but attached on demand — as its own
        // always-on-top overlay window when permitted (see showDrawer), so it
        // covers app windows instead of hiding behind them.
        buildDrawer();
        drawer.setVisibility(View.GONE);

        setContentView(root);
        Z50UCompat.hideFreeformCaption(this);
        applyCaptionBarPref();
        DexCursors.decorate(root);
        // The grid is clickable ONLY so the empty-desktop long-press fires
        // (DesktopGrid's constructor), and decorate's tree walk cannot tell
        // that from a real target — left alone it puts the link hand over the
        // whole wallpaper. Tiles keep their own hand from newIconTile.
        DexCursors.apply(desktopGrid, DexCursors.ROLE_ARROW);
        DexFonts.applyTo(this, root);
        // a density rebuild throws the whole view tree away — repopulate the
        // fresh grid (a no-op on the very first pass, before loadApps)
        desktopGrid.reload();

        // Pre-provision Linux once the desktop is up, so the distro is
        // installed (or visibly installing) before the user ever opens the
        // tile — the app owns this now, no PC push. Idempotent: it no-ops once
        // the distro is ready and at this build's feature level.
        //
        // POSTED, not called here. This is the busiest moment the launcher
        // has — the app list, the grid, the taskbar overlay and the caption
        // service all land in the same second — and anything that arms a
        // platform deadline against the main thread is asking to miss it.
        if (Linux.abiSupported()) {
            // The shared folder exists from the first desktop session, not
            // from the first Linux launch: someone staging files in My Files
            // or over USB before ever opening Linux has to find it there. Off
            // the main thread — it touches the filesystem, and the scan is a
            // blocking binder round trip.
            new Thread(() -> {
                Linux.ensureSharedDir();
                Linux.scanShared(this);
            }, "linux-shared-dir").start();
            root.postDelayed(() -> LinuxService.provision(this), 3000);
            // Remote access, if the user left it on. A desktop session starts
            // with the PC force-stopping this package, which takes the tunnel
            // and every SSH session with it; this is the moment it comes back.
            // Same delay as the provision, for the same reason.
            root.postDelayed(() -> LinuxService.remoteResume(this), 3000);
            // The guest's apps, for the app list: read once the desktop has
            // settled, then again whenever the drawer opens a while later.
            root.postDelayed(() -> loadLinuxApps(true), 3500);
            // Linux apps' windows still open from before this process started.
            root.postDelayed(() -> {
                if (!onPhone()) LinuxWindows.get(this).resume();
            }, 3500);
        }
    }

    private GridView buildAppGrid() {
        GridView grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        // A 58dp gutter per column costs a whole column on a phone-width
        // display, so compact packs the cells closer instead of dropping to
        // three-across with half the drawer empty.
        grid.setColumnWidth(dp(iconDp() + (compact ? 20 : 58)));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setVerticalSpacing(dp(8));
        // Each cell is clickable itself (see getView) so it highlights under
        // the mouse pointer — AbsListView's shared selector cannot track
        // hover per item. The selector is therefore disabled entirely.
        grid.setSelector(new ColorDrawable(0x00000000));
        grid.setVerticalScrollBarEnabled(false);
        adapter = new BaseAdapter() {
            @Override public int getCount() { return shownApps.size(); }
            @Override public Object getItem(int i) { return shownApps.get(i); }
            @Override public long getItemId(int i) { return i; }

            @Override
            public View getView(int i, View convert, ViewGroup parent) {
                LinearLayout cell;
                ImageView icon;
                TextView label;
                if (convert instanceof LinearLayout) {
                    cell = (LinearLayout) convert;
                } else {
                    cell = newIconTile(iconDp());
                }
                icon = (ImageView) cell.getChildAt(0);
                label = (TextView) cell.getChildAt(1);
                AppEntry app = shownApps.get(i);
                icon.setImageDrawable(app.icon);
                label.setText(app.label);
                // click on the cell (not the list) — being clickable is what
                // makes the hover state above light up under the mouse
                cell.setOnClickListener(v -> launch(app));
                // hold an app → the drawer gets out of the way and the app
                // rides the pointer onto the desktop grid
                cell.setOnLongClickListener(v -> {
                    startDesktopDrag(app);
                    return true;
                });
                return cell;
            }
        };
        grid.setAdapter(adapter);
        appGrid = grid;
        return grid;
    }

    /**
     * The drawer's own top padding, before whatever its host adds.
     *
     * As an overlay window this is the whole of it — that window is already
     * laid out below the status bar. Inside the activity it is not, so
     * {@link #showDrawer} adds the top inset there.
     */
    private int drawerTopPad() {
        return dp(compact ? 14 : 24);
    }

    /**
     * The launcher surface, in whichever shape this shell wants it, inside the
     * window root that hosts the drag onto the desktop.
     *
     * Both shells go through here so the drag layer, the Back/Esc handling and
     * the overlay window they all live in are written once — the DeX drawer and
     * the Start menu differ only in the panel and in how much of the window it
     * covers.
     */
    private void buildDrawer() {
        LinearLayout panel = theme.win11 ? buildStartPanel() : buildDexDrawerPanel();
        drawerPanel = panel;

        // The window root is a frame so the drag layer can sit over the panel:
        // once a drag starts the panel is hidden and only the layer paints,
        // leaving the desktop grid visible straight through this window.
        drawer = new DrawerRoot(this);
        drawer.addView(panel, theme.win11
                ? startPanelParams()
                : new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
        if (theme.win11) {
            // The Start menu leaves most of its window empty, and a click in
            // that emptiness is a click on the desktop — which in Windows
            // dismisses the menu. Only reached when the panel did not take the
            // touch itself, since it is clickable.
            drawer.setOnClickListener(v -> hideDrawer());
        }
        dragLayer = new DragLayer(this);
        dragLayer.setVisibility(View.GONE);
        drawer.addView(dragLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Third window of the shell, and the one whose pointer changes mid
        // gesture — see DragLayer.onResolvePointerIcon.
        DexCursors.decorate(drawer);
        // Same trap as the desktop grid: the panel is clickable only to swallow
        // taps that would otherwise fall through, and every AbsListView is
        // clickable straight from its own constructor. Neither is something to
        // click, so the hand is taken back — and it has to be taken back AFTER
        // decorate's walk, which would otherwise put it straight back. The
        // cells inside keep theirs.
        DexCursors.apply(panel, DexCursors.ROLE_ARROW);
        DexCursors.apply(appGrid, DexCursors.ROLE_ARROW);
        // Its own window, so buildUi's pass over the activity's tree never
        // reaches it — the drawer asks for the chosen font itself.
        DexFonts.applyTo(this, drawer);
    }

    /** The DeX shell's drawer: one full-surface panel of apps. */
    private LinearLayout buildDexDrawerPanel() {
        // Dropped rather than left dangling: switching shell rebuilds the whole
        // view tree, and a stale startContent would let updateStartMode hide
        // the drawer's own app grid — the two shells share that one view.
        startContent = null;
        startPinnedScroll = null;
        startPinnedGrid = null;
        startRecommended = null;
        startHeader = null;
        startAllAppsButton = null;

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        // the drawer is the largest surface we own — in Paper mode it is where
        // the grain reads most, so it goes through surface() like the rest
        panel.setBackground(theme.surface(theme.panel(), 0f));
        int pad = dp(compact ? 14 : 48);
        // The in-activity flavour; showDrawer sets it again for whichever host
        // the drawer actually gets.
        styleDrawerPanel(panel, pad, false);
        panel.setClickable(true);

        panel.addView(buildPinnedRow(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        EditText search = newSearchField(getString(R.string.lx_search_apps));
        search.setBackground(roundedFill(theme.field, 22));
        search.setPadding(dp(20), dp(11), dp(20), dp(11));
        panel.addView(search, new LinearLayout.LayoutParams(
                compact ? ViewGroup.LayoutParams.MATCH_PARENT : dp(360),
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = dp(16);
        panel.addView(buildAppGrid(), gridLp);

        return panel;
    }

    /**
     * The app-filtering field, which both shells have and neither draws the
     * same: the drawer's is a wide pill of its own, the Start menu's sits in a
     * search row at the top of the menu. Only the chrome differs, so only the
     * chrome is left to the caller.
     */
    private EditText newSearchField(String hint) {
        EditText search = new EditText(this);
        searchField = search;
        search.setHint(hint);
        search.setHintTextColor(theme.textFaint);
        search.setTextColor(theme.text);
        search.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15));
        search.setSingleLine(true);
        // blinking caret so it is obvious typing goes here
        search.setCursorVisible(true);
        search.setOnClickListener(v -> search.requestFocus());
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { filter(s.toString()); }
        });
        return search;
    }

    // ── Windows 11: the Start menu ──

    /**
     * Tiles per row of the pinned grid. Windows 11 pins six across; a
     * phone-width display cannot show six icons and their labels, so compact
     * drops to four.
     */
    private static final int START_COLS = 6;
    private static final int START_COLS_COMPACT = 4;
    /** Rows of pinned tiles, as Windows 11 lays them out. */
    private static final int START_ROWS = 2;

    /**
     * The Start menu: a search row, a page of pinned tiles with Recommended
     * under it, and an account strip carrying the power button.
     *
     * A panel rather than a window of its own, so it lives in the same overlay
     * the DeX drawer does and inherits everything that window already knows how
     * to do — Esc to close, and a hold on any tile turning into a drag onto the
     * desktop grid.
     */
    private LinearLayout buildStartPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(theme.surface(theme.panel(), dp(theme.radius(12))));
        int pad = dp(compact ? 14 : 22);
        panel.setPadding(pad, dp(compact ? 12 : 18), pad, 0);
        // Swallows the taps the window root would otherwise read as "clicked
        // the desktop, close the menu".
        panel.setClickable(true);
        // Windows floats the menu over the wallpaper; with no shadow under it
        // the panel reads as a hole cut in the desktop rather than a sheet
        // over it. Reduce quality drops it with the rest of the finish.
        if (!theme.perf) panel.setElevation(dp(20));

        panel.addView(buildStartSearch(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(4), dp(16), dp(2), dp(8));

        startHeader = new TextView(this);
        startHeader.setTextColor(theme.text);
        startHeader.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13.5f));
        startHeader.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        head.addView(startHeader, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        startAllAppsButton = new TextView(this);
        startAllAppsButton.setTextColor(theme.text);
        startAllAppsButton.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        startAllAppsButton.setPadding(dp(12), dp(7), dp(12), dp(7));
        startAllAppsButton.setBackground(tapBackground(theme.field, theme.hover, 8));
        startAllAppsButton.setOnClickListener(v -> {
            if (startListMode()) {
                // Back out of the list AND of whatever was typed to reach it,
                // or the pinned page would come back filtered by a query with
                // nowhere left to show itself.
                startAllApps = false;
                searchField.setText("");
            } else {
                startAllApps = true;
            }
            updateStartMode();
        });
        DexCursors.apply(startAllAppsButton, DexCursors.ROLE_HAND);
        head.addView(startAllAppsButton);
        panel.addView(head, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View pinnedPage = buildStartPinnedPage();
        startContent = new FrameLayout(this);
        startContent.addView(pinnedPage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        startContent.addView(buildAppGrid(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        panel.addView(startContent, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        panel.addView(buildStartFooter(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        fillStartPinned();
        updateStartMode();
        return panel;
    }

    /** The menu's search row: a magnifier and the field that filters the apps. */
    private View buildStartSearch() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(roundedFill(theme.field, 8));
        row.setPadding(dp(14), 0, dp(14), 0);

        TextView magnifier = new TextView(this);
        magnifier.setText("🔍");
        magnifier.setTextColor(theme.textFaint);
        magnifier.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
        LinearLayout.LayoutParams magLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        magLp.rightMargin = dp(10);
        row.addView(magnifier, magLp);

        EditText search = newSearchField(getString(R.string.w11_search_hint));
        search.setBackground(null);
        search.setPadding(0, dp(11), 0, dp(11));
        row.addView(search, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** The pinned tiles and Recommended, scrolling together as one page. */
    private View buildStartPinnedPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);

        startPinnedGrid = new LinearLayout(this);
        startPinnedGrid.setOrientation(LinearLayout.VERTICAL);
        page.addView(startPinnedGrid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        startRecommended = new LinearLayout(this);
        startRecommended.setOrientation(LinearLayout.VERTICAL);
        page.addView(startRecommended, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        startPinnedScroll = new ScrollView(this);
        startPinnedScroll.setVerticalScrollBarEnabled(false);
        startPinnedScroll.addView(page, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return startPinnedScroll;
    }

    /**
     * (Re)fill the pinned grid and the Recommended list.
     *
     * Run twice on a cold start, and it has to be: buildUi builds this menu
     * before loadApps has read the app list, so the first pass has only our own
     * tiles to place and the second — from loadApps — is what fills the rest of
     * the grid in. Cheap enough to repeat; ~16 views.
     */
    private void fillStartPinned() {
        if (!theme.win11 || startPinnedGrid == null) return;
        int cols = compact ? START_COLS_COMPACT : START_COLS;

        startPinnedGrid.removeAllViews();
        List<View> tiles = new ArrayList<>(systemTiles());
        for (AppEntry app : startPinnedApps(cols * START_ROWS - tiles.size())) {
            tiles.add(startAppTile(app));
        }
        LinearLayout row = null;
        for (int i = 0; i < tiles.size(); i++) {
            if (i % cols == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                startPinnedGrid.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            row.addView(tiles.get(i), new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        // Pad the last row out to the full column count: without it a half-full
        // row spreads its tiles across the whole width and they stop lining up
        // with the ones above.
        int spare = tiles.size() % cols;
        if (row != null && spare != 0) {
            for (int i = spare; i < cols; i++) {
                row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }

        startRecommended.removeAllViews();
        List<AppEntry> recent = startRecommendedApps(compact ? 3 : 6);
        // Nothing launched from this desktop yet — a heading over an empty
        // block reads as something that failed to load.
        if (recent.isEmpty()) return;
        startRecommended.addView(sectionLabel(getString(R.string.w11_recommended)));
        int recCols = compact ? 1 : 2;
        LinearLayout recRow = null;
        for (int i = 0; i < recent.size(); i++) {
            if (i % recCols == 0) {
                recRow = new LinearLayout(this);
                recRow.setOrientation(LinearLayout.HORIZONTAL);
                startRecommended.addView(recRow, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            recRow.addView(recommendedRow(recent.get(i)), new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        int recSpare = recent.size() % recCols;
        if (recRow != null && recSpare != 0) {
            for (int i = recSpare; i < recCols; i++) {
                recRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
            }
        }
        // Built after the drawer's own font pass (and again on every refill),
        // so this block asks for the chosen face itself.
        DexFonts.applyTo(this, startPinnedScroll);
    }

    /**
     * What fills the pinned grid after our own tiles: the apps on the desktop,
     * then the app list from the top to make the rows up.
     *
     * Dragging an icon onto the desktop grid is the only pinning gesture this
     * shell has, so it is what "Pinned" means here — a pinned area that ignored
     * it would be a second, invisible list to curate. Deliberately NOT the
     * recents: those are what Recommended below is made of, and a menu whose
     * two halves show the same four apps has one half.
     */
    private List<AppEntry> startPinnedApps(int max) {
        List<AppEntry> out = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        if (desktopGrid != null) {
            for (AppEntry app : desktopGrid.pinnedApps()) {
                if (out.size() >= max) return out;
                if (seen.add(app.component.flattenToString())) out.add(app);
            }
        }
        // A desktop with nothing on it yet, or room left over after it: the app
        // list from the top, so the grid is never a half-empty box.
        for (AppEntry app : allApps) {
            if (out.size() >= max) break;
            if (seen.add(app.component.flattenToString())) out.add(app);
        }
        return out;
    }

    /** Recommended: what was actually launched from here, most recent first. */
    private List<AppEntry> startRecommendedApps(int max) {
        List<AppEntry> out = new ArrayList<>();
        LinkedHashSet<String> seen = new LinkedHashSet<>();
        for (String flat : recents) {
            if (out.size() >= max) break;
            ComponentName cn = ComponentName.unflattenFromString(flat);
            if (cn == null) continue;
            AppEntry app = findByComponent(cn);
            // findByComponent falls back to the package, so two stored records
            // of a renamed launcher activity can resolve to one app.
            if (app == null || !seen.add(app.component.flattenToString())) continue;
            out.add(app);
        }
        return out;
    }

    /** A pinned app: the same tile the drawer and the desktop grid draw. */
    private LinearLayout startAppTile(AppEntry app) {
        LinearLayout tile = newIconTile(iconDp());
        ((ImageView) tile.getChildAt(0)).setImageDrawable(app.icon);
        ((TextView) tile.getChildAt(1)).setText(app.label);
        tile.setOnClickListener(v -> launch(app));
        tile.setOnLongClickListener(v -> {
            startDesktopDrag(app);
            return true;
        });
        return tile;
    }

    /** The heading over a block of the Start menu. */
    private TextView sectionLabel(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(theme.text);
        label.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13.5f));
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setPadding(dp(4), dp(16), dp(4), dp(8));
        return label;
    }

    /** One Recommended entry: icon, name, and why it is here. */
    private View recommendedRow(AppEntry app) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(7), dp(8), dp(7));
        row.setBackground(tapBackground(0x00000000, theme.hover, 8));
        row.setOnClickListener(v -> launch(app));
        row.setOnLongClickListener(v -> {
            startDesktopDrag(app);
            return true;
        });
        DexCursors.apply(row, DexCursors.ROLE_HAND);

        ImageView icon = new ImageView(this);
        icon.setImageDrawable(app.icon);
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(dp(30), dp(30));
        iconLp.rightMargin = dp(10);
        row.addView(icon, iconLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(app.label);
        name.setTextColor(theme.text);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(name);
        TextView sub = new TextView(this);
        sub.setText(getString(R.string.w11_recent));
        sub.setTextColor(theme.textFaint);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /**
     * The strip Windows keeps at the foot of the menu: who you are on the left,
     * the power button on the right.
     */
    private View buildStartFooter() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        View line = new View(this);
        line.setBackgroundColor(theme.divider);
        wrap.addView(line, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, dp(8));

        LinearLayout account = new LinearLayout(this);
        account.setOrientation(LinearLayout.HORIZONTAL);
        account.setGravity(Gravity.CENTER_VERTICAL);
        account.setPadding(dp(8), dp(6), dp(14), dp(6));
        account.setBackground(tapBackground(0x00000000, theme.hover, 8));
        account.setOnClickListener(v -> launchSettings());
        DexCursors.apply(account, DexCursors.ROLE_HAND);

        TextView avatar = new TextView(this);
        avatar.setText("👤");
        avatar.setGravity(Gravity.CENTER);
        avatar.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
        // A circle, which is the one shape an account picture has in Windows.
        avatar.setBackground(theme.surface(theme.accentSoft, dp(14)));
        LinearLayout.LayoutParams avatarLp = new LinearLayout.LayoutParams(dp(28), dp(28));
        avatarLp.rightMargin = dp(10);
        account.addView(avatar, avatarLp);

        TextView who = new TextView(this);
        // The phone IS the account here — there is no user to name — and the
        // model is what tells two of these desktops apart.
        who.setText(TextUtils.isEmpty(Build.MODEL)
                ? getString(R.string.app_name) : Build.MODEL);
        who.setTextColor(theme.text);
        who.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        who.setSingleLine(true);
        who.setEllipsize(TextUtils.TruncateAt.END);
        account.addView(who);
        row.addView(account);

        row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        ImageView power = new ImageView(this);
        power.setImageResource(android.R.drawable.ic_lock_power_off);
        power.setColorFilter(theme.textDim);
        int powerPad = dp(8);
        power.setPadding(powerPad, powerPad, powerPad, powerPad);
        power.setBackground(tapBackground(0x00000000, theme.hover, 8));
        power.setContentDescription(getString(R.string.w11_power));
        power.setOnClickListener(v -> {
            // The exit flyout hangs off the taskbar, which this menu covers —
            // so the menu closes first, exactly as Start does in Windows.
            hideDrawer();
            toggleExitPopup();
        });
        DexCursors.apply(power, DexCursors.ROLE_HAND);
        row.addView(power, new LinearLayout.LayoutParams(dp(34), dp(34)));

        wrap.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    /** True when the menu is showing its app list rather than its pinned page. */
    private boolean startListMode() {
        return startAllApps || (searchField != null && searchField.getText().length() > 0);
    }

    /**
     * Put the menu on the right page, and label its header and its one button
     * for the page it is on.
     *
     * Typing switches to the list without going through the button: a query
     * that left the menu on its pinned page would be filtering a grid the user
     * cannot see.
     */
    private void updateStartMode() {
        if (!theme.win11 || startContent == null || appGrid == null) return;
        boolean searching = searchField != null && searchField.getText().length() > 0;
        boolean list = startAllApps || searching;
        startPinnedScroll.setVisibility(list ? View.GONE : View.VISIBLE);
        appGrid.setVisibility(list ? View.VISIBLE : View.GONE);
        startHeader.setText(getString(searching ? R.string.w11_results
                : list ? R.string.w11_all_apps : R.string.w11_pinned));
        startAllAppsButton.setText(list
                ? "‹  " + getString(R.string.w11_back)
                : getString(R.string.w11_all_apps) + "  ›");
    }

    /**
     * Where the Start menu sits in its window: bottom centre, clear of the
     * taskbar, and never wider than Windows 11 draws it.
     *
     * The WINDOW still covers the whole desktop. That is what makes a click
     * beside the menu a click on the wallpaper (which closes it), and what lets
     * a drag out of the menu paint cell guides across the grid it is being
     * dropped onto — a window cropped to the menu could do neither.
     */
    private FrameLayout.LayoutParams startPanelParams() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        int available = Math.max(dp(240), size.y - topSystemInset() - bottomReserve());
        int width = compact
                ? Math.max(dp(260), size.x - dp(20))
                : Math.min(dp(620), Math.round(size.x * 0.92f));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width,
                Math.min(dp(compact ? 540 : 700), Math.round(available * 0.94f)),
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = dp(8);
        return lp;
    }

    /**
     * Drawer window root. Two jobs beyond holding the panel:
     *
     * - Back/Esc. As an overlay window the drawer is not part of the activity,
     *   so Activity.onBackPressed never fires for it.
     * - The drag out of the drawer. Once {@link #startDesktopDrag} arms it,
     *   every remaining event of the gesture is consumed here instead of
     *   reaching the app list — the pointer is placing an icon now, not
     *   scrolling. Keeping the gesture in the window that received the DOWN is
     *   also what makes the drag survive the drawer "closing".
     */
    private final class DrawerRoot extends FrameLayout {

        DrawerRoot(Context context) {
            super(context);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    if (dragApp != null) {
                        finishDesktopDrag(false);
                    } else {
                        hideDrawer();
                    }
                }
                return true;
            }
            return super.dispatchKeyEvent(event);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            drawerRawX = ev.getRawX();
            drawerRawY = ev.getRawY();
            if (dragApp == null) return super.dispatchTouchEvent(ev);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    updateDesktopDrag();
                    break;
                case MotionEvent.ACTION_UP:
                    finishDesktopDrag(true);
                    break;
                case MotionEvent.ACTION_CANCEL:
                    finishDesktopDrag(false);
                    break;
                default:
                    break;
            }
            return true;
        }

        /** Release the tile the long press left pressed, and its touch target. */
        void cancelChildTouch() {
            long now = SystemClock.uptimeMillis();
            MotionEvent cancel = MotionEvent.obtain(
                    now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0);
            super.dispatchTouchEvent(cancel);
            cancel.recycle();
        }
    }

    /**
     * Painted over the (hidden) drawer while an app is being dragged out of it:
     * faint outlines of every desktop cell, a highlight on the one under the
     * pointer, and the app icon riding the cursor. It lives in the drawer's
     * window but takes its geometry from the desktop grid in the activity
     * window — both report screen coordinates, so the highlight lands exactly
     * on the cell the drop will use.
     */
    private final class DragLayer extends View {

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rectF = new RectF();
        /** Scratch for the guide loop. */
        private final Rect cellScreen = new Rect();
        /** The cell the drop would use — kept apart from the scratch above. */
        private final Rect targetScreen = new Rect();
        private final int[] loc = new int[2];
        private Drawable ghost;
        private boolean hasCell;
        private float pointerX, pointerY;

        DragLayer(Context context) {
            super(context);
        }

        void begin(Drawable icon) {
            ghost = icon;
            hasCell = false;
        }

        void setPointer(float rawX, float rawY) {
            getLocationOnScreen(loc);
            pointerX = rawX - loc[0];
            pointerY = rawY - loc[1];
            invalidate();
        }

        void setCell(Rect screenRect) {
            targetScreen.set(screenRect);
            hasCell = true;
            invalidate();
        }

        void clearCell() {
            hasCell = false;
            invalidate();
        }

        /**
         * The one pointer in the shell whose meaning changes inside a single
         * gesture: a closed hand while the icon has somewhere to land, the
         * no-drop ring while it does not.
         *
         * An override rather than setPointerIcon because this is re-asked on
         * every mouse event, and the answer moves with the mouse. The
         * framework re-resolves the pointer for a mouse only, never for a
         * finger: a left-button drag from the computer's mouse is a mouse's
         * (openandroiddex-scrcpy/desktop-mouse.patch; stock scrcpy sends it as
         * a touch), a drag on a touchscreen is not.
         */
        @Override
        public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
            return DexCursors.icon(getContext(),
                    hasCell ? DexCursors.ROLE_GRABBING : DexCursors.ROLE_NO_DROP);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (ghost == null || desktopGrid == null) return;
            getLocationOnScreen(loc);
            float radius = dp(14);

            // cell guides — the same grid the desktop will snap to
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, dp(1)));
            paint.setColor(0x12FFFFFF);
            for (int row = 0; row < desktopGrid.rowCount(); row++) {
                for (int col = 0; col < desktopGrid.columns(); col++) {
                    desktopGrid.cellRectOnScreen(col, row, cellScreen);
                    localCell(cellScreen);
                    canvas.drawRoundRect(rectF, radius, radius, paint);
                }
            }
            if (hasCell) {
                int accent = theme.accent & 0x00FFFFFF;
                localCell(targetScreen);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(0x2E000000 | accent);
                canvas.drawRoundRect(rectF, radius, radius, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(1f, dp(1.5f)));
                paint.setColor(0xAA000000 | accent);
                canvas.drawRoundRect(rectF, radius, radius, paint);
            }

            // the icon itself, held slightly above the pointer so the cursor
            // never covers what is being placed
            int size = dp(58);
            int left = Math.round(pointerX - size / 2f);
            int top = Math.round(pointerY - size * 0.75f);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x66000000);
            rectF.set(left - dp(8), top - dp(6), left + size + dp(8), top + size + dp(10));
            canvas.drawRoundRect(rectF, radius, radius, paint);
            ghost.setBounds(left, top, left + size, top + size);
            ghost.setAlpha(235);
            ghost.draw(canvas);
            ghost.setAlpha(255);
        }

        /** Screen-space cell rect → this view's coordinates, inset like the grid. */
        private void localCell(Rect screenRect) {
            float inset = dp(5);
            rectF.set(screenRect.left - loc[0] + inset, screenRect.top - loc[1] + inset,
                    screenRect.right - loc[0] - inset, screenRect.bottom - loc[1] - inset);
        }
    }

    // ── drag from the drawer onto the desktop grid ──

    /**
     * A drawer icon was held: close the drawer's chrome and let the app ride
     * the pointer. The drawer window stays attached (invisible) because it owns
     * the in-flight gesture — removing it would cancel the drag outright — and
     * is torn down for real when the drop lands.
     */
    private void startDesktopDrag(AppEntry app) {
        if (desktopGrid == null || dragLayer == null || dragApp != null) return;
        drawer.cancelChildTouch();
        dismissPopups();
        dragApp = app;
        dragCell = null;
        drawerPanel.setVisibility(View.INVISIBLE);
        dragLayer.begin(app.icon);
        dragLayer.setVisibility(View.VISIBLE);
        // whatever was on top of the desktop, the grid is the drop target —
        // bring it up so the user can see where the icon is going
        bringDesktopForward();
        updateDesktopDrag();
    }

    private void updateDesktopDrag() {
        dragLayer.setPointer(drawerRawX, drawerRawY);
        dragCell = desktopGrid.cellAtScreen(drawerRawX, drawerRawY);
        if (dragCell == null) {
            dragLayer.clearCell();
            return;
        }
        desktopGrid.cellRectOnScreen(dragCell[0], dragCell[1], dragCellRect);
        dragLayer.setCell(dragCellRect);
    }

    /** End the drag: place the app when it was released over a cell, then close. */
    private void finishDesktopDrag(boolean commit) {
        AppEntry app = dragApp;
        int[] cell = dragCell;
        dragApp = null;
        dragCell = null;
        dragLayer.setVisibility(View.GONE);
        dragLayer.begin(null);
        // hideDrawer detaches the very window whose touch dispatch we are
        // inside — unwind out of it first. It also restores the panel, which is
        // why that is not done here: the drawer would flash back for a frame.
        handler.post(this::hideDrawer);
        if (!commit || app == null || cell == null) return;
        // the drop lands in the activity's window, so it is safe to run now —
        // and running it now is what makes the icon appear as the pointer lifts
        if (!desktopGrid.dropApp(app, cell[0], cell[1])) {
            Toast.makeText(this, getString(R.string.lx_no_room), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * The desktop's own tiles: Settings, Linux, Docker where the ABI can run
     * it, the Web viewer, and beside a computer File transfer and the phone's
     * own screen.
     *
     * These are the in-desktop tools, and they exist as tiles precisely because
     * nothing else will list them: loadApps skips our own package, so an app
     * grid built from the launcher intent never contains them.
     *
     * A list rather than a row, because both shells show these and neither
     * shows them the same way — the DeX drawer puts them in a labelled row
     * above the app list, the Windows 11 Start menu pins them into its grid.
     *
     * Some of the tiles are conditional, and for the same kind of reason: an
     * offer that cannot be honoured is worse than no offer. Docker is absent
     * where the APK ships no QEMU for the ABI, and File transfer and Phone
     * screen are absent on the phone's own screen, where the computer whose
     * drives fill the one's left pane and whose screen has the other's window
     * does not exist.
     *
     * Docker sits beside Linux rather than inside it, because it is not a guest
     * of the Ubuntu container and could never be one: it is a whole virtual
     * machine of its own (Docker.java has the kernel measurements that force
     * that). Hidden outright where the APK has no QEMU for the ABI — an offer
     * that cannot be honoured is worse than no offer. The Web viewer is never
     * hidden on a device basis: MediaProjection is on every Android this APK
     * runs on, and the one thing that can be missing (the accessibility
     * service, for control) is something the window itself says how to fix.
     */
    private List<LinearLayout> systemTiles() {
        List<LinearLayout> tiles = new ArrayList<>();

        LinearLayout settings = newIconTile(iconDp());
        settings.setOnClickListener(v -> launchSettings());
        ImageView gear = (ImageView) settings.getChildAt(0);
        gear.setImageResource(android.R.drawable.ic_menu_preferences);
        gear.setColorFilter(theme.accent);
        gear.setBackground(roundedFill(theme.accentSoft, 12));
        int gearPad = dp(9);
        gear.setPadding(gearPad, gearPad, gearPad, gearPad);
        ((TextView) settings.getChildAt(1)).setText(getString(R.string.settings_label));
        tiles.add(settings);

        // Both gated on the ABI: a 32-bit install (armeabi-v7a, see the
        // launcher's build.gradle) carries neither proot nor QEMU, and a tile
        // that can only answer "Linux setup failed: unsupported abi" is worse
        // than no tile.
        if (Linux.abiSupported()) {
            tiles.add(glyphTile("🐧", getString(R.string.ln_label),
                    v -> launchLinux(), this::showLinuxMenu));
        }
        if (Docker.abiSupported()) {
            tiles.add(glyphTile("🐳", getString(R.string.dk_label),
                    v -> launchDocker(), this::showDockerMenu));
        }
        tiles.add(glyphTile("🌐", getString(R.string.wb_label),
                v -> launchWeb(), this::showWebMenu));
        // Only where a computer made this display. The pane on the left of
        // that window IS the computer's filesystem, and there is no computer
        // when the shell is drawn on the phone's own screen — the same
        // reasoning that hides Docker where the ABI cannot run it, and the
        // same switch buildPhoneDock is built on, so the tile can never be
        // half-right. Last in the list on purpose: the four above keep their
        // order, and their positions in the Windows 11 Start grid.
        if (!onPhone()) {
            tiles.add(glyphTile("📁", getString(R.string.ft_label),
                    v -> launchFileTransfer(), this::showFileTransferMenu));
            // The computer opens this one too: a window over there, not here.
            tiles.add(glyphTile("📱", getString(R.string.lx_phone_screen),
                    v -> showPhoneScreen(), null));
        }
        return tiles;
    }

    /**
     * A system tile whose icon is a font glyph: nothing in the framework draws
     * a penguin, a whale or a globe, and the emoji is the one icon every device
     * already ships. Swapped in at index 0 so the tile keeps newIconTile's
     * child layout.
     *
     * Right-click (forwarded by scrcpy) and long-press both reach the tile's
     * menu — the one place you can do what a broken container will not let you
     * do from inside it: throw it away. Null for a tile that has nothing to
     * say beyond its click, as Settings has none.
     */
    private LinearLayout glyphTile(String glyph, String label,
                                   View.OnClickListener onClick, Consumer<View> onMenu) {
        LinearLayout tile = newIconTile(iconDp());
        tile.setOnClickListener(onClick);
        if (onMenu != null) {
            tile.setOnContextClickListener(v -> {
                onMenu.accept(v);
                return true;
            });
            tile.setOnLongClickListener(v -> {
                onMenu.accept(v);
                return true;
            });
        }

        TextView icon = new TextView(this);
        icon.setText(glyph);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(iconDp()) * 0.52f);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(roundedFill(theme.accentSoft, 12));
        tile.removeViewAt(0);
        tile.addView(icon, 0, new LinearLayout.LayoutParams(dp(iconDp()), dp(iconDp())));
        ((TextView) tile.getChildAt(1)).setText(label);
        return tile;
    }

    /** The DeX drawer's header row of system tiles, over a rule. */
    private View buildPinnedRow() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        TextView header = new TextView(this);
        header.setText(getString(R.string.lx_system_apps).toUpperCase(Locale.getDefault()));
        header.setTextColor(theme.textFaint);
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.setPadding(dp(8), 0, 0, dp(4));
        wrap.addView(header);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (LinearLayout tile : systemTiles()) {
            row.addView(tile, new LinearLayout.LayoutParams(
                    dp(iconDp() + (compact ? 20 : 58)),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        // A scroller at every width. Four tiles overrun a phone's own screen
        // once "Desktop icons" is set to large, and the six beside a computer a
        // desktop in a narrow window; the ones that would be clipped are the
        // last. Scrolling costs nothing here and clipping costs a tile.
        HorizontalScrollView rowScroll = new HorizontalScrollView(this);
        rowScroll.setHorizontalScrollBarEnabled(false);
        rowScroll.addView(row);
        wrap.addView(rowScroll);

        View divider = new View(this);
        divider.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        divLp.topMargin = dp(6);
        divLp.bottomMargin = dp(16);
        wrap.addView(divider, divLp);
        return wrap;
    }

    /**
     * Open the in-desktop Settings window, centered and freeform. Wide enough
     * for the section list and a section side by side — below ~660dp the
     * window falls back to one pane at a time, which is a worse first sight of
     * it than simply opening big.
     */
    private void launchSettings() {
        launchSettings(null);
    }

    /**
     * The desktop's right-click "Display size…": Settings, open on that card,
     * which lights up for a moment so the eye lands on it. Where Windows keeps
     * "Display settings", because that is where people look for it.
     */
    void openDisplaySize() {
        launchSettings(SettingsActivity.SEC_DISPLAY);
    }

    /** @param section the section to show, or null for wherever it was left */
    private void launchSettings(String section) {
        hideDrawer();
        dismissPopups();
        // Through a static rather than the intent: a minimised window is
        // brought back by CaptionService below and never sees an intent at all.
        if (section != null) SettingsActivity.openAt(section);
        // Settings wears our caption, so it can be minimised — and it is a
        // window with no taskbar icon to bring it back (loadApps skips our
        // own package). `am start` does not clear the hidden flag, so a restore
        // has to go to CaptionService, exactly like a taskbar icon does —
        // addressed by ACTIVITY, not package: the Linux window shares our
        // package, and a pkg-only restore could un-hide that one instead.
        if (minimisedActivities.contains(SettingsActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", SettingsActivity.class.getName()));
            return;
        }
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        // Out of the taskbar's way: at a large Display size it is a good part
        // of the display, and a window centred on all of it sat under it.
        int room = size.y - bottomReserve();
        int w = Math.min(dp(SettingsActivity.WINDOW_W_DP), size.x * 9 / 10);
        int h = Math.min(dp(SettingsActivity.WINDOW_H_DP), room * 9 / 10);
        int x = (size.x - w) / 2;
        int y = (room - h) / 2;
        Intent intent = new Intent(this, SettingsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(), new Rect(x, y, x + w, y + h));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.lx_cannot_open_settings),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Open the Linux window, centered and freeform. Sized for a usable XFCE
     * session: the container's display is created at whatever this window
     * first measures, so opening big is opening sharp.
     */
    // ── tray: performance gauge ──

    /**
     * Three live gauges in the tray — processor, memory, storage — and the way
     * into the Task Manager.
     *
     * Built from a label and a horizontal ProgressBar per metric rather than a
     * custom-drawn widget: it is the same idiom as the install bar, it inherits
     * the theme's accent, and it stays legible at every density the desktop can
     * be put into. Percentages sit IN the label because a bare bar at this size
     * reads as decoration, not as a number.
     */
    private View buildPerfGauge() {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);
        wrap.setPadding(dp(10), dp(6), dp(10), dp(6));
        // Its own surface: over the wallpaper there is no panel behind it.
        wrap.setBackground(tapBackground(theme.bar(), theme.hover, 12));
        wrap.setContentDescription(getString(R.string.tm_title));
        // v20.9: the gauge is the button for “系统加速” — a small menu with the live
        // figures, 一键加速 (ends background apps) and the Task Manager.
        wrap.setOnClickListener(v -> showBoostMenu());
        wrap.setOnLongClickListener(v -> {
            launchTaskManager();
            return true;
        });

        // Frames per second first, beside the processor: how smoothly the desktop is
        // streaming right now (SysStats.fps). It is hidden until there is a figure.
        perfLabels = new TextView[4];
        perfBars = new ProgressBar[4];
        perfFpsTop = panelTopRate();
        int[] captions = {R.string.tm_fps_short, R.string.tm_cpu_short, R.string.tm_mem_short,
                R.string.tm_disk_short};
        for (int i = 0; i < 4; i++) {
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);

            TextView label = new TextView(this);
            label.setText(getString(captions[i]));
            label.setTextColor(theme.textDim);
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(9));
            label.setGravity(Gravity.CENTER);
            // WRAP_CONTENT, not the column's default MATCH_PARENT: a column that wraps its
            // content sizes itself by its other children when one says MATCH_PARENT, so
            // every label was squeezed to its bar's 34dp, "RAM 70%" broke at the space
            // and only "RAM" showed. As wide as its widest figure from the start, so the
            // gauge does not twitch as the figures change.
            label.setMinWidth((int) Math.ceil(label.getPaint().measureText(
                    getString(captions[i]) + (i == 0 ? " 888" : " 100%"))));
            col.addView(label, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            ProgressBar bar = new ProgressBar(this, null,
                    android.R.attr.progressBarStyleHorizontal);
            bar.setMax(100);
            bar.setProgressTintList(ColorStateList.valueOf(theme.accent));
            bar.setProgressBackgroundTintList(ColorStateList.valueOf(theme.divider));
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(dp(34), dp(3));
            barLp.topMargin = dp(2);
            col.addView(bar, barLp);

            perfLabels[i] = label;
            perfBars[i] = bar;

            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            // The gap is the FPS column's own, so the gauge closes up when it hides.
            if (i == 0) colLp.rightMargin = dp(7);
            if (i > 1) colLp.leftMargin = dp(7);
            wrap.addView(col, colLp);
            if (i == 0) {
                perfFpsColumn = col;
                col.setVisibility(View.GONE);
            }
        }
        updatePerfGauge();
        return wrap;
    }

    private void updatePerfGauge() {
        if (perfLabels == null || sysStats == null) return;
        sysStats.sample();
        // -1: nothing is streaming this desktop (or the phone cannot count it yet).
        int fps = sysStats.fps;
        perfFpsColumn.setVisibility(fps < 0 ? View.GONE : View.VISIBLE);
        if (fps >= 0) {
            perfLabels[0].setText(getString(R.string.tm_fps_short) + " " + fps);
            perfBars[0].setProgress(Math.min(100, fps * 100 / Math.max(1, perfFpsTop)));
        }
        int[] values = {sysStats.cpuPercent, sysStats.memPercent, sysStats.diskPercent};
        int[] captions = {R.string.tm_cpu_short, R.string.tm_mem_short, R.string.tm_disk_short};
        for (int i = 0; i < 3; i++) {
            int v = values[i];
            // -1 is "the platform will not tell us", which must not render as 0%
            perfLabels[i + 1].setText(v < 0
                    ? getString(captions[i])
                    : getString(captions[i]) + " " + v + "%");
            perfBars[i + 1].setProgress(Math.max(v, 0));
            // Storage is the one that matters when it is nearly full, and the
            // processor when it is pegged; colour the bar rather than add chrome.
            perfBars[i + 1].setProgressTintList(ColorStateList.valueOf(
                    v >= 90 ? theme.danger : theme.accent));
        }
    }

    /** The phone panel's fastest refresh rate: the most frames a second the desktop can get. */
    private int panelTopRate() {
        int top = 60;
        try {
            android.hardware.display.DisplayManager displays =
                    getSystemService(android.hardware.display.DisplayManager.class);
            Display panel = displays == null ? null : displays.getDisplay(Display.DEFAULT_DISPLAY);
            if (panel != null) {
                for (Display.Mode mode : panel.getSupportedModes()) {
                    top = Math.max(top, Math.round(mode.getRefreshRate()));
                }
            }
        } catch (Throwable ignored) {
            // 60 is every panel's rate
        }
        return top;
    }

    private void launchTaskManager() {
        dismissPopups();
        if (minimisedActivities.contains(TaskManagerActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", TaskManagerActivity.class.getName()));
            return;
        }
        Intent intent = new Intent(this, TaskManagerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(),
                desktopWindowRect(TaskManagerActivity.class, dp(720), dp(560)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.tm_cannot_open), Toast.LENGTH_SHORT).show();
        }
    }

    // ── v20.9: 系统加速 — the performance gauge, top right, is a button ─────

    /** The gauge's menu (a popup) and whether a boost is in flight. */
    private PopupWindow boostPopup;
    private boolean boostRunning;

    /**
     * The gauge's menu: what the phone is doing right now, 一键加速 (the daemon
     * has ActivityManager end every background process — the same am kill-all a
     * phone manager's boost does) and the Task Manager, which used to be the
     * gauge's only click target.
     */
    private void showBoostMenu() {
        if (sysStats == null) sysStats = new SysStats(this);
        sysStats.sample();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(8));
        panel.setMinimumWidth(dp(250));

        TextView title = new TextView(this);
        title.setText("\u26a1 " + getString(R.string.boost_title));
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        panel.addView(title);

        TextView sub = new TextView(this);
        sub.setText(boostFigures());
        sub.setTextColor(theme.textDim);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(3);
        subLp.bottomMargin = dp(10);
        panel.addView(sub, subLp);

        panel.addView(boostRow("\ud83d\ude80", getString(R.string.boost_now),
                getString(R.string.boost_now_desc), this::runBoost));
        panel.addView(boostRow("\ud83d\udccb", getString(R.string.tm_title),
                getString(R.string.boost_tasks_desc), () -> {
                    dismissPopups();
                    launchTaskManager();
                }));

        dismissPopups();
        boostPopup = makePopup(panel);
        if (perfGaugeView != null) {
            boostPopup.showAsDropDown(perfGaugeView, 0, dp(6), Gravity.END);
        }
    }

    /** "CPU 45%  ·  内存 56%  ·  存储 11%" — the same readings the gauge shows. */
    private String boostFigures() {
        StringBuilder b = new StringBuilder();
        b.append(getString(R.string.tm_cpu_short)).append(' ')
                .append(sysStats.cpuPercent < 0 ? "—" : sysStats.cpuPercent + "%");
        b.append("  ·  ").append(getString(R.string.tm_mem_short)).append(' ')
                .append(sysStats.memPercent).append('%');
        b.append("  ·  ").append(getString(R.string.tm_disk_short)).append(' ')
                .append(sysStats.diskPercent).append('%');
        return b.toString();
    }

    /** One row of the boost menu: a glyph, a label over a dim description, the row a tap. */
    private View boostRow(String glyph, String label, String desc, Runnable tap) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(8), dp(10), dp(8));
        row.setBackground(tapBackground(0x00000000, theme.hover, 10));
        row.setOnClickListener(v -> tap.run());

        TextView icon = new TextView(this);
        icon.setText(glyph);
        icon.setGravity(Gravity.CENTER);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(18));
        row.addView(icon, new LinearLayout.LayoutParams(dp(30), dp(30)));

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(theme.text);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
        text.addView(name);
        TextView note = new TextView(this);
        note.setText(desc);
        note.setTextColor(theme.textDim);
        note.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        text.addView(note);
        row.addView(text, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        return row;
    }

    /** 一键加速: the daemon has ActivityManager end every background process. */
    private void runBoost() {
        if (boostRunning) return;
        boostRunning = true;
        dismissPopups();
        if (sysStats == null) sysStats = new SysStats(this);
        sysStats.sample();
        final long beforeUsed = sysStats.memUsedBytes;
        Toast.makeText(this, getString(R.string.boost_running), Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = false;
            try {
                ok = new WmClient().boost();
            } catch (Throwable ignored) {
            }
            // The daemon answers before am has even started; give ActivityManager the
            // moment it needs to reap the processes before reading memory again.
            try {
                Thread.sleep(1500L);
            } catch (InterruptedException ignored) {
            }
            final boolean okFinal = ok;
            handler.post(() -> {
                boostRunning = false;
                if (sysStats == null) return;
                sysStats.sample();
                updatePerfGauge();
                long freed = Math.max(0L, beforeUsed - sysStats.memUsedBytes);
                Toast.makeText(LauncherActivity.this, !okFinal
                                ? getString(R.string.boost_failed)
                                : freed >= 32L * 1024L * 1024L
                                        ? getString(R.string.boost_done, SysStats.bytes(freed))
                                        : getString(R.string.boost_none),
                        Toast.LENGTH_SHORT).show();
            });
        }, "oad-boost").start();
    }

    /** Right-click / long-press on the Linux tile. */
    private void showLinuxMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, getString(R.string.ln_label));
        menu.getMenu().add(0, 2, 1, getString(R.string.ln_shared));
        // Offered only while the grant is missing, because it is the one thing
        // that makes files OTHER Android apps put in the folder show up inside
        // Linux. Nothing here needs it — see Linux.hasAllFiles().
        if (!Linux.hasAllFiles()) {
            menu.getMenu().add(0, 3, 2, getString(R.string.ln_shared_grant));
        }
        // The way back to the install chooser. Without it that screen is a
        // one-way door: it is shown once, before the first container exists,
        // and someone who unticked VS Code to save the download would have no
        // route to it short of deleting the whole container and starting
        // again. Offered even before there is a container — the screen is the
        // first thing an install goes through anyway — but not while Linux is
        // uninstalled, where provisioning is deliberately inert and the button
        // would lead nowhere.
        if (!Linux.isUninstalled(this)) {
            menu.getMenu().add(0, 6, 3, getString(R.string.ln_apps_menu));
        }
        // SSH into this Linux from a computer elsewhere. Offered whether or not
        // a container exists yet: the window says what is missing and how to
        // get it, which is more use than an entry that appears later.
        if (LinuxRemote.available(this)) {
            menu.getMenu().add(0, 7, 3, getString(R.string.ln_remote_menu));
        }
        // The same Settings page LinuxOnDroid has: Start Linux with the
        // phone, and Use the GPU, which used to be a tick in this menu. The
        // GPU switch shows on every phone there, greyed with the reason where
        // there is no GPU we drive.
        menu.getMenu().add(0, 9, 3, getString(R.string.ln_settings_menu));
        menu.getMenu().add(0, 4, 4, getString(R.string.ln_reinstall));
        // Only while there is something to remove. Offering "Uninstall" over a
        // container that is already gone is an action that would do nothing,
        // and it is the entry that reads most like it should.
        if (Linux.isInstalled(this)) {
            menu.getMenu().add(0, 5, 5, getString(R.string.ln_uninstall));
        }
        // One explicit id per branch and NO trailing else. The else used to be
        // the reinstall, so any item added after it would have dropped the user
        // straight into a container wipe.
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                launchLinux();
            } else if (id == 2) {
                openSharedFolder();
            } else if (id == 3) {
                requestAllFilesAccess();
            } else if (id == 4) {
                confirmLinuxReinstall();
            } else if (id == 5) {
                confirmLinuxUninstall();
            } else if (id == 6) {
                chooseLinuxApps();
            } else if (id == 7) {
                openLinuxRemote();
            } else if (id == 9) {
                openLinuxSettings();
            }
            return true;
        });
        menu.show();
    }

    /** Linux settings, freeform on this display like the Remote access window. */
    private void openLinuxSettings() {
        hideDrawer();
        dismissPopups();
        if (minimisedActivities.contains(LinuxSettingsActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", LinuxSettingsActivity.class.getName()));
            return;
        }
        Intent intent = new Intent(this, LinuxSettingsActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(),
                desktopWindowRect(LinuxSettingsActivity.class, dp(520), dp(640)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            DexLog.warn("linux", "cannot open the Linux settings window", e);
            Toast.makeText(this, getString(R.string.ln_cannot_open), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * The Remote access window, freeform on this display like the Linux one.
     * Its own task and affinity, so it opens beside a live Linux window rather
     * than replacing what that window shows.
     */
    private void openLinuxRemote() {
        hideDrawer();
        dismissPopups();
        if (minimisedActivities.contains(LinuxRemoteActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", LinuxRemoteActivity.class.getName()));
            return;
        }
        Intent intent = new Intent(this, LinuxRemoteActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(),
                desktopWindowRect(LinuxRemoteActivity.class, dp(560), dp(720)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            DexLog.warn("remote", "cannot open the Remote access window", e);
            Toast.makeText(this, getString(R.string.ln_cannot_open), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Reopen the install chooser — which apps go into the container.
     *
     * The screen itself lives in the Linux window, because that is where the
     * install it drives is narrated and because a second copy of it in a dialog
     * out here would be a second copy to keep true. So this is a start with one
     * extra on it; LinuxActivity is singleTask, so an open window takes it
     * through onNewIntent rather than growing a second one.
     *
     * The restore comes first for the same reason it does in launchLinux: a
     * minimised window is not on any display, and starting it without asking
     * CaptionService to bring it back leaves the chooser on a window nobody can
     * see.
     */
    private void chooseLinuxApps() {
        hideDrawer();
        dismissPopups();
        if (minimisedActivities.contains(LinuxActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", LinuxActivity.class.getName()));
        }
        Intent intent = new Intent(this, LinuxActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(LinuxActivity.EXTRA_CHOOSE_APPS, true);
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(),
                desktopWindowRect(LinuxActivity.class, dp(1100), dp(750)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            DexLog.warn("linux", "cannot open the app chooser", e);
            Toast.makeText(this, getString(R.string.ln_cannot_open), Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * The shared folder, in an Android file manager, as a freeform window on
     * this display like everything else the desktop launches. Which file
     * manager, and why it is chosen rather than left to the system, is
     * {@link Linux#sharedFolderIntent}'s business; placing the window is ours.
     */
    private void openSharedFolder() {
        dismissPopups();
        java.io.File dir = Linux.sharedDir();
        // A top-level folder on shared storage cannot be created without the
        // all-files grant, so a failure here has exactly one likely cause and
        // exactly one useful next step. Offering the grant beats opening a file
        // manager onto a folder that is not there.
        if (!Linux.ensureSharedDir() && !Linux.hasAllFiles()) {
            requestAllFilesAccess();
            return;
        }
        Intent intent = Linux.sharedFolderIntent(this);
        if (intent != null) {
            ActivityOptions opts = shapeForDesktop(
                    ActivityOptions.makeBasic(), desktopWindowRect(dp(900), dp(640)));
            try {
                startActivity(intent, opts.toBundle());
                return;
            } catch (Exception e) {
                DexLog.warn("linux", "file manager refused the shared folder", e);
            }
        }
        // Nothing would open it — say where it is, which is still actionable.
        Toast.makeText(this, getString(R.string.ln_shared_where, dir.getAbsolutePath()),
                Toast.LENGTH_LONG).show();
    }

    /**
     * Ask before sending the user to the OS "All files access" screen.
     *
     * The dialog, and the reason it has to be there at all, live in
     * {@link WebFiles#requestAllFiles} — the File transfer window offers the
     * same grant, and a second copy of that invariant is a second place to
     * forget it. What stays here is the part only the desktop can do: shaping
     * the OS screen into a freeform rect on this display.
     */
    private void requestAllFilesAccess() {
        dismissPopups();
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(), desktopWindowRect(dp(820), dp(620)));
        WebFiles.requestAllFiles(this, opts.toBundle());
    }

    /**
     * Wipe the container and install it again from nothing.
     *
     * The one repair that has to live OUT here rather than in the Linux window:
     * the cases that need it — a half-finished install, a guest someone broke
     * from the inside, a rootfs that will not start — are exactly the ones
     * where that window never gets far enough to offer anything.
     */
    private void confirmLinuxReinstall() {
        dismissPopups();
        new android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.ln_reinstall))
                .setMessage(getString(R.string.ln_reinstall_body))
                .setNegativeButton(getString(R.string.st_cancel), null)
                .setPositiveButton(getString(R.string.ln_reinstall_go), (d, w) -> {
                    LinuxService.reset(this);
                    Toast.makeText(this, getString(R.string.ln_reinstall_started),
                            Toast.LENGTH_LONG).show();
                })
                .show();
    }

    /**
     * Remove the container and leave it removed.
     *
     * Deliberately NOT a variant of Reinstall. That one wipes and immediately
     * downloads again, which is the right answer for a broken container and
     * the wrong one for someone who wants the ~1.5 GB back. Because the
     * desktop provisions on every launch, "removed" has to be a state we
     * remember (Linux's uninstall marker) or the next start would quietly
     * undo it — opening Linux is what deliberately reverses it.
     */
    private void confirmLinuxUninstall() {
        dismissPopups();
        new android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.ln_uninstall))
                .setMessage(getString(R.string.ln_uninstall_body))
                .setNegativeButton(getString(R.string.st_cancel), null)
                .setPositiveButton(getString(R.string.ln_uninstall_go), (d, w) -> {
                    LinuxService.uninstall(this);
                    // Started, not done: the wipe waits its turn on the
                    // service's queue, and an install has to stop first.
                    Toast.makeText(this, getString(R.string.ln_uninstall_started),
                            Toast.LENGTH_LONG).show();
                })
                .show();
    }

    private void launchLinux() {
        hideDrawer();
        dismissPopups();
        // Opening Linux is the way back from an uninstall, and the only one:
        // clearing the marker here — on an explicit request for Linux, never
        // on the desktop's own provision-on-launch — is what keeps "uninstall"
        // meaning uninstalled while still leaving the tile working.
        Linux.setUninstalled(this, false);
        // Same restore dance as Settings above: our own package has no
        // taskbar icon, so a minimised window can only come back through
        // CaptionService — and it must name THIS activity, or a minimised
        // Settings window would be restored in its place.
        if (minimisedActivities.contains(LinuxActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", LinuxActivity.class.getName()));
            return;
        }
        Intent intent = new Intent(this, LinuxActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(),
                desktopWindowRect(LinuxActivity.class, dp(1100), dp(750)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.ln_cannot_open),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** Right-click / long-press on the Docker tile. */
    private void showDockerMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, getString(R.string.dk_label));
        menu.getMenu().add(0, 2, 1, getString(R.string.dk_reinstall));
        // One explicit id per branch and no trailing else, for the reason
        // spelled out on showLinuxMenu: an else that lands on the destructive
        // item turns every future addition into a wipe.
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                launchDocker();
            } else if (id == 2) {
                confirmDockerReset();
            }
            return true;
        });
        menu.show();
    }

    /**
     * Throw the Docker machine away and build it again.
     *
     * Out here rather than in the Docker window for the same reason the Linux
     * reinstall is: the states that need it — a half-finished install, a guest
     * someone broke from the inside, a disk that will not boot — are exactly
     * the ones where that window never gets far enough to offer anything.
     */
    private void confirmDockerReset() {
        dismissPopups();
        new android.app.AlertDialog.Builder(this)
                .setTitle(getString(R.string.dk_reinstall))
                .setMessage(getString(R.string.dk_reinstall_body))
                .setNegativeButton(getString(R.string.st_cancel), null)
                .setPositiveButton(getString(R.string.dk_reinstall_go), (d, w) -> {
                    DockerService.reset(this);
                    Toast.makeText(this, getString(R.string.dk_reinstall_started),
                            Toast.LENGTH_LONG).show();
                })
                .show();
    }

    /**
     * Open the Docker window, centered and freeform.
     *
     * Deliberately does NOT provision on the way in. The window itself asks
     * for that once it is on screen, so the ~40 MB of Alpine and the virtual
     * disk are only fetched by someone who is looking at the progress bar for
     * them — unlike Linux, which the desktop pre-provisions because its window
     * is useless until the whole distro is there.
     */
    private void launchDocker() {
        hideDrawer();
        dismissPopups();
        // Same restore dance as Settings and Linux: our own package has no
        // taskbar icon, so a minimised window can only come back through
        // CaptionService — and it must name THIS activity.
        if (minimisedActivities.contains(DockerActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", DockerActivity.class.getName()));
            return;
        }
        Intent intent = new Intent(this, DockerActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(ActivityOptions.makeBasic(),
                desktopWindowRect(DockerActivity.class, dp(900), dp(640)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.dk_cannot_open),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** Right-click / long-press on the File transfer tile. */
    private void showFileTransferMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, getString(R.string.ft_label));
        menu.getMenu().add(0, 2, 1, getString(R.string.ft_menu_downloads));
        // Only offered when it would do something. The desktop connect already
        // appop-grants this, so the row is normally absent.
        if (!WebFiles.hasAllFiles()) {
            menu.getMenu().add(0, 3, 2, getString(R.string.ft_menu_grant));
        }
        // One explicit id per branch and no trailing else, for the reason
        // spelled out on showLinuxMenu.
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                launchFileTransfer();
            } else if (id == 2) {
                openDownloadsFolder();
            } else if (id == 3) {
                requestAllFilesAccess();
            }
            return true;
        });
        menu.show();
    }

    /**
     * Open the File transfer window, centered and freeform.
     *
     * Wider than the other windows because it is the only one with two
     * independent file panes side by side: below roughly 660dp of pane the
     * layout stacks them vertically, which is the right answer on a narrow
     * display and the wrong first sight of the feature on a desktop.
     */
    private void launchFileTransfer() {
        hideDrawer();
        dismissPopups();
        // Same restore dance as Settings, Linux, Docker and the Web viewer:
        // our own package has no taskbar icon, so a minimised window can only
        // come back through CaptionService — and it must name THIS activity.
        if (minimisedActivities.contains(FileTransferActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", FileTransferActivity.class.getName()));
            return;
        }
        Intent intent = new Intent(this, FileTransferActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(ActivityOptions.makeBasic(),
                desktopWindowRect(FileTransferActivity.class, dp(1040), dp(700)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.ft_cannot_open),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * The phone's own screen, in a window of its own on the computer beside
     * this desktop.
     *
     * The computer's to open, so it is asked the way it is asked for everything
     * else it does for this desktop. One window: with it open already, that one
     * comes to the front.
     */
    private void showPhoneScreen() {
        hideDrawer();
        dismissPopups();
        if (!pcAlive()) {
            Toast.makeText(this, getString(R.string.ft_host_unreachable),
                    Toast.LENGTH_LONG).show();
            return;
        }
        RequestProvider.enqueue("screen", "open");
        // The window takes a second or two, and nothing on this desktop shows
        // that it is on its way.
        Toast.makeText(this, getString(R.string.lw_opening, getString(R.string.lx_phone_screen)),
                Toast.LENGTH_SHORT).show();
    }

    /**
     * Show the phone's Downloads folder.
     *
     * The tile menu's shortcut to "where the last drag-and-drop landed": that
     * folder is {@link TransferHud}'s subject and the Web viewer's upload
     * target, so it is the one place on the phone the desktop keeps putting
     * things.
     *
     * ACTION_VIEW_DOWNLOADS and not a document URI for that folder. The first
     * shape this was written in built
     * {@code content://…externalstorage.documents/root/primary} and paired it
     * with MIME_TYPE_DIR — a ROOT uri with a DOCUMENT type, which lands at the
     * top of internal storage rather than in Downloads, under a menu item that
     * promises Downloads. DownloadManager's own action names the folder
     * directly and needs no URI permission we cannot grant.
     *
     * A concrete component, for the reason TransferHud spells out at the same
     * intent: more than one app answers this on a Samsung phone, and the
     * chooser — launched into a freeform window on a secondary display — opens
     * and closes again without ever showing the folder.
     */
    private void openDownloadsFolder() {
        dismissPopups();
        Intent intent = new Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            ComponentName target = null;
            for (ResolveInfo ri : getPackageManager().queryIntentActivities(intent, 0)) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if ("android".equals(pkg)) continue;
                target = new ComponentName(pkg, ri.activityInfo.name);
                break;
            }
            if (target != null) intent.setComponent(target);
        } catch (Exception e) {
            DexLog.warn("files", "cannot resolve a handler for Downloads", e);
        }
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(), desktopWindowRect(dp(900), dp(640)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.lx_tx_cannot_open_folder),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** Right-click / long-press on the Web viewer tile. */
    private void showWebMenu(View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add(0, 1, 0, getString(R.string.wb_label));
        boolean running = WebService.isRunning();
        menu.getMenu().add(0, 2, 1, getString(running ? R.string.wb_stop : R.string.wb_start));
        // One explicit id per branch and no trailing else, for the reason
        // spelled out on showLinuxMenu.
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == 1) {
                launchWeb();
            } else if (id == 2) {
                if (WebService.isRunning()) {
                    WebService.stop(this);
                } else {
                    WebService.start(this);
                }
            }
            return true;
        });
        menu.show();
    }

    /**
     * Open the Web viewer window, centered and freeform.
     *
     * Deliberately does NOT start serving on the way in. Handing a phone's
     * screen to the network has to be an explicit press, on a window that has
     * already said what the access code is and who can reach it.
     */
    private void launchWeb() {
        hideDrawer();
        dismissPopups();
        // Same restore dance as Settings, Linux and Docker: our own package
        // has no taskbar icon, so a minimised window can only come back
        // through CaptionService — and it must name THIS activity.
        if (minimisedActivities.contains(WebActivity.class.getName())) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", getPackageName())
                    .putExtra("activity", WebActivity.class.getName()));
            return;
        }
        Intent intent = new Intent(this, WebActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        ActivityOptions opts = shapeForDesktop(
                ActivityOptions.makeBasic(),
                desktopWindowRect(WebActivity.class, dp(760), dp(720)));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.wb_cannot_open), Toast.LENGTH_SHORT).show();
        }
    }

    /** Small square nav button (back / home / recents). */
    private TextView navButton(String glyph, String description, View.OnClickListener onClick) {
        TextView btn = new TextView(this);
        btn.setText(glyph);
        btn.setContentDescription(description);
        btn.setTextColor(theme.textDim);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15));
        btn.setGravity(Gravity.CENTER);
        btn.setBackground(tapBackground(0x00000000, theme.hover, 10));
        btn.setOnClickListener(onClick);
        return btn;
    }

    /**
     * Taskbar. On a desktop-width display the three clusters anchor
     * independently in a FrameLayout — nav keys left, apps + open apps truly
     * centered, clock/date right.
     *
     * That arrangement cannot hold on the phone's own screen. At ~410dp the
     * tray alone is half the width and the centered cluster is drawn straight
     * over it, because a FrameLayout has no opinion about overlap. Compact
     * therefore lays the same three clusters out in a ROW, where overlap is not
     * expressible, and gives the middle one all the slack — so the open-apps
     * strip is what shrinks and scrolls, and the tray keeps its full width.
     */
    /**
     * v20.28: wide-screen taskbar container — left cluster at the edge, tray at the
     * right edge, and the Apps/open-apps cluster in between. The cluster stays centred
     * while it fits and slides LEFT (and scrolls its strip) once the open apps would
     * otherwise run into the tray — the Windows-11-style behaviour, no more overlapping
     * icons when many windows are open.
     */
    private static final class TaskbarBar extends FrameLayout {
        View left, center, tray;
        int gap;

        TaskbarBar(Context c, int gap) {
            super(c);
            this.gap = gap;
            setWillNotDraw(true);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            int h = MeasureSpec.getSize(hSpec);
            int leftW = 0, trayW = 0;
            if (left != null) {
                left.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
                leftW = left.getMeasuredWidth();
            }
            if (tray != null) {
                tray.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
                trayW = tray.getMeasuredWidth();
            }
            int avail = Math.max(1, w - leftW - trayW - 2 * gap);
            if (center != null) {
                center.measure(MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
            }
            setMeasuredDimension(w, h);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r - l, h = b - t;
            if (left != null) {
                int lh = left.getMeasuredHeight();
                int ly = Math.max(0, (h - lh) / 2);
                left.layout(0, ly, left.getMeasuredWidth(), ly + lh);
            }
            if (tray != null) {
                int tw = tray.getMeasuredWidth();
                int th = tray.getMeasuredHeight();
                int ty = Math.max(0, (h - th) / 2);
                tray.layout(w - tw, ty, w, ty + th);
            }
            if (center != null) {
                int cw = center.getMeasuredWidth();
                int ch = center.getMeasuredHeight();
                int leftW = left == null ? 0 : left.getMeasuredWidth();
                int trayW = tray == null ? 0 : tray.getMeasuredWidth();
                int spanLeft = leftW + gap;
                int spanRight = w - trayW - gap;
                int span = Math.max(0, spanRight - spanLeft);
                int want = (w - cw) / 2;                 // true screen-centred when it fits
                int maxX = Math.max(spanLeft, spanRight - cw);
                int x = cw >= span ? spanLeft : Math.max(spanLeft, Math.min(want, maxX));
                int y = Math.max(0, (h - ch) / 2);
                center.layout(x, y, x + cw, y + ch);
            }
        }
    }

    /** v20.28: a HorizontalScrollView that never measures wider than its AT_MOST spec. */
    private static final class TaskbarScrollView extends HorizontalScrollView {
        TaskbarScrollView(Context c) {
            super(c);
            setHorizontalScrollBarEnabled(false);
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            super.onMeasure(wSpec, hSpec);
            int mode = MeasureSpec.getMode(wSpec);
            int max = MeasureSpec.getSize(wSpec);
            if (mode != MeasureSpec.UNSPECIFIED && getMeasuredWidth() > max) {
                setMeasuredDimension(max, getMeasuredHeight());
            }
        }
    }

    private View buildTaskbar() {
        if (onPhone()) return buildPhoneDock();
        if (taskbarVertical) return buildVerticalTaskbar();
        View nav = theme.win11 ? buildWin11NavCluster() : buildNavCluster();
        View apps = theme.win11 ? buildWin11Cluster() : buildAppsCluster();
        View tray = buildTrayCluster();
        View grip = buildTaskbarGrip(false);

        ViewGroup bar;
        if (barCompact) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBaselineAligned(false);
            row.addView(grip, new LinearLayout.LayoutParams(dp(20),
                    ViewGroup.LayoutParams.MATCH_PARENT));
            // v20.20: drawer button at the leading edge — tucks the bar into the left edge.
            row.addView(buildTaskbarCollapseButton(), new LinearLayout.LayoutParams(dp(24),
                    ViewGroup.LayoutParams.MATCH_PARENT));
            row.addView(nav, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            // the one elastic cluster — the open-apps strip inside it scrolls
            row.addView(apps, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            row.addView(tray, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            bar = row;
        } else {
            // v20.28: bounded middle cluster — centred when it fits, slides left and scrolls
            // instead of overlapping the tray when many windows/apps are open.
            TaskbarBar frame = new TaskbarBar(this, dp(8));
            LinearLayout left = new LinearLayout(this);
            left.setOrientation(LinearLayout.HORIZONTAL);
            left.setGravity(Gravity.CENTER_VERTICAL);
            left.addView(grip, new LinearLayout.LayoutParams(dp(20),
                    ViewGroup.LayoutParams.MATCH_PARENT));
            // v20.20: drawer button at the leading edge — tucks the bar into the left edge.
            left.addView(buildTaskbarCollapseButton(), new LinearLayout.LayoutParams(dp(28),
                    ViewGroup.LayoutParams.MATCH_PARENT));
            left.addView(nav, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
            frame.left = left;
            frame.center = apps;
            frame.tray = tray;
            frame.addView(left, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
            frame.addView(apps, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
            frame.addView(tray, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
            bar = frame;
        }

        bar.setBackground(theme.surface(theme.bar(), 0f));
        // The taskbar is the one elevated surface that is on screen the whole
        // session, so its shadow is the one that keeps costing — every other
        // elevation in the shell belongs to something transient (a menu, a
        // dragged icon). Reduce quality drops it and leaves the rest alone.
        bar.setElevation(theme.perf ? 0f : dp(8));
        attachTaskbarDrag(bar);

        updateClock();
        return bar;
    }

    // ── v20.20: taskbar drawer — tuck into the left edge, pull back from wmd's › handle ──

    /** The small drawer button at the taskbar's leading edge: slides the bar out to its dock edge. */
    private View buildTaskbarCollapseButton() {
        boolean right = taskbarEdge == DexPrefs.EDGE_RIGHT;
        TextView b = new TextView(this);
        b.setText(right ? "›" : "‹");
        b.setTextColor(theme.textDim);
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 17 : 19));
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setPadding(0, 0, 0, 0);
        b.setBackground(tapBackground(0x00000000, theme.hover, 8));
        b.setContentDescription(right ? "收起任务栏（向右贴边）" : "收起任务栏（向左贴边）");
        b.setOnClickListener(v -> collapseTaskbar());
        return b;
    }

    /** Slide the bar out to the left, then persist the collapsed state (wmd frees the strip). */
    private void collapseTaskbar() {
        animateTaskbarIn = true;
        Runnable done = () -> {
            DexPrefs.put(this, DexPrefs.KEY_TASKBAR_COLLAPSED, true);
            applyCaptionBarPref();
        };
        if (taskbarView != null && taskbarView.getWidth() > 0
                && taskbarView.getParent() instanceof ViewGroup) {
            float out = taskbarEdge == DexPrefs.EDGE_RIGHT
                    ? taskbarView.getWidth() : -taskbarView.getWidth();
            taskbarView.animate()
                    .translationX(out)
                    .setDuration(200)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .withEndAction(done)
                    .start();
        } else {
            done.run();
        }
    }

    /** wmd's left-edge reveal handle was tapped (or Settings cleared it): pull the bar back. */
    private void expandTaskbar() {
        animateTaskbarIn = true;
        DexPrefs.put(this, DexPrefs.KEY_TASKBAR_COLLAPSED, false);
        applyCaptionBarPref();
    }

    /** v20.20: wmd's TaskbarRevealView queued TASKBAR_EXPAND (CaptionService calls this on main). */
    static void expandTaskbarFromWmd() {
        LauncherActivity d = liveDesktop();
        if (d == null) return;
        d.runOnUiThread(d::expandTaskbar);
    }

    /** Play the 200ms drawer slide-in after a rebuild brought the taskbar back. */
    private void maybeAnimateTaskbarIn() {
        if (!animateTaskbarIn) return;
        animateTaskbarIn = false;
        if (taskbarView == null || !(taskbarView.getParent() instanceof ViewGroup)) return;
        taskbarView.post(() -> {
            int w = taskbarView.getWidth();
            if (w <= 0) return;
            taskbarView.setTranslationX(taskbarEdge == DexPrefs.EDGE_RIGHT ? w : -w);
            taskbarView.animate().translationX(0f)
                    .setDuration(200)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
        });
    }

    // ── Movable taskbar (v10): gripping / dragging to any screen edge ────────

    /** Small grip at the leading edge of the desktop taskbar. */
    private View buildTaskbarGrip(boolean vertical) {
        TextView grip = new TextView(this);
        grip.setText(vertical ? "⋯" : "⋮");
        grip.setTextColor(theme.textFaint);
        grip.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        grip.setGravity(Gravity.CENTER);
        grip.setPadding(0, 0, 0, 0);
        grip.setContentDescription("拖动任务栏到屏幕其他边缘");
        grip.setBackground(tapBackground(0x00000000, theme.hover, 8));
        attachTaskbarDrag(grip, true);
        return grip;
    }

    /** v20: motion event from wmd's taskbar touch shield (already in taskbar-view coordinates). */
    private void onShieldEvent(char kind, float x, float y, int buttons) {
        View bar = taskbarView;
        if (bar == null || bar.getWindowToken() == null) return;
        int[] sloc = new int[2];
        bar.getLocationOnScreen(sloc);
        DexLog.step("shield", "ev " + kind + " " + x + "," + y + " buttons="
                + Integer.toHexString(buttons) + " bar=" + bar.getWidth()
                + "x" + bar.getHeight() + " at " + sloc[0] + "," + sloc[1]);
        long now = SystemClock.uptimeMillis();
        if (kind == 'D') {
            shieldDownTime = now;
            shieldButtons = buttons;
            boolean primary = (buttons & MotionEvent.BUTTON_PRIMARY) != 0;
            boolean nonPrimary = buttons != 0 && !primary;
            shieldTouchActive = !nonPrimary;
            shieldContextClick = nonPrimary
                    && (buttons & MotionEvent.BUTTON_SECONDARY) != 0;
            if (!shieldTouchActive) {
                // Right/middle/side button: never let it fall through as a finger
                // tap (which used to activate a taskbar button or launch a tile).
                if (shieldContextClick) {
                    DexLog.step("shield", "secondary click deferred to UP");
                }
                return;
            }
        } else if (kind == 'M') {
            if (!shieldTouchActive) return;
        } else if (kind == 'U') {
            if (shieldContextClick) {
                shieldContextClick = false;
                shieldTouchActive = false;
                shieldButtons = 0;
                shieldDownTime = 0;
                boolean shown;
                taskbarMenuAsWindow = true;
                try {
                    shown = performTaskbarContextClick(bar, x, y);
                } finally {
                    taskbarMenuAsWindow = false;
                }
                DexLog.step("shield", "context click at " + x + "," + y + " -> " + shown);
                return;
            }
            if (!shieldTouchActive) {
                shieldButtons = 0;
                shieldDownTime = 0;
                return;
            }
            shieldTouchActive = false;
            shieldButtons = 0;
        } else { // C
            boolean wasTouch = shieldTouchActive;
            shieldTouchActive = false;
            shieldContextClick = false;
            shieldButtons = 0;
            shieldDownTime = 0;
            if (!wasTouch) return;
        }
        int action;
        switch (kind) {
            case 'D': action = MotionEvent.ACTION_DOWN; break;
            case 'M': action = MotionEvent.ACTION_MOVE; break;
            case 'U': action = MotionEvent.ACTION_UP; break;
            default: action = MotionEvent.ACTION_CANCEL; break;
        }
        long down = shieldDownTime != 0 ? shieldDownTime : now;
        MotionEvent ev = MotionEvent.obtain(down, now, action, x, y, 0);
        try {
            bar.dispatchTouchEvent(ev);
        } catch (Throwable ignored) {
        } finally {
            ev.recycle();
            if (kind == 'U' || kind == 'C') shieldDownTime = 0;
        }
    }

    /**
     * Deliver a right-click on the taskbar to the tile/view under (x, y). The
     * taskbar tiles open their app menu through setOnContextClickListener; some
     * of our own windows only register the same menu on long-click. The deepest
     * matching child wins, exactly as a normal touch would hit it.
     */
    private boolean performTaskbarContextClick(View root, float x, float y) {
        if (root == null || root.getVisibility() != View.VISIBLE) return false;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            float px = x + g.getScrollX();
            float py = y + g.getScrollY();
            for (int i = g.getChildCount() - 1; i >= 0; i--) {
                View c = g.getChildAt(i);
                if (c.getVisibility() != View.VISIBLE) continue;
                float lx = px - c.getX();
                float ly = py - c.getY();
                if (lx >= 0 && ly >= 0 && lx < c.getWidth() && ly < c.getHeight()) {
                    if (performTaskbarContextClick(c, lx, ly)) return true;
                }
            }
        }
        if (root.performContextClick()) return true;
        if (root.isLongClickable() && root.performLongClick(x, y)) return true;
        return false;
    }

    private static float touchScreenX(View v, MotionEvent ev) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return loc[0] + ev.getX();
    }

    private static float touchScreenY(View v, MotionEvent ev) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return loc[1] + ev.getY();
    }

    /** Drag a grip or empty taskbar area; release near the closest edge to dock there. */
    private void attachTaskbarDrag(View handle) {
        attachTaskbarDrag(handle, false);
    }

    /** v20.29: grip tap (no drag) shows what the ⋮ handle is for. */
    private void attachTaskbarDrag(View handle, boolean showTapHint) {
        handle.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    tbDragDownX = touchScreenX(v, ev);
                    tbDragDownY = touchScreenY(v, ev);
                    tbDragMoved = false;
                    return true;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (!tbDragMoved && Math.hypot(touchScreenX(v, ev) - tbDragDownX,
                            touchScreenY(v, ev) - tbDragDownY) > dp(18)) {
                        tbDragMoved = true;
                        if (taskbarView != null) taskbarView.setAlpha(0.82f);
                    }
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                case android.view.MotionEvent.ACTION_CANCEL:
                    if (taskbarView != null) taskbarView.setAlpha(1f);
                    boolean consumedUp = ev.getActionMasked() == android.view.MotionEvent.ACTION_UP;
                    if (consumedUp && tbDragMoved) {
                        dockTaskbarAt(nearestTaskbarEdge(touchScreenX(v, ev), touchScreenY(v, ev)));
                    } else if (consumedUp && showTapHint)
                        Toast.makeText(this,
                                "⋮ 是任务栏拖动把手：按住拖动可停靠到屏幕的上/下/左/右边缘",
                                Toast.LENGTH_SHORT).show();
                    tbDragMoved = false;
                    return true;
                default:
                    return false;
            }
        });
    }

    /**
     * v20.25: the open-apps ScrollView fills most of a taskbar body, and used to swallow
     * swipes that were meant to re-dock the bar. Watch its events: normal scrolling stays
     * the child's, but a clearly outward drag (horizontal for the vertical rail, vertical
     * for the horizontal bar) starts a taskbar drag and docks at the nearest edge on release.
     */
    private void attachTaskbarScrollDrag(View scroll, boolean verticalRail) {
        scroll.setOnTouchListener((v, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    tbDragDownX = ev.getRawX();
                    tbDragDownY = ev.getRawY();
                    tbDragMoved = false;
                    // If the open-apps list actually needs scrolling along the rail, leave
                    // gestures on that axis to it; otherwise (empty/short list) any drag on
                    // the body re-docks the taskbar in any direction, not only outward.
                    tbScrollCanScroll = verticalRail
                            ? (v.canScrollVertically(-1) || v.canScrollVertically(1))
                            : (v.canScrollHorizontally(-1) || v.canScrollHorizontally(1));
                    return false; // let scroll/click handling work until we know it is a drag
                case MotionEvent.ACTION_MOVE: {
                    float dx = ev.getRawX() - tbDragDownX;
                    float dy = ev.getRawY() - tbDragDownY;
                    if (!tbDragMoved) {
                        float alongScroll = verticalRail ? dy : dx;
                        float across = verticalRail ? dx : dy;
                        if (tbScrollCanScroll && Math.abs(alongScroll) > dp(12)
                                && Math.abs(alongScroll) > Math.abs(across) * 0.9f) {
                            return false; // real scroll of the open-apps list
                        }
                        if (Math.hypot(dx, dy) > dp(18)) tbDragMoved = true;
                    }
                    if (tbDragMoved) {
                        if (taskbarView != null) taskbarView.setAlpha(0.82f);
                        return true;
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    boolean moved = tbDragMoved;
                    tbDragMoved = false;
                    if (taskbarView != null) taskbarView.setAlpha(1f);
                    if (moved) {
                        try {
                            MotionEvent cancel = MotionEvent.obtain(ev);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            v.onTouchEvent(cancel);
                            cancel.recycle();
                        } catch (Throwable ignored) {
                        }
                        if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                            dockTaskbarAt(nearestTaskbarEdge(ev.getRawX(), ev.getRawY()));
                        }
                        return true;
                    }
                    return false;
                }
                default:
                    return false;
            }
        });
    }

    /** Screen edge nearest to the pointer release, from the desktop root's bounds. */
    private int nearestTaskbarEdge(float rawX, float rawY) {
        if (rootFrame == null) return taskbarEdge;
        int[] loc = new int[2];
        rootFrame.getLocationOnScreen(loc);
        float x = rawX - loc[0];
        float y = rawY - loc[1];
        int w = Math.max(1, rootFrame.getWidth());
        int h = Math.max(1, rootFrame.getHeight());
        float dLeft = Math.abs(x);
        float dRight = Math.abs(w - x);
        float dTop = Math.abs(y);
        float dBottom = Math.abs(h - y);
        float min = Math.min(Math.min(dLeft, dRight), Math.min(dTop, dBottom));
        if (min == dLeft) return DexPrefs.EDGE_LEFT;
        if (min == dRight) return DexPrefs.EDGE_RIGHT;
        if (min == dTop) return DexPrefs.EDGE_TOP;
        return DexPrefs.EDGE_BOTTOM;
    }

    private void dockTaskbarAt(int edge) {
        if (edge == taskbarEdge) return;
        String name = DexPrefs.taskbarEdgeName(edge);
        DexPrefs.put(this, DexPrefs.KEY_TASKBAR_EDGE, name);
        String label;
        switch (edge) {
            case DexPrefs.EDGE_TOP: label = "顶部"; break;
            case DexPrefs.EDGE_LEFT: label = "左侧"; break;
            case DexPrefs.EDGE_RIGHT: label = "右侧"; break;
            default: label = "底部"; break;
        }
        Toast.makeText(this, "任务栏已停靠到" + label, Toast.LENGTH_SHORT).show();
    }

    /**
     * Left/right docked desktop taskbar: same controls as the horizontal bar,
     * stacked in a 52dp rail. The open-apps strip keeps the elastic height and
     * scrolls vertically so a long app list never pushes the tray off-screen.
     */
    private View buildVerticalTaskbar() {
        int square = dp(36);
        int gap = dp(4);
        LinearLayout rail = new LinearLayout(this);
        rail.setOrientation(LinearLayout.VERTICAL);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        rail.setPadding(0, 0, 0, 0);

        rail.addView(buildTaskbarGrip(true), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(26)));
        // v20.25: the vertical rail had no drawer button at all — tuck it into its dock edge.
        rail.addView(buildTaskbarCollapseButton(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(32)));

        // Navigation (top)
        LinearLayout nav = new LinearLayout(this);
        nav.setOrientation(LinearLayout.VERTICAL);
        nav.setGravity(Gravity.CENTER_HORIZONTAL);
        nav.setPadding(0, dp(2), 0, dp(2));
        if (theme.win11) {
            nav.addView(win11BarButton(barGlyph("◁"), getString(R.string.lx_back),
                    v -> taskbarBack()));
        } else {
            LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(dp(38), dp(36));
            navLp.setMargins(0, dp(1), 0, dp(1));
            nav.addView(navButton("◁", getString(R.string.lx_back), v -> taskbarBack()),
                    new LinearLayout.LayoutParams(navLp));
            nav.addView(navButton("○", getString(R.string.lx_home), v -> goHome()),
                    new LinearLayout.LayoutParams(navLp));
            nav.addView(navButton("▢", getString(R.string.lx_recent_apps),
                    v -> recentApps()), new LinearLayout.LayoutParams(navLp));
        }
        rail.addView(nav, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        addVerticalDivider(rail);

        // Apps launcher + vertical open-apps strip (elastic middle)
        LinearLayout appsCol = new LinearLayout(this);
        appsCol.setOrientation(LinearLayout.VERTICAL);
        appsCol.setGravity(Gravity.CENTER_HORIZONTAL);
        View appsButton;
        if (theme.win11) {
            ImageView start = new ImageView(this);
            start.setImageDrawable(Win11.logo(theme.accent));
            appsButton = win11BarButton(start,
                    getString(R.string.w11_start), v -> toggleDrawer());
        } else {
            TextView apps = new TextView(this);
            apps.setText("⊞");
            apps.setContentDescription(getString(R.string.lx_apps));
            apps.setTextColor(theme.text);
            apps.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15));
            apps.setGravity(Gravity.CENTER);
            apps.setBackground(tapBackground(theme.field, theme.hover, 10));
            apps.setOnClickListener(v -> toggleDrawer());
            appsButton = apps;
        }
        LinearLayout.LayoutParams appsBtnLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        appsBtnLp.topMargin = dp(3);
        appsCol.addView(appsButton, appsBtnLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        attachTaskbarScrollDrag(scroll, true);
        openAppsRow = new LinearLayout(this);
        openAppsRow.setOrientation(LinearLayout.VERTICAL);
        openAppsRow.setGravity(Gravity.CENTER_HORIZONTAL);
        openAppsRow.setPadding(0, dp(2), 0, dp(2));
        scroll.addView(openAppsRow, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scrollLp.topMargin = dp(3);
        appsCol.addView(scroll, scrollLp);
        rail.addView(appsCol, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        addVerticalDivider(rail);

        // Tray (bottom): clock, battery, sound, settings, fullscreen, exit, bell
        LinearLayout tray = new LinearLayout(this);
        tray.setOrientation(LinearLayout.VERTICAL);
        tray.setGravity(Gravity.CENTER_HORIZONTAL);
        tray.setPadding(0, dp(2), 0, dp(6));

        LinearLayout clockWrap = new LinearLayout(this);
        clockWrap.setOrientation(LinearLayout.VERTICAL);
        clockWrap.setGravity(Gravity.CENTER);
        clockWrap.setPadding(dp(2), dp(3), dp(2), dp(3));
        clockWrap.setBackground(tapBackground(0x00000000, theme.hover, 10));
        clockView = new TextView(this);
        clockView.setTextColor(theme.text);
        clockView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        clockView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        clockView.setGravity(Gravity.CENTER);
        clockWrap.addView(clockView);
        dateView = new TextView(this); // built but not shown on the narrow rail
        dateView.setTextColor(theme.textFaint);
        dateView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        dateView.setGravity(Gravity.CENTER);
        clockWrap.setOnClickListener(v -> toggleCalendarPopup());
        LinearLayout.LayoutParams clockLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clockLp.bottomMargin = gap;
        tray.addView(clockWrap, clockLp);

        batteryPill = new TextView(this);
        batteryPill.setTextColor(theme.text);
        batteryPill.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        batteryPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        batteryPill.setGravity(Gravity.CENTER);
        batteryPill.setPadding(dp(5), dp(4), dp(5), dp(4));
        batteryPill.setBackground(tapBackground(theme.field, theme.hover, 10));
        batteryPill.setContentDescription(getString(R.string.lx_battery_info));
        batteryPill.setOnClickListener(v -> toggleBatteryPopup());
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.bottomMargin = gap;
        tray.addView(batteryPill, pillLp);
        updateBatteryPill();

        // v20.27: 网络 entry in the rail tray (Wi-Fi status picker).
        TextView netBtn = new TextView(this);
        netBtn.setText("📶");
        netBtn.setTextColor(theme.textDim);
        netBtn.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        netBtn.setGravity(Gravity.CENTER);
        netBtn.setBackground(tapBackground(0x00000000, theme.hover, 10));
        netBtn.setContentDescription("网络连接（Wi‑Fi）");
        netBtn.setOnClickListener(v -> toggleNetworkPopup());
        LinearLayout.LayoutParams netLp = new LinearLayout.LayoutParams(square, square);
        netLp.bottomMargin = gap;
        tray.addView(netBtn, netLp);

        TextView sound = new TextView(this);
        sound.setText("🔊");
        sound.setTextColor(theme.textDim);
        sound.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        sound.setGravity(Gravity.CENTER);
        sound.setBackground(tapBackground(0x00000000, theme.hover, 10));
        sound.setContentDescription("声音输出与音量");
        sound.setOnClickListener(v -> toggleAudioPopup());
        LinearLayout.LayoutParams soundLp = new LinearLayout.LayoutParams(square, square);
        soundLp.bottomMargin = gap;
        tray.addView(sound, soundLp);

        ImageView gear = new ImageView(this);
        gear.setImageResource(android.R.drawable.ic_menu_preferences);
        gear.setColorFilter(theme.textDim);
        int gearPad = dp(8);
        gear.setPadding(gearPad, gearPad, gearPad, gearPad);
        gear.setBackground(tapBackground(0x00000000, theme.hover, 10));
        gear.setContentDescription(getString(R.string.lx_quick_settings));
        gear.setOnClickListener(v -> toggleQuickSettingsPopup());
        LinearLayout.LayoutParams gearLp = new LinearLayout.LayoutParams(square, square);
        gearLp.bottomMargin = gap;
        tray.addView(gear, gearLp);

        // Z50U fork v20.3: the PC-only "fullscreen toggle" button is intentionally omitted.
        // It only enqueued RequestProvider("fullscreen","toggle") for a desktop PC pump that
        // does not exist on the standalone phone session, so the icon flipped but nothing
        // happened. Each OAD window already has its own fullscreen button in the title bar.
        fsButton = null;

        ImageView exit = new ImageView(this);
        exit.setImageResource(android.R.drawable.ic_lock_power_off);
        exit.setColorFilter(theme.danger);
        int exitPad = dp(8);
        exit.setPadding(exitPad, exitPad, exitPad, exitPad);
        exit.setBackground(tapBackground(0x00000000, theme.hover, 10));
        exit.setContentDescription(getString(R.string.lx_exit_dex));
        exit.setOnClickListener(v -> toggleExitPopup());
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(square, square);
        exitLp.bottomMargin = gap;
        tray.addView(exit, exitLp);

        bellButton = null;
        bellBadge = null;
        if (DexNotifications.enabled(this)) {
            LinearLayout.LayoutParams bellLp = new LinearLayout.LayoutParams(square, square);
            tray.addView(buildBell(square), bellLp);
        }
        rail.addView(tray, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // second, touch-friendly drag grip at the other end of the vertical rail
        rail.addView(buildTaskbarGrip(true), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(24)));

        rail.setBackground(theme.surface(theme.bar(), 0f));
        rail.setElevation(theme.perf ? 0f : dp(8));
        attachTaskbarDrag(rail);
        updateClock();
        return rail;
    }

    private void addVerticalDivider(LinearLayout parent) {
        View divider = new View(this);
        divider.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(28), dp(1));
        lp.setMargins(0, dp(4), 0, dp(4));
        parent.addView(divider, lp);
    }

    /**
     * The phone dock: Apps · Mouse · Exit DeX, and nothing else.
     *
     * <p>What the taskbar's other controls were for is either already on this
     * screen or on the other end of a cable that is not plugged in. Back, home
     * and recents are the phone's own gestures. The clock, the date and the
     * battery are in the status bar an inch above this. The fullscreen toggle
     * resizes a scrcpy window on a computer. The open-apps strip mirrors a
     * display that, here, is this one. Three things survive that reading:
     *
     * <ul>
     *   <li><b>Apps</b> — the drawer, which is the only route to Linux,
     *       Docker, the Web viewer and Settings: {@link #loadApps} skips our
     *       own package, so those four exist as tiles in the drawer and
     *       nowhere else.
     *   <li><b>Mouse</b> — the touchpad ({@link DexPointer}). A desktop drawn
     *       for a pointer, on a display that has none.
     *   <li><b>Exit DeX</b> — the way out, which on this display may have to
     *       be taken locally; see {@link #requestExit}.
     * </ul>
     *
     * <p>A centred pill rather than a full-width strip: it is three buttons,
     * and stretching them across a phone would put the two outer ones where no
     * thumb reaches.
     */
    private View buildPhoneDock() {
        LinearLayout dock = new LinearLayout(this);
        dock.setOrientation(LinearLayout.HORIZONTAL);
        dock.setGravity(Gravity.CENTER_VERTICAL);
        dock.setPadding(dp(6), 0, dp(6), 0);
        dock.setBackground(theme.surface(theme.bar(), dp(DOCK_DP) / 2f));
        dock.setElevation(theme.perf ? 0f : dp(8));

        dock.addView(dockButton("⊞", getString(R.string.lx_apps),
                theme.text, v -> toggleDrawer(), null));

        padButton = dockButton("🖱", getString(R.string.lx_pad),
                theme.text, v -> togglePad(), v -> showPadOptions());
        dock.addView(padButton);
        updatePadButton();

        // A drawable and not a ⏻, for the reason buildTrayCluster spells out:
        // U+23FB is not in every device's fonts, and the one control here that
        // ends the session is the last one that may render as a tofu box.
        dock.addView(dockIconButton(android.R.drawable.ic_lock_power_off,
                getString(R.string.lx_exit_dex), theme.danger, v -> toggleExitPopup()));
        return dock;
    }

    /** A dock button whose icon is a drawable rather than a glyph. */
    private TextView dockIconButton(int iconRes, String label, int tint,
                                    View.OnClickListener onClick) {
        TextView btn = dockButton("", label, tint, onClick, null);
        btn.setText(label);
        Drawable icon = getDrawable(iconRes);
        if (icon != null) {
            icon = icon.mutate();
            // Sized to the glyph line the other two buttons draw, so the three
            // labels sit on one baseline.
            icon.setBounds(0, 0, Math.round(sp(10.5f) * 1.7f), Math.round(sp(10.5f) * 1.7f));
            icon.setTint(tint);
        }
        btn.setCompoundDrawables(null, icon, null, null);
        btn.setCompoundDrawablePadding(dp(2));
        return btn;
    }

    /**
     * A dock button: glyph over label, sized for a thumb.
     *
     * <p>Labelled, unlike every control on the taskbar. There is no hover on a
     * touchscreen, so a tooltip has nowhere to appear and a bare glyph is the
     * whole of what the button ever says about itself.
     */
    private TextView dockButton(String glyph, String label, int tint,
                                View.OnClickListener onClick, View.OnClickListener onHold) {
        TextView btn = new TextView(this);
        btn.setText(dockLabel(glyph, label));
        btn.setContentDescription(label);
        btn.setTextColor(tint);
        btn.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        btn.setLineSpacing(0f, 0.95f);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(14), dp(6), dp(14), dp(6));
        btn.setBackground(tapBackground(0x00000000, theme.hover, 16));
        btn.setOnClickListener(onClick);
        if (onHold != null) {
            btn.setOnLongClickListener(v -> {
                onHold.onClick(v);
                return true;
            });
        }
        return btn;
    }

    /**
     * Glyph over label, in one TextView. Two views would be tidier to read and
     * would cost the button its single content description — a screen reader
     * would announce the emoji, then the word.
     */
    private CharSequence dockLabel(String glyph, String label) {
        SpannableString text = new SpannableString(glyph + "\n" + label);
        text.setSpan(new RelativeSizeSpan(1.7f), 0, glyph.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }

    /** Taskbar's left cluster: back · home · open apps. */
    private View buildNavCluster() {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.HORIZONTAL);
        left.setGravity(Gravity.CENTER_VERTICAL);
        left.setPadding(dp(barCompact ? 4 : 8), 0, 0, 0);
        LinearLayout.LayoutParams navLp = new LinearLayout.LayoutParams(
                dp(barCompact ? 33 : 40), dp(barCompact ? 34 : 38));
        navLp.setMargins(dp(barCompact ? 1 : 2), 0, dp(barCompact ? 1 : 2), 0);
        // Back goes to the window in front, through the window daemon (taskbarBack)
        left.addView(navButton("◁", getString(R.string.lx_back),
                v -> taskbarBack()), navLp);
        left.addView(navButton("○", getString(R.string.lx_home), v -> goHome()),
                new LinearLayout.LayoutParams(navLp));
        left.addView(navButton("▢", getString(R.string.lx_recent_apps),
                v -> recentApps()), new LinearLayout.LayoutParams(navLp));
        return left;
    }

    /** Taskbar's middle cluster: the apps toggle and the open-apps strip. */
    private View buildAppsCluster() {
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.HORIZONTAL);
        center.setGravity(Gravity.CENTER_VERTICAL);

        TextView apps = new TextView(this);
        // Compact keeps the glyph and drops the word: "Apps" is ~30dp that the
        // open-apps strip needs far more than this button does, and the tile is
        // still the same shape in the same place.
        apps.setText(barCompact ? "⊞" : "⊞  " + getString(R.string.lx_apps));
        apps.setContentDescription(getString(R.string.lx_apps));
        apps.setTextColor(theme.text);
        apps.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        apps.setGravity(Gravity.CENTER);
        apps.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        apps.setPadding(dp(barCompact ? 9 : 14), dp(8), dp(barCompact ? 9 : 14), dp(8));
        apps.setBackground(tapBackground(theme.field, theme.hover, 10));
        apps.setOnClickListener(v -> toggleDrawer());
        center.addView(apps);

        // The divider separates two clusters that barCompact has already pushed
        // apart with the row's own spacing — it would only cost width.
        if (!barCompact) {
            View divider = new View(this);
            divider.setBackgroundColor(theme.divider);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(dp(1), dp(26));
            divLp.setMargins(dp(10), 0, dp(10), 0);
            center.addView(divider, divLp);
        }

        TaskbarScrollView scroll = new TaskbarScrollView(this);
        attachTaskbarScrollDrag(scroll, false);
        openAppsRow = new LinearLayout(this);
        openAppsRow.setOrientation(LinearLayout.HORIZONTAL);
        openAppsRow.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(openAppsRow);
        // Compact: the strip takes whatever the other two clusters leave and
        // scrolls inside it, so a tenth open app pushes nothing off the bar.
        LinearLayout.LayoutParams scrollLp = barCompact
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
        if (barCompact) scrollLp.leftMargin = dp(4);
        center.addView(scroll, scrollLp);
        return center;
    }

    /**
     * Taskbar's left cluster in the Windows 11 shell: the Back key, alone.
     *
     * Windows puts nothing at that end of the bar, and its centred cluster is
     * the whole point of the layout — but this desktop is Android underneath
     * and Back is not a convenience, it is how half the apps on it are
     * dismissed. Anchored where it cannot push the centred cluster off centre.
     */
    private View buildWin11NavCluster() {
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.HORIZONTAL);
        left.setGravity(Gravity.CENTER_VERTICAL);
        left.setPadding(dp(barCompact ? 4 : 8), 0, 0, 0);
        // Back goes to the window in front, through the window daemon (taskbarBack)
        left.addView(win11BarButton(barGlyph("◁"), getString(R.string.lx_back),
                v -> taskbarBack()));
        return left;
    }

    /**
     * Taskbar's centre in the Windows 11 shell: Start · Search · Task view ·
     * Desktop, then the open apps.
     *
     * The four buttons are Windows 11's own centred group, mapped onto what
     * this desktop actually has: Start opens the Start menu, Search opens it
     * straight into its app list, Task view is the open-apps flyout the DeX
     * shell reaches through its ▢ key, and Desktop — where Windows keeps its
     * Widgets button — brings the wallpaper forward.
     */
    private View buildWin11Cluster() {
        LinearLayout center = new LinearLayout(this);
        center.setOrientation(LinearLayout.HORIZONTAL);
        center.setGravity(Gravity.CENTER_VERTICAL);

        ImageView start = new ImageView(this);
        start.setImageDrawable(Win11.logo(theme.accent));
        center.addView(win11BarButton(start, getString(R.string.w11_start),
                v -> toggleDrawer()));
        center.addView(win11BarButton(barGlyph("🔍"), getString(R.string.w11_search),
                v -> showStartSearching()));
        center.addView(win11BarButton(barGlyph("▢"), getString(R.string.w11_task_view),
                v -> recentApps()));
        center.addView(win11BarButton(barGlyph("▭"), getString(R.string.w11_desktop),
                v -> goHome()));

        // The divider separates two clusters that barCompact has already pushed
        // apart with the row's own spacing — it would only cost width.
        if (!barCompact) {
            View divider = new View(this);
            divider.setBackgroundColor(theme.divider);
            LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(dp(1), dp(22));
            divLp.setMargins(dp(8), 0, dp(8), 0);
            center.addView(divider, divLp);
        }

        TaskbarScrollView scroll = new TaskbarScrollView(this);
        attachTaskbarScrollDrag(scroll, false);
        openAppsRow = new LinearLayout(this);
        openAppsRow.setOrientation(LinearLayout.HORIZONTAL);
        openAppsRow.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(openAppsRow);
        // Compact: the strip takes whatever the other two clusters leave and
        // scrolls inside it, so a tenth open app pushes nothing off the bar.
        LinearLayout.LayoutParams scrollLp = barCompact
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.MATCH_PARENT);
        if (barCompact) scrollLp.leftMargin = dp(4);
        center.addView(scroll, scrollLp);
        return center;
    }

    /** A glyph sized for a Windows 11 taskbar button. */
    private TextView barGlyph(String glyph) {
        TextView glyphView = new TextView(this);
        glyphView.setText(glyph);
        glyphView.setTextColor(theme.textDim);
        glyphView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 13 : 15));
        glyphView.setGravity(Gravity.CENTER);
        return glyphView;
    }

    /**
     * A square taskbar button, Windows 11 shaped: the icon centred in a hover
     * fill that is a good deal smaller than the bar, so the row reads as
     * separate buttons rather than one continuous strip.
     *
     * Carries its own LayoutParams — every caller adds it to the same
     * horizontal row, and the size is the button's business, not theirs.
     */
    private View win11BarButton(View content, String description,
                                View.OnClickListener onClick) {
        FrameLayout button = new FrameLayout(this);
        button.setBackground(tapBackground(0x00000000, theme.hover, 6));
        button.setContentDescription(description);
        button.setOnClickListener(onClick);
        int icon = dp(barCompact ? 17 : 20);
        boolean drawn = content instanceof ImageView;
        button.addView(content, new FrameLayout.LayoutParams(
                drawn ? icon : ViewGroup.LayoutParams.WRAP_CONTENT,
                drawn ? icon : ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER));
        int side = dp(barCompact ? 34 : 40);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(side, side);
        lp.setMargins(dp(1), 0, dp(1), 0);
        button.setLayoutParams(lp);
        return button;
    }

    /**
     * Taskbar's right cluster, DeX style: battery · quick settings · clock/date
     * · fullscreen · exit.
     *
     * Compact shaves each control rather than dropping any of them; measured
     * against a 411dp phone screen the cluster costs ~200dp there against the
     * nav cluster's ~110dp, which still leaves the open-apps strip real room.
     */
    private View buildTrayCluster() {
        LinearLayout tray = new LinearLayout(this);
        tray.setOrientation(LinearLayout.HORIZONTAL);
        tray.setGravity(Gravity.CENTER_VERTICAL);
        tray.setPadding(0, 0, dp(barCompact ? 4 : 8), 0);

        int square = dp(barCompact ? 32 : 36);
        int gap = dp(barCompact ? 3 : 6);

        batteryPill = new TextView(this);
        batteryPill.setTextColor(theme.text);
        batteryPill.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 11 : 12));
        batteryPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        batteryPill.setGravity(Gravity.CENTER);
        batteryPill.setPadding(dp(barCompact ? 6 : 10), dp(barCompact ? 4 : 6),
                dp(barCompact ? 6 : 10), dp(barCompact ? 4 : 6));
        batteryPill.setBackground(tapBackground(theme.field, theme.hover, 10));
        batteryPill.setContentDescription(getString(R.string.lx_battery_info));
        batteryPill.setOnClickListener(v -> toggleBatteryPopup());
        LinearLayout.LayoutParams pillLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pillLp.setMargins(0, 0, gap, 0);
        tray.addView(batteryPill, pillLp);
        updateBatteryPill();

        // v20.27: 网络 entry (Wi-Fi picker) beside the sound icon.
        TextView netBtn = new TextView(this);
        netBtn.setText("📶");
        netBtn.setTextColor(theme.textDim);
        netBtn.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 12 : 14));
        netBtn.setGravity(Gravity.CENTER);
        netBtn.setBackground(tapBackground(0x00000000, theme.hover, 10));
        netBtn.setContentDescription("网络连接（Wi‑Fi）");
        netBtn.setOnClickListener(v -> toggleNetworkPopup());
        LinearLayout.LayoutParams netLp = new LinearLayout.LayoutParams(square, square);
        netLp.setMargins(0, 0, gap, 0);
        tray.addView(netBtn, netLp);

        TextView sound = new TextView(this);
        sound.setText("🔊");
        sound.setTextColor(theme.textDim);
        sound.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 13 : 15));
        sound.setGravity(Gravity.CENTER);
        sound.setPadding(0, 0, 0, 0);
        sound.setBackground(tapBackground(0x00000000, theme.hover, 10));
        sound.setContentDescription("声音输出与音量");
        sound.setOnClickListener(v -> toggleAudioPopup());
        LinearLayout.LayoutParams soundLp = new LinearLayout.LayoutParams(square, square);
        soundLp.setMargins(0, 0, gap, 0);
        tray.addView(sound, soundLp);

        // v20: window layout menu (side by side / stacked / grid / cascade).
        TextView layoutBtn = new TextView(this);
        layoutBtn.setText("▦");
        layoutBtn.setTextColor(theme.textDim);
        layoutBtn.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 13 : 15));
        layoutBtn.setGravity(Gravity.CENTER);
        layoutBtn.setBackground(tapBackground(0x00000000, theme.hover, 10));
        layoutBtn.setContentDescription("窗口布局");
        layoutBtn.setOnClickListener(v -> toggleLayoutPopup());
        LinearLayout.LayoutParams layoutLp = new LinearLayout.LayoutParams(square, square);
        layoutLp.setMargins(0, 0, gap, 0);
        tray.addView(layoutBtn, layoutLp);

        // v20.20: 投屏中心 — the desktop-side entry to the same cast menu the phone's edge
        // handle opens (TV/mirror, resolution/DPI, 去黑边, burn-in shield, focus hand-off,
        // phone <-> TV app switching). Accent coloured so it reads as an action, not a state.
        TextView castCenterBtn = new TextView(this);
        castCenterBtn.setText("投屏");
        castCenterBtn.setTextColor(theme.accent);
        castCenterBtn.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 11.5f : 12f));
        castCenterBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        castCenterBtn.setGravity(Gravity.CENTER);
        castCenterBtn.setPadding(dp(barCompact ? 6 : 8), dp(4), dp(barCompact ? 6 : 8), dp(4));
        castCenterBtn.setBackground(tapBackground(theme.field, theme.hover, 10));
        castCenterBtn.setContentDescription("投屏中心");
        castCenterBtn.setOnClickListener(v -> toggleCastCenterPopup());
        LinearLayout.LayoutParams castCenterLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        castCenterLp.setMargins(0, 0, gap, 0);
        tray.addView(castCenterBtn, castCenterLp);

        ImageView gear = new ImageView(this);
        gear.setImageResource(android.R.drawable.ic_menu_preferences);
        gear.setColorFilter(theme.textDim);
        int gearPad = dp(barCompact ? 7 : 8);
        gear.setPadding(gearPad, gearPad, gearPad, gearPad);
        gear.setBackground(tapBackground(0x00000000, theme.hover, 10));
        gear.setContentDescription(getString(R.string.lx_quick_settings));
        gear.setOnClickListener(v -> toggleQuickSettingsPopup());
        LinearLayout.LayoutParams gearLp = new LinearLayout.LayoutParams(square, square);
        gearLp.setMargins(0, 0, gap, 0);
        tray.addView(gear, gearLp);

        // Z50U fork v20.3: omit the dead PC-only fullscreen request button (see vertical
        // rail builder above). Window fullscreen lives on each title bar's ⛶ button.
        fsButton = null;
        setPcFullscreen(pcFullscreen);

        // Leaving DeX is the one taskbar action that ends the whole session, so
        // it wears the danger colour and asks first — nothing else here is
        // irreversible.
        //
        // It used to sit at the very corner. The bell has that slot now: the
        // corner is the easiest target on the whole display (you can throw the
        // pointer at it without aiming), and the easiest target should not be
        // "end the session". It is also where every desktop this one dresses as
        // keeps its notifications.
        //
        // The framework's power-off drawable rather than a ⏻ glyph: this is the
        // shape people already read as "off", and it does not depend on the
        // device's fonts carrying U+23FB.
        ImageView exit = new ImageView(this);
        exit.setImageResource(android.R.drawable.ic_lock_power_off);
        exit.setColorFilter(theme.danger);
        int exitPad = dp(barCompact ? 7 : 8);
        exit.setPadding(exitPad, exitPad, exitPad, exitPad);
        exit.setBackground(tapBackground(0x00000000, theme.hover, 10));
        exit.setContentDescription(getString(R.string.lx_exit_dex));
        exit.setOnClickListener(v -> toggleExitPopup());
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(square, square);
        exitLp.leftMargin = dp(2);
        tray.addView(exit, exitLp);

        // The clock and the bell are the last two, in that order, and they are
        // a pair: the calendar and the notification list are the two surfaces
        // people reach for by throwing the pointer at the corner of the screen,
        // and every desktop this one dresses as keeps them side by side there.
        LinearLayout clockWrap = new LinearLayout(this);
        clockWrap.setOrientation(LinearLayout.VERTICAL);
        clockWrap.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        clockWrap.setPadding(dp(barCompact ? 5 : 10), dp(3), dp(barCompact ? 5 : 10), dp(3));
        clockWrap.setBackground(tapBackground(0x00000000, theme.hover, 10));
        clockView = new TextView(this);
        clockView.setTextColor(theme.text);
        clockView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 12.5f : 13.5f));
        clockView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        clockView.setGravity(Gravity.END);
        clockWrap.addView(clockView);
        dateView = new TextView(this);
        dateView.setTextColor(theme.textFaint);
        dateView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        dateView.setGravity(Gravity.END);
        // Compact drops the date LINE, not the clock: "Wed, 19 Aug" is twice
        // the width of "14:05" and it is what sets the cluster's width. It is
        // one tap away in the calendar flyout this same control opens. The view
        // is still built, because updateClock writes to it either way.
        clockWrap.addView(dateView);   // v20.20: keep the date line in tight mode too
        clockWrap.setOnClickListener(v -> toggleCalendarPopup());
        LinearLayout.LayoutParams clockLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clockLp.setMargins(dp(2), 0, 0, 0);
        tray.addView(clockWrap, clockLp);

        // Last, so it lands in the corner — see the note on the exit button.
        //
        // Absent entirely when the setting is off, rather than present and
        // inert: "Show notifications on the desktop" is the whole feature, and
        // a bell that opens a panel explaining it has been turned off is not
        // what off means. The switch lives in Settings → Notifications, which
        // is where it goes back on. The stale references are cleared here
        // because this method also runs on every shell rebuild.
        bellButton = null;
        bellBadge = null;
        if (DexNotifications.enabled(this)) {
            LinearLayout.LayoutParams bellLp = new LinearLayout.LayoutParams(square, square);
            bellLp.leftMargin = dp(2);
            tray.addView(buildBell(square), bellLp);
        }
        return tray;
    }

    // ── Tray: notifications ────────────────────────────────────────────────

    /**
     * The tray's bell, with the count of what is waiting drawn over its
     * shoulder.
     *
     * A glyph rather than a framework drawable, unlike the gear and the power
     * button beside it: there is no public bell in android.R, and the internal
     * quick-settings art {@link #sysIcon} finds elsewhere is inconsistently
     * named across OEM builds — a tray icon that is a bell on one phone and
     * nothing on the next is worse than a glyph that is the same everywhere.
     *
     * Always built, even with no notification access: the button is how the
     * user FINDS the grant (the flyout explains it and opens the phone's
     * screen), so hiding it until the grant exists would hide the way in.
     */
    private View buildBell(int square) {
        FrameLayout wrap = new FrameLayout(this);
        wrap.setBackground(tapBackground(0x00000000, theme.hover, 10));
        wrap.setContentDescription(getString(R.string.lx_notifications));
        wrap.setOnClickListener(v -> toggleNotificationsPopup());

        TextView glyph = new TextView(this);
        glyph.setText("🔔");
        glyph.setTextColor(theme.textDim);
        glyph.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(barCompact ? 12.5f : 14));
        glyph.setGravity(Gravity.CENTER);
        wrap.addView(glyph, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        bellBadge = new TextView(this);
        bellBadge.setTextColor(0xFFFFFFFF);
        bellBadge.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(8.5f));
        bellBadge.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bellBadge.setGravity(Gravity.CENTER);
        bellBadge.setIncludeFontPadding(false);
        bellBadge.setBackground(roundedFill(theme.danger, 8));
        bellBadge.setVisibility(View.GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(14), Gravity.TOP | Gravity.END);
        badgeLp.setMargins(0, dp(barCompact ? 2 : 4), dp(barCompact ? 1 : 3), 0);
        wrap.addView(bellBadge, badgeLp);

        bellButton = wrap;
        updateBellBadge();
        wrap.setLayoutParams(new LinearLayout.LayoutParams(square, square));
        return wrap;
    }

    /**
     * Redraw the count. Cheap enough to call on every posted notification,
     * which is what the listener does.
     *
     * Hidden rather than zeroed when there is nothing waiting: a permanent "0"
     * over a bell reads as a broken badge. Capped at 9+ because past that the
     * pill is wider than the button it sits on.
     */
    private void updateBellBadge() {
        if (bellBadge == null) return;
        int count = DexNotifications.enabled(this) ? DexNotifications.badgeCount() : 0;
        if (count <= 0) {
            bellBadge.setVisibility(View.GONE);
            return;
        }
        bellBadge.setText(count > 9 ? "9+" : String.valueOf(count));
        bellBadge.setPadding(dp(count > 9 ? 3 : 4), 0, dp(count > 9 ? 3 : 4), 0);
        bellBadge.setMinWidth(dp(14));
        bellBadge.setVisibility(View.VISIBLE);
    }

    /** Built on first use — a session may never see a notification. */
    private NotificationPanel notificationPanel() {
        if (notifications == null) notifications = new NotificationPanel(this);
        return notifications;
    }

    void toggleNotificationsPopup() {
        // The gesture reaches this too, and a gesture must not resurrect a
        // surface the setting has taken off the taskbar.
        if (!DexNotifications.enabled(this)) return;
        if (notifPopup != null && notifPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        notifPopup = makePopup(notificationPanel().build());
        showTrayPopup(notifPopup, Gravity.END);
    }

    /** Bring the desktop surface above the app windows. */
    private void bringDesktopForward() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            am.moveTaskToFront(getTaskId(), 0);
        } catch (Exception e) {
            try {
                startActivity(new Intent(this, LauncherActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
            } catch (Exception ignored) {
            }
        }
    }

    private void goHome() {
        dismissPopups();
        hideDrawer();
        abandonOverlayBackdrop();
        // The desktop cannot be raised over a window: the windows stay above the desktop's
        // own task whatever reorder it is given (Galaxy A13, Android 12, and Galaxy S25
        // Ultra, Android 17, 2026-11-17), so Home did nothing at all with an app open.
        // Home clears the windows off the desktop instead, as DeX's Home does —
        // CaptionService's Show desktop, which below Android 14 runs without its bars:
        // every window and full-screen app minimised, Home again putting them back, a
        // taskbar icon bringing back its own.
        sendBroadcast(new Intent(ACTION_SHOW_DESKTOP).setPackage(getPackageName()));
        bringDesktopForward();
        ensureMyOsDesktopBounds("home");
    }

    /**
     * The taskbar's Back: for the window in front, whatever has the keyboard.
     *
     * A click on the taskbar is a click on the desktop where the taskbar is part of it
     * (inside this activity, on a display that buries overlays: the Galaxy A13), and the
     * click hands the desktop the keyboard. A Back sent to the display — the computer's
     * key, which this button used to ask for — then went to the desktop and not to the
     * app in front, so the button did nothing there, and plainly so with an app filling
     * the desktop. So the key is aimed, as a title bar's Back is: the window in front is
     * given the keyboard and then the key (the daemon's TASKKEY). An open drawer or flyout
     * is what Back closes first, as on a phone. With no daemon to aim through, the
     * computer's Back to the display, as before.
     */
    private void taskbarBack() {
        if (drawerShown || popupShowing()) {
            dismissPopups();
            hideDrawer();
            return;
        }
        final int display = displayId();
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            List<WmClient.Task> list = display >= 0 ? client.list(display) : null;
            if (list == null) {
                RequestProvider.enqueue("key", "back");
                return;
            }
            WmClient.Task front = null;
            for (WmClient.Task t : list) {
                if (t.visible && !isDesktopShell(t)) {
                    front = t;
                    break;
                }
            }
            if (front == null) return;      // nothing open: nothing to go back in
            String reply = client.taskKey(display, front.taskId, KeyEvent.KEYCODE_BACK, 0);
            DexLog.step("taskbar", "back for " + front.pkg + " (task " + front.taskId + "): "
                    + (reply == null ? "no answer" : reply));
        });
    }

    /**
     * The taskbar's ▢: the open apps, in the flyout above it. Where that flyout is drawn
     * under the windows (overlaysBuried: the taskbar is inside the desktop, and the
     * windows are above the desktop) it cannot be seen with an app open, so there ▢ brings
     * the window at the back to the front instead — each press the next one, as switching
     * apps does on a phone. With nothing open, the flyout, which nothing then covers.
     */
    private void recentApps() {
        if (!overlaysBuried()) {
            toggleRecentsPopup();
            return;
        }
        dismissPopups();
        hideDrawer();
        final int display = displayId();
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            List<WmClient.Task> list = display >= 0 ? client.list(display) : null;
            WmClient.Task last = null;
            if (list != null) {
                for (WmClient.Task t : list) {
                    if (t.visible && !isDesktopShell(t)) last = t;   // topmost first: the last is at the back
                }
            }
            if (last == null) {
                runOnUiThread(this::toggleRecentsPopup);
                return;
            }
            boolean raised = client.front(display, last.taskId);
            DexLog.step("taskbar", "recent apps: " + last.pkg + " (task " + last.taskId + ") to the front"
                    + (raised ? "" : " — refused"));
        });
    }

    /** This desktop's own task: not a window, and never what Back or ▢ is for. */
    private boolean isDesktopShell(WmClient.Task t) {
        return getPackageName().equals(t.pkg) && LauncherActivity.class.getName().equals(t.activity);
    }

    /** Whether any of the taskbar's flyouts is open. */
    private boolean popupShowing() {
        PopupWindow[] all = {recentsPopup, calendarPopup, batteryPopup, qsPopup, notifPopup,
                exitPopup, widgetPicker, mediaPopup, audioPopup, networkPopup, padPopup,
                homePopup, layoutPopup, castCenterPopup};
        for (PopupWindow p : all) {
            if (p != null && p.isShowing()) return true;
        }
        return false;
    }

    private void toggleDrawer() {
        dismissPopups();
        if (drawerShown) {
            hideDrawer();
        } else {
            showDrawer();
        }
    }

    /**
     * Show the app drawer as its own TYPE_APPLICATION_OVERLAY window so it
     * floats above every app window, exactly like the taskbar. Unlike the
     * taskbar this window must be FOCUSABLE — the search field has to receive
     * keystrokes — but it is NOT_TOUCH_MODAL so the taskbar underneath stays
     * clickable, and it is sized to stop short of the taskbar strip so the
     * two overlays never overlap. Falls back to an in-activity drawer (pulled
     * forward with moveTaskToFront) when the overlay is not permitted.
     */
    private void showDrawer() {
        if (drawerShown) return;
        // Something may have been installed in Linux since the list was read.
        loadLinuxApps(false);
        // Pinned is a view of the desktop, which the user can have rearranged
        // since the last open. ~16 views; cheaper than watching the grid.
        fillStartPinned();
        int pad = dp(compact ? 14 : 48);
        if (overlaysUsable()) {
            Point size = new Point();
            getWindowManager().getDefaultDisplay().getRealSize(size);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    // The overlay is laid out inside the safe area, so the
                    // height it may claim is the display less BOTH system bars,
                    // less the taskbar strip it must stop short of.
                    Math.max(dp(200), size.y - topSystemInset() - bottomReserve()),
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP;
            // The drawer is the biggest translucent surface we own — blur is
            // what makes it read as glass rather than as a dimmed screenshot.
            //
            // NOT for the Start menu, which covers the same window but paints
            // in only a corner of it: FLAG_BLUR_BEHIND applies to the whole
            // window, so it would blur the entire desktop to frost a panel
            // that is a fifth of it. The panel is translucent either way.
            if (!theme.win11) Glass.apply(this, lp, uiDensity);
            try {
                // The Start menu carries its own padding and sits where its
                // LayoutParams put it; only the full-surface drawer is
                // re-inset for the window it landed in. The overlay window
                // already stops short of the taskbar, so the menu owes it
                // nothing but the gap Windows leaves under the panel.
                if (theme.win11) startPanelBottomMargin(dp(8));
                else styleDrawerPanel(drawerPanel, pad, true);
                drawer.setVisibility(View.VISIBLE);
                getWindowManager().addView(drawer, lp);
                drawerOverlay = true;
                drawerShown = true;
                // v13: an overlay drawer floats above the app that was in front, but
                // opening it over that app and then launching another one left the
                // old task visible underneath the desktop (its system chrome bar
                // stayed on top as a ghost after the new app closed). Put the
                // windows away as Show desktop does; hideDrawer() restores them if
                // nothing was opened, and launching keeps them on the taskbar.
                if (!onPhone() && !drawerClearedDesktop) {
                    sendBroadcast(new Intent(ACTION_SHOW_DESKTOP).setPackage(getPackageName())
                            .putExtra(EXTRA_DESKTOP_WAY, DESKTOP_CLEAR_FOR_DRAWER));
                    drawerClearedDesktop = true;
                }
            } catch (Exception e) {
                drawerOverlay = false;
            }
        }
        if (!drawerShown) {
            // no overlay: the drawer rides inside the activity, so the whole
            // desktop task has to come forward for it to be seen
            if (!onPhone() && CaptionService.hasVisibleApp()) {
                if (drawerPending) return;
                drawerPending = true;
                beginOverlayThen(() -> {
                    drawerPending = false;
                    if (isFinishing() || drawerShown) return;
                    presentDrawerInActivity(pad);
                });
                return;
            }
            bringDesktopForward();
            presentDrawerInActivity(pad);
        }
    }

    /** Attach the in-activity drawer panel; the desktop is already in front (v20 overlay or normal). */
    private void presentDrawerInActivity(int pad) {
        // Inside the activity nothing insets us: this one pays for both
        // system bars as well as the taskbar strip. The Start menu pays it
        // as a margin instead, since its panel does not fill the window.
        if (theme.win11) {
            startPanelBottomMargin(bottomReserve() + dp(8));
        } else {
            styleDrawerPanel(drawerPanel, pad, false);
        }
        if (drawer.getParent() == null) {
            rootFrame.addView(drawer, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        drawer.setVisibility(View.VISIBLE);
        drawerOverlay = false;
        drawerShown = true;
        searchField.setText("");
        searchField.requestFocus();
    }

    /**
     * Lift the Start menu off the bottom of its window.
     *
     * Set on every open rather than once at build: the drawer's window is an
     * overlay when the app-op has been granted and the activity's own root
     * when it has not, and only one of those two is already laid out above the
     * taskbar. Getting it wrong either floats the menu a taskbar clear of the
     * bar or slides it underneath.
     */
    private void startPanelBottomMargin(int px) {
        if (drawerPanel == null
                || !(drawerPanel.getLayoutParams() instanceof FrameLayout.LayoutParams)) {
            return;
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) drawerPanel.getLayoutParams();
        if (lp.bottomMargin == px) return;
        lp.bottomMargin = px;
        drawerPanel.setLayoutParams(lp);
    }

    private void hideDrawer() {
        // a drag in flight loses its window here — drop it
        if (dragApp != null) {
            dragApp = null;
            dragCell = null;
            dragLayer.setVisibility(View.GONE);
            dragLayer.begin(null);
        }
        if (drawerShown) {
            drawerShown = false;
            if (drawerOverlay) {
                try {
                    getWindowManager().removeViewImmediate(drawer);
                } catch (Exception ignored) {
                }
                drawerOverlay = false;
            }
            drawer.setVisibility(View.GONE);
        }
        if (drawerClearedDesktop) {
            drawerClearedDesktop = false;
            // The windows the drawer put away come back — unless something was opened from
            // it, which closes it a moment before or after the start: back they would come
            // raised, over the app just opened. Then they stay on the taskbar, as after
            // Show desktop on a computer.
            final long closedAt = SystemClock.uptimeMillis();
            handler.postDelayed(() -> {
                if (lastLaunchUptime < closedAt - 1000) {
                    sendBroadcast(new Intent(ACTION_SHOW_DESKTOP).setPackage(getPackageName())
                            .putExtra(EXTRA_DESKTOP_WAY, DESKTOP_BACK_FROM_DRAWER));
                }
            }, 400);
        } else if (overlayBackdropActive) {
            if (overlayLaunchPending) {
                cancelScheduledOverlayExit();
                handler.postDelayed(() -> {
                    if (!overlayBackdropActive) {
                        overlayLaunchPending = false;
                        return;
                    }
                    overlayLaunchPending = false;
                    endOverlayMode(true);
                }, 520);
            } else {
                scheduleOverlayExit();
            }
        }
        // put back the chrome a drag hid, so the next open is a clean drawer
        if (drawerPanel != null) drawerPanel.setVisibility(View.VISIBLE);
        // and Start opens on Pinned again, the way Windows does
        startAllApps = false;
    }

    /**
     * The taskbar's Search button: the Start menu, opened straight into its app
     * list with the caret in the search field.
     *
     * Windows opens a search surface of its own here; ours is the same menu on
     * its other page, because that page IS the search — everything this desktop
     * can find is an app.
     */
    private void showStartSearching() {
        dismissPopups();
        if (!drawerShown) showDrawer();
        startAllApps = true;
        updateStartMode();
        if (searchField != null) searchField.requestFocus();
    }

    void dismissPopups() {
        if (recentsPopup != null && recentsPopup.isShowing()) recentsPopup.dismiss();
        if (calendarPopup != null && calendarPopup.isShowing()) calendarPopup.dismiss();
        if (batteryPopup != null && batteryPopup.isShowing()) batteryPopup.dismiss();
        if (qsPopup != null && qsPopup.isShowing()) qsPopup.dismiss();
        if (notifPopup != null && notifPopup.isShowing()) notifPopup.dismiss();
        if (exitPopup != null && exitPopup.isShowing()) exitPopup.dismiss();
        if (widgetPicker != null && widgetPicker.isShowing()) widgetPicker.dismiss();
        if (mediaPopup != null && mediaPopup.isShowing()) mediaPopup.dismiss();
        if (audioPopup != null && audioPopup.isShowing()) audioPopup.dismiss();
        if (networkPopup != null && networkPopup.isShowing()) networkPopup.dismiss();
        hideVolumeHud();
        if (padPopup != null && padPopup.isShowing()) padPopup.dismiss();
        if (homePopup != null && homePopup.isShowing()) homePopup.dismiss();
        if (layoutPopup != null && layoutPopup.isShowing()) layoutPopup.dismiss();
        if (boostPopup != null && boostPopup.isShowing()) boostPopup.dismiss();
        if (castCenterPopup != null && castCenterPopup.isShowing()) castCenterPopup.dismiss();
        recentsPopup = null;
        calendarPopup = null;
        batteryPopup = null;
        qsPopup = null;
        notifPopup = null;
        exitPopup = null;
        widgetPicker = null;
        mediaPopup = null;
        audioPopup = null;
        networkPopup = null;
        netPanel = null;
        netStatusView = null;
        netWifiToggle = null;
        netPwdTitle = null;
        netListView = null;
        netPwdBox = null;
        netPassEdit = null;
        padPopup = null;
        homePopup = null;
        layoutPopup = null;
        boostPopup = null;
        castCenterPopup = null;
        if (overlayBackdropActive && !overlayLaunchPending && !drawerPending) {
            scheduleOverlayExit();
        }
    }

    // ── v20.20: desktop 投屏中心 (the taskbar's 投屏 entry) ─────────────────

    private WmClient ccWm() {
        if (qsWm == null) qsWm = new WmClient();
        return qsWm;
    }

    private void toggleCastCenterPopup() {
        if (castCenterPopup != null && castCenterPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        final WmClient client = ccWm();
        client.post(() -> {
            String cs = client.castState();
            String[] top = client.top(0);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                PhoneCastBar.CastState st = PhoneCastBar.CastState.parse(cs);
                if (st == null) {
                    Toast.makeText(this, "投屏中心：wmd 未响应", Toast.LENGTH_SHORT).show();
                    return;
                }
                ccState = st;
                ccShadeOn = PhoneCastBar.isBurnShadeOn();
                View view = buildCastCenterView();
                castCenterPopup = makePopup(view);
                castCenterPopup.setWidth(dp(384));
                showTrayPopup(castCenterPopup, Gravity.END);
                applyCcState(top);
            });
        });
    }

    private void refreshCastCenter() {
        if (castCenterPopup == null || !castCenterPopup.isShowing()) return;
        final WmClient client = ccWm();
        client.post(() -> {
            String cs = client.castState();
            String[] top = client.top(0);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                PhoneCastBar.CastState st = PhoneCastBar.CastState.parse(cs);
                if (st != null) ccState = st;
                ccShadeOn = PhoneCastBar.isBurnShadeOn();
                applyCcState(top);
            });
        });
    }

    /** Refresh the flyout a few times after a command: wmd's display rebuild settles in ~1s. */
    private void ccRefreshSoon() {
        handler.postDelayed(this::refreshCastCenter, 650);
        handler.postDelayed(this::refreshCastCenter, 1600);
        handler.postDelayed(this::refreshCastCenter, 3000);
    }

    /** v20.26: desktop cast-center audio output switch. */
    private void chooseCcAudio(AudioOutputs.Out o) {
        if (o == null) return;
        AudioOutputs.remember(this, o);
        Toast.makeText(this, "声音输出 → " + o.label, Toast.LENGTH_SHORT).show();
        final WmClient c = ccWm();
        c.post(() -> {
            boolean ok = AudioOutputs.apply(c, o);
            runOnUiThread(() -> {
                if (!ok) Toast.makeText(this, "声音输出切换失败（wmd 未响应）", Toast.LENGTH_SHORT).show();
                refreshCastCenter();
            });
        });
    }

    private String castLabelFor(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        try {
            PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable ignored) {
            return pkg;
        }
    }

    private void styleCastChip(TextView v, boolean on) {
        if (v == null) return;
        v.setTextColor(on ? Color.WHITE : theme.text);
        v.setBackground(on ? roundedFill(theme.accent, 10)
                : tapBackground(theme.field, theme.hover, 10));
        v.setTypeface(Typeface.create(on ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
    }

    private TextView castChip(String text, Runnable click) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(theme.text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12));
        v.setGravity(Gravity.CENTER);
        v.setPadding(dp(10), dp(7), dp(10), dp(7));
        v.setBackground(tapBackground(theme.field, theme.hover, 10));
        v.setOnClickListener(x -> click.run());
        return v;
    }

    private View castDivider() {
        View d = new View(this);
        d.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.setMargins(0, dp(8), 0, dp(8));
        d.setLayoutParams(lp);
        return d;
    }

    private TextView castSection(String text) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(theme.textFaint);
        v.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        v.setPadding(dp(2), dp(6), 0, dp(4));
        return v;
    }

    private View buildCastCenterView() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        final int maxH = Math.min(Math.round(size.y * 0.74f), dp(620));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(12), dp(14), dp(12));

        // header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(this);
        title.setText("投屏中心");
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15.5f));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(castChip("收起 ▸", this::dismissPopups));
        panel.addView(header);

        ccStatus = new TextView(this);
        ccStatus.setTextColor(theme.textDim);
        ccStatus.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        ccStatus.setPadding(0, dp(4), 0, dp(4));
        panel.addView(ccStatus);

        // mode
        panel.addView(castSection("模式"));
        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        ccModeTv = castChip("TV 模式（桌面）", () -> {
            final WmClient c = ccWm();
            c.post(() -> c.castMode("tv"));
            Toast.makeText(this, "正在切换到 TV 模式（桌面）…", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        ccModeMirror = castChip("镜像模式（手机画面）", () -> {
            final WmClient c = ccWm();
            c.post(() -> c.castMode("mirror"));
            Toast.makeText(this, "正在切换到镜像模式（手机画面）…", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        LinearLayout.LayoutParams lm = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lm.rightMargin = dp(5);
        modeRow.addView(ccModeTv, lm);
        modeRow.addView(ccModeMirror, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(modeRow);

        // v20.23: external display rotation 0/90/180/270 (display-level, persisted by wmd).
        panel.addView(castSection("外接屏旋转"));
        LinearLayout ccRotRow = new LinearLayout(this);
        ccRotRow.setOrientation(LinearLayout.HORIZONTAL);
        final int[] ccRots = {0, 90, 180, 270};
        ccRotChips = new TextView[ccRots.length];
        for (int k = 0; k < ccRots.length; k++) {
            final int deg = ccRots[k];
            TextView b = castChip(deg + "°", () -> {
                final WmClient c = ccWm();
                c.post(() -> {
                    final String r = c.tvRot(deg);
                    runOnUiThread(() -> Toast.makeText(this,
                            r != null ? "外接屏旋转 " + deg + "°" : "外接屏旋转失败：wmd 未响应",
                            Toast.LENGTH_SHORT).show());
                });
                ccRefreshSoon();
            });
            ccRotChips[k] = b;
            LinearLayout.LayoutParams lr = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (k < ccRots.length - 1) lr.rightMargin = dp(5);
            ccRotRow.addView(b, lr);
        }
        panel.addView(ccRotRow);

        // resolution + dpi
        panel.addView(castSection("外接显示（分辨率 / DPI）"));
        LinearLayout ddRow = new LinearLayout(this);
        ddRow.setOrientation(LinearLayout.HORIZONTAL);
        ccResBtn = castChip("分辨率 ▾", () -> {
            if (ccResDrop == null) return;
            ccResDrop.setVisibility(ccResDrop.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            if (ccDpiDrop != null) ccDpiDrop.setVisibility(View.GONE);
        });
        ccDpiBtn = castChip("DPI ▾", () -> {
            if (ccDpiDrop == null) return;
            ccDpiDrop.setVisibility(ccDpiDrop.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            if (ccResDrop != null) ccResDrop.setVisibility(View.GONE);
        });
        LinearLayout.LayoutParams l1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        l1.rightMargin = dp(5);
        ddRow.addView(ccResBtn, l1);
        ddRow.addView(ccDpiBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(ddRow);

        ccResDrop = new LinearLayout(this);
        ccResDrop.setOrientation(LinearLayout.VERTICAL);
        ccResDrop.setVisibility(View.GONE);
        final int[][] resSpecs = {{3840, 2160}, {2560, 1440}, {2160, 1440}, {1920, 1080},
                {1680, 1050}, {1600, 1200}, {1280, 800}, {1280, 720}, {1024, 768}};
        for (int[] spec : resSpecs) {
            TextView b = castChip(spec[0] + "×" + spec[1], () -> {
                final WmClient c = ccWm();
                final int w = spec[0], h = spec[1];
                c.post(() -> c.tvSize(w, h));
                ccResDrop.setVisibility(View.GONE);
                Toast.makeText(this, "外接屏分辨率 → " + w + "×" + h, Toast.LENGTH_SHORT).show();
                ccRefreshSoon();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(4);
            ccResDrop.addView(b, lp);
        }
        panel.addView(ccResDrop);

        ccDpiDrop = new LinearLayout(this);
        ccDpiDrop.setOrientation(LinearLayout.VERTICAL);
        ccDpiDrop.setVisibility(View.GONE);
        final int[] dpiSpecs = {160, 200, 213, 240, 280, 320, 400, 480};
        for (int dpi : dpiSpecs) {
            TextView b = castChip("DPI " + dpi, () -> {
                final WmClient c = ccWm();
                final int d = dpi;
                c.post(() -> c.tvDpi(d));
                ccDpiDrop.setVisibility(View.GONE);
                Toast.makeText(this, "外接屏 DPI → " + d, Toast.LENGTH_SHORT).show();
                ccRefreshSoon();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(4);
            ccDpiDrop.addView(b, lp);
        }
        panel.addView(ccDpiDrop);

        // v20.26: audio output switch (phone speaker / HDMI / USB / Bluetooth / wired)
        panel.addView(castDivider());
        panel.addView(castSection("声音输出（手机扬声器 / 显示器 / 蓝牙等）"));
        ccAudioNow = new TextView(this);
        ccAudioNow.setTextColor(theme.textDim);
        ccAudioNow.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        ccAudioNow.setPadding(dp(2), dp(2), 0, dp(4));
        panel.addView(ccAudioNow);
        ccAudioChips.clear();
        ccAudioList.clear();
        ccAudioList.addAll(AudioOutputs.list(this));
        String ccAudioSel = AudioOutputs.selectedId(this);
        for (int k = 0; k < ccAudioList.size(); k += 3) {
            LinearLayout ar = new LinearLayout(this);
            ar.setOrientation(LinearLayout.HORIZONTAL);
            int end = Math.min(k + 3, ccAudioList.size());
            for (int j = k; j < end; j++) {
                final AudioOutputs.Out o = ccAudioList.get(j);
                TextView b = castChip(o.label, () -> chooseCcAudio(o));
                styleCastChip(b, o.id.equals(ccAudioSel));
                ccAudioChips.add(b);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                if (j < end - 1) lp.rightMargin = dp(5);
                ar.addView(b, lp);
            }
            LinearLayout.LayoutParams lpRow = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lpRow.topMargin = dp(4);
            panel.addView(ar, lpRow);
        }
        TextView ccAudioHint = new TextView(this);
        ccAudioHint.setText("蓝牙 / 有线耳机 / USB 音频设备只列出当前已连接项；重新打开面板可刷新设备列表。");
        ccAudioHint.setTextColor(theme.textFaint);
        ccAudioHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        ccAudioHint.setPadding(0, dp(4), 0, 0);
        panel.addView(ccAudioHint);

        // fit
        panel.addView(castDivider());
        LinearLayout fitRow = new LinearLayout(this);
        fitRow.setOrientation(LinearLayout.HORIZONTAL);
        fitRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView fitLabel = new TextView(this);
        fitLabel.setText("视频去黑边（自动识别视频区域）");
        fitLabel.setTextColor(theme.text);
        fitLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        fitRow.addView(fitLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ccFitBtn = castChip("关", () -> {
            boolean next = ccState == null || !ccState.fit;
            final WmClient c = ccWm();
            c.post(() -> c.tvFit(next));
            Toast.makeText(this, next ? "已开启智能去黑边" : "已关闭去黑边", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        fitRow.addView(ccFitBtn);
        panel.addView(fitRow);

        // v20.29: touch click-assist (small icons get a ~22dp snapping halo)
        panel.addView(castDivider());
        LinearLayout taRow = new LinearLayout(this);
        taRow.setOrientation(LinearLayout.HORIZONTAL);
        taRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView taLabel = new TextView(this);
        taLabel.setText("触控辅助（小图标点击容错）");
        taLabel.setTextColor(theme.text);
        taLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        taRow.addView(taLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ccTouchAssist = castChip("关", () -> {
            boolean next = !TouchAssist.isEnabled(this);
            TouchAssist.setEnabled(this, next);
            Toast.makeText(this, next
                            ? "触控辅助已开启：点击小控件附近会自动吸附（不改分辨率/DPI）"
                            : "触控辅助已关闭", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        taRow.addView(ccTouchAssist);
        panel.addView(taRow);
        TextView taHint = new TextView(this);
        taHint.setText("不改变分辨率/DPI：点击落在小控件附近约 22dp 内会吸附到控件中心；拖动/长按/多指不受影响。");
        taHint.setTextColor(theme.textFaint);
        taHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        taHint.setPadding(0, dp(4), 0, 0);
        panel.addView(taHint);

        // v20.30: floating phone-screen mirror window on the external desktop
        panel.addView(castDivider());
        LinearLayout mwRow = new LinearLayout(this);
        mwRow.setOrientation(LinearLayout.HORIZONTAL);
        mwRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView mwLabel = new TextView(this);
        mwLabel.setText("手机屏幕镜像窗口（悬浮窗）");
        mwLabel.setTextColor(theme.text);
        mwLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        mwRow.addView(mwLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ccMirrorWin = castChip("关", () -> {
            boolean next = ccState == null || !ccState.mirrorWin;
            final WmClient c = ccWm();
            c.post(() -> c.mirrorWindow(next));
            Toast.makeText(this, next
                    ? "手机屏幕镜像窗口：已开启（仅 TV 模式桌面显示）"
                    : "手机屏幕镜像窗口：已关闭", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        mwRow.addView(ccMirrorWin);
        panel.addView(mwRow);
        TextView mwHint = new TextView(this);
        mwHint.setText("把手机屏幕画面镜像成一个可拖动/缩放的外接桌面悬浮窗口，窗口内可直接轻触操作手机；仅 TV 模式显示，右上角 ✕ 关闭。");
        mwHint.setTextColor(theme.textFaint);
        mwHint.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        mwHint.setPadding(0, dp(4), 0, 0);
        panel.addView(mwHint);

        // burn-in shield
        panel.addView(castDivider());
        panel.addView(castSection("手机屏幕防烧屏（TV 模式）"));
        LinearLayout burnRow = new LinearLayout(this);
        burnRow.setOrientation(LinearLayout.HORIZONTAL);
        ccBurnShade = castChip("黑幕（轻触唤醒）", () -> {
            PhoneCastBar.toggleBurnShadeFromMenu();
            ccRefreshSoon();
        });
        ccPanelBtn = castChip("熄灭手机面板", () -> {
            boolean pOff = ccState != null && ccState.panel == 0;
            final WmClient c = ccWm();
            c.post(() -> c.screen(pOff));
            Toast.makeText(this, pOff ? "已点亮手机面板" : "已熄灭手机面板", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        LinearLayout.LayoutParams lb1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lb1.rightMargin = dp(5);
        burnRow.addView(ccBurnShade, lb1);
        burnRow.addView(ccPanelBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(burnRow);
        ccAutoBtn = castChip("闲置自动黑幕：关", () -> {
            PhoneCastBar.cycleAutoBurnFromMenu();
            ccRefreshSoon();
        });
        LinearLayout.LayoutParams la = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        la.topMargin = dp(5);
        panel.addView(ccAutoBtn, la);

        // keyboard/mouse focus
        panel.addView(castDivider());
        panel.addView(castSection("键鼠焦点（鼠标 / 键盘跟随）"));
        LinearLayout focusRow = new LinearLayout(this);
        focusRow.setOrientation(LinearLayout.HORIZONTAL);
        ccFocusPhone = castChip("手机屏幕", () -> {
            if (!PhoneCastBar.focusSetting(0)) {
                final WmClient c = ccWm();
                c.post(() -> c.focusAny(0));
            }
            Toast.makeText(this, "键鼠与物理鼠标 → 手机屏幕", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        ccFocusExt = castChip("外接显示器", () -> {
            int ext = ccState == null ? -1 : ccState.ext;
            if (!PhoneCastBar.focusSetting(ext)) {
                final WmClient c = ccWm();
                c.post(() -> c.focusAny(ext));
            }
            Toast.makeText(this, "键鼠焦点 → 外接显示器（系统原生鼠标）", Toast.LENGTH_SHORT).show();
            ccRefreshSoon();
        });
        LinearLayout.LayoutParams lf1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lf1.rightMargin = dp(5);
        focusRow.addView(ccFocusPhone, lf1);
        focusRow.addView(ccFocusExt, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(focusRow);

        // app switching
        panel.addView(castDivider());
        panel.addView(castSection("App 切换（手机 ⇄ 外接屏）"));
        ccPhoneLabel = new TextView(this);
        ccPhoneLabel.setTextColor(theme.textDim);
        ccPhoneLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        ccPhoneLabel.setPadding(dp(2), dp(2), 0, dp(4));
        panel.addView(ccPhoneLabel);
        ccCastBtn = castChip("把手机当前 App 投到外接屏…", () -> {
            if (ccCastModeRow == null) return;
            ccCastModeRow.setVisibility(ccCastModeRow.getVisibility() == View.VISIBLE
                    ? View.GONE : View.VISIBLE);
        });
        panel.addView(ccCastBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ccCastModeRow = new LinearLayout(this);
        ccCastModeRow.setOrientation(LinearLayout.HORIZONTAL);
        ccCastModeRow.setVisibility(View.GONE);
        final String[] modeLabels = {"窗口", "最大化", "全屏", "竖屏全屏"};
        final String[] modeIds = {"window", "max", "full", "pfull"};
        for (int k = 0; k < modeIds.length; k++) {
            final String m = modeIds[k];
            TextView b = castChip(modeLabels[k], () -> {
                Object tag = ccCastBtn == null ? null : ccCastBtn.getTag();
                String pkg = tag instanceof String ? (String) tag : null;
                if (pkg == null || pkg.isEmpty()) {
                    Toast.makeText(this, "手机端没有前台应用可投屏", Toast.LENGTH_SHORT).show();
                    return;
                }
                final WmClient c = ccWm();
                c.post(() -> {
                    String r = c.castApp(pkg);
                    runOnUiThread(() -> {
                        if (r != null && r.startsWith("OK ")) castAppFromPhone(pkg, m);
                        else Toast.makeText(this, "投屏失败：" + r, Toast.LENGTH_SHORT).show();
                    });
                });
                dismissPopups();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = k == modeIds.length - 1 ? 0 : dp(4);
            lp.topMargin = dp(5);
            ccCastModeRow.addView(b, lp);
        }
        panel.addView(ccCastModeRow);

        ccExtLabel = new TextView(this);
        ccExtLabel.setTextColor(theme.textDim);
        ccExtLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        ccExtLabel.setPadding(dp(2), dp(8), 0, dp(4));
        panel.addView(ccExtLabel);
        panel.addView(castChip("把外接屏当前 App 切回手机屏", () -> {
            final WmClient c = ccWm();
            c.post(() -> {
                String r = c.pullExtApp();
                runOnUiThread(() -> {
                    if (r == null) Toast.makeText(this, "切回失败：外接屏没有可切回的应用",
                            Toast.LENGTH_SHORT).show();
                    else Toast.makeText(this, "已切回手机屏", Toast.LENGTH_SHORT).show();
                });
            });
            ccRefreshSoon();
        }), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView note = new TextView(this);
        note.setText("这里与手机贴边投屏条打开的是同一套「投屏中心」功能：切换 TV/镜像、改分辨率与 DPI、去黑边、防烧屏、键鼠焦点、手机⇄外接屏 App 互投。");
        note.setTextColor(theme.textFaint);
        note.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        note.setPadding(0, dp(8), 0, 0);
        panel.addView(note);

        ScrollView scroll = new ScrollView(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST));
            }
        };
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(panel);
        return scroll;
    }

    private void applyCcState(String[] top) {
        PhoneCastBar.CastState s = ccState;
        if (s == null) return;
        if (ccStatus != null) {
            ccStatus.setText(("tv".equals(s.mode) ? "TV 模式（桌面）" : "镜像模式（手机画面）")
                    + " · " + s.extW + "×" + s.extH + " @" + s.extDpi + "dpi · 去黑边 "
                    + (s.fit ? "开" : "关"));
        }
        styleCastChip(ccModeTv, "tv".equals(s.mode));
        styleCastChip(ccModeMirror, "mirror".equals(s.mode));
        if (ccRotChips != null) {
            for (int k = 0; k < ccRotChips.length; k++) {
                styleCastChip(ccRotChips[k], s.rot == k * 90);
            }
        }
        if (ccFitBtn != null) {
            ccFitBtn.setText(s.fit ? "开" : "关");
            styleCastChip(ccFitBtn, s.fit);
        }
        if (ccTouchAssist != null) {
            boolean ta = TouchAssist.isEnabled(this);
            ccTouchAssist.setText(ta ? "开" : "关");
            styleCastChip(ccTouchAssist, ta);
        }
        if (ccMirrorWin != null) {
            ccMirrorWin.setText(s.mirrorWin ? "开" : "关");
            styleCastChip(ccMirrorWin, s.mirrorWin);
        }
        if (ccResBtn != null) ccResBtn.setText("分辨率：" + s.extW + "×" + s.extH + " ▾");
        if (ccDpiBtn != null) ccDpiBtn.setText("DPI：" + s.extDpi + " ▾");
        boolean pOff = s.panel == 0;
        if (ccPanelBtn != null) {
            ccPanelBtn.setText(pOff ? "点亮手机面板" : "熄灭手机面板");
            styleCastChip(ccPanelBtn, pOff);
        }
        if (ccBurnShade != null) {
            ccBurnShade.setText(ccShadeOn ? "关闭黑幕" : "黑幕（轻触唤醒）");
            styleCastChip(ccBurnShade, ccShadeOn);
        }
        if (ccAutoBtn != null) {
            int m = PhoneCastBar.autoBurnMin();
            ccAutoBtn.setText("闲置自动黑幕：" + (m <= 0 ? "关" : m + " 分钟"));
            styleCastChip(ccAutoBtn, m > 0);
        }
        boolean fExt = s.focus == s.ext;
        styleCastChip(ccFocusPhone, !fExt && s.focus == 0);
        styleCastChip(ccFocusExt, fExt);
        String phonePkg = top != null && top.length >= 2 ? top[1] : null;
        if (ccPhoneLabel != null) {
            ccPhoneLabel.setText(phonePkg == null || phonePkg.isEmpty()
                    ? "手机前台：—" : "手机前台：" + castLabelFor(phonePkg) + "（" + phonePkg + "）");
        }
        if (ccCastBtn != null) {
            boolean has = phonePkg != null && !phonePkg.isEmpty();
            ccCastBtn.setTag(phonePkg);
            ccCastBtn.setAlpha(has ? 1f : 0.45f);
        }
        if (ccExtLabel != null) {
            ccExtLabel.setText(s.extPkg == null || s.extPkg.isEmpty()
                    ? "外接屏前台：桌面（没有可切回的应用）"
                    : "外接屏前台：" + castLabelFor(s.extPkg) + "（" + s.extPkg + "）");
        }
        String ccAudioSel = AudioOutputs.selectedId(this);
        if (ccAudioNow != null) {
            ccAudioNow.setText("当前输出：" + AudioOutputs.selectedLabel(this, ccAudioList));
        }
        for (int i = 0; i < ccAudioChips.size() && i < ccAudioList.size(); i++) {
            styleCastChip(ccAudioChips.get(i), ccAudioList.get(i).id.equals(ccAudioSel));
        }
    }

    private PopupWindow makePopup(View content) {
        PopupWindow popup = new PopupWindow(content,
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        popup.setBackgroundDrawable(roundedFill(theme.card(), 14));
        popup.setOutsideTouchable(true);
        popup.setElevation(dp(12));
        DexFonts.applyTo(this, content);
        // Every tray flyout is its own window; this one call covers all of them.
        DexCursors.decorate(content);
        return popup;
    }

    /**
     * Show a tray flyout above the taskbar. Blur is applied after the fact
     * because a PopupWindow only owns real WindowManager params once it is on
     * screen — see {@link Glass#apply(Context, PopupWindow, float)}.
     *
     * v20: on the external desktop, if app windows are visible, the flyout is put on
     * screen with the desktop raised as a transparent backdrop: the task stack is saved
     * first and restored when the last flyout closes, so the apps stay visible behind the
     * panel and come back in their original z-order. On MyOS a flyout attached to the
     * desktop task cannot otherwise appear above freeform apps at all.
     */
    private void showTrayPopup(PopupWindow popup, int horizontalGravity) {
        if (popup == null) return;
        popup.setOnDismissListener(() -> {
            if (overlayBackdropActive && !overlayLaunchPending) scheduleOverlayExit();
        });
        cancelScheduledOverlayExit();
        if (!onPhone() && !overlayBackdropActive && CaptionService.hasVisibleApp()) {
            beginOverlayThen(() -> showTrayPopupNow(popup, horizontalGravity));
            return;
        }
        showTrayPopupNow(popup, horizontalGravity);
    }

    private void showTrayPopupNow(PopupWindow popup, int horizontalGravity) {
        // A flyout is anchored to the taskbar, and the taskbar is momentarily
        // absent while the shell rebuilds (a theme change, a density change).
        // Every OTHER caller here is a click on that very bar and cannot see
        // that window — but the notification flyout is also re-opened from a
        // posted notification, which arrives whenever the phone says so.
        if (taskbarView == null || taskbarView.getWindowToken() == null) return;
        // The phone dock is a centred pill, not a full-width bar: an END-
        // anchored flyout would hang off a corner the dock does not reach.
        boolean dock = onPhone();
        int gravity;
        int x, y;
        int gap = dp(8);
        if (dock) {
            gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            x = 0;
            y = bottomChrome() + gap;
        } else {
            switch (taskbarEdge) {
                case DexPrefs.EDGE_TOP:
                    gravity = Gravity.TOP | horizontalGravity;
                    x = gap;
                    y = dp(TASKBAR_DP) + gap;
                    break;
                case DexPrefs.EDGE_LEFT:
                    gravity = Gravity.START | Gravity.BOTTOM;
                    x = dp(TASKBAR_DP) + gap;
                    y = gap;
                    break;
                case DexPrefs.EDGE_RIGHT:
                    gravity = Gravity.END | Gravity.BOTTOM;
                    x = dp(TASKBAR_DP) + gap;
                    y = gap;
                    break;
                default:
                    gravity = Gravity.BOTTOM | horizontalGravity;
                    x = gap;
                    y = dp(TASKBAR_DP) + gap;
                    break;
            }
        }
        popup.showAtLocation(taskbarView, gravity, x, y);
        Glass.apply(this, popup, uiDensity);
    }

    // ── v20: overlay backdrop + stack preservation for desktop flyouts/drawer ──

    private WmClient overlayWm() {
        if (overlayWm == null) overlayWm = new WmClient();
        return overlayWm;
    }

    /**
     * Run {@code show} on the UI thread after the current app stack has been snapshotted
     * and the desktop task raised (with a transparent backdrop when apps were visible).
     */
    private void beginOverlayThen(Runnable show) {
        final int display = getDisplay().getDisplayId();
        overlayWm().post(() -> {
            boolean saved = false;
            try {
                saved = overlayWm().stackSave(display);
            } catch (Throwable ignored) {
            }
            final boolean okSaved = saved;
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                cancelScheduledOverlayExit();
                if (okSaved && CaptionService.hasVisibleApp()) {
                    setOverlayBackdrop(true);
                }
                bringDesktopForward();
                if (show != null) show.run();
            });
        });
    }

    private void setOverlayBackdrop(boolean on) {
        if (rootFrame == null) return;
        if (on) {
            if (overlayBackdropActive) return;
            overlayBackdropActive = true;
            overlaySavedBg = rootFrame.getBackground();
            rootFrame.setBackgroundColor(0x00000000);
            // v20.1: the Activity window itself carries the theme's opaque windowBackground;
            // clearing only the root FrameLayout still leaves an opaque black surface behind
            // the flyout. Make the window transparent too so the apps stay visible behind it.
            try {
                android.view.Window w = getWindow();
                if (w != null) {
                    View decor = w.getDecorView();
                    overlaySavedWindowBg = decor != null ? decor.getBackground() : null;
                    w.setBackgroundDrawable(new ColorDrawable(0x00000000));
                    w.setDimAmount(0f);
                    if (decor != null) decor.setBackgroundColor(0x00000000);
                }
            } catch (Throwable ignored) {
            }
            if (desktopGrid != null) desktopGrid.setVisibility(View.INVISIBLE);
            if (deskTitleView != null) deskTitleView.setVisibility(View.INVISIBLE);
            if (perfGaugeView != null) perfGaugeView.setVisibility(View.INVISIBLE);
        } else {
            if (!overlayBackdropActive) return;
            overlayBackdropActive = false;
            if (overlaySavedBg != null) {
                rootFrame.setBackground(overlaySavedBg);
            } else {
                rootFrame.setBackgroundColor(0xFF101014);
            }
            try {
                android.view.Window w = getWindow();
                if (w != null) {
                    w.setBackgroundDrawable(overlaySavedWindowBg);
                    View decor = w.getDecorView();
                    if (decor != null && overlaySavedWindowBg == null) {
                        decor.setBackground(null);
                    }
                }
            } catch (Throwable ignored) {
            }
            if (desktopGrid != null) desktopGrid.setVisibility(View.VISIBLE);
            if (deskTitleView != null) deskTitleView.setVisibility(View.VISIBLE);
            if (perfGaugeView != null) perfGaugeView.setVisibility(View.VISIBLE);
        }
    }

    private void cancelScheduledOverlayExit() {
        if (overlayExitRunnable != null) {
            handler.removeCallbacks(overlayExitRunnable);
            overlayExitRunnable = null;
        }
    }

    private void scheduleOverlayExit() {
        if (!overlayBackdropActive) return;
        cancelScheduledOverlayExit();
        overlayExitRunnable = () -> {
            overlayExitRunnable = null;
            if (!overlayBackdropActive) return;
            if (popupShowing() || drawerShown || drawerPending || overlayLaunchPending) return;
            endOverlayMode(false);
        };
        handler.postDelayed(overlayExitRunnable, 90);
    }

    /** Restore the saved app stack above the desktop, then put the desktop wallpaper back. */
    private void endOverlayMode(boolean keepNewApp) {
        if (!overlayBackdropActive) return;
        cancelScheduledOverlayExit();
        final int display = getDisplay().getDisplayId();
        final boolean keep = keepNewApp;
        overlayWm().post(() -> {
            try {
                overlayWm().stackRestore(display, keep);
            } catch (Throwable ignored) {
            }
            handler.postDelayed(() -> {
                if (!overlayBackdropActive) return;
                if (!keep && (popupShowing() || drawerShown || drawerPending)) {
                    // The popup is still removing its window when the stack has already been
                    // restored. Retry instead of returning for good: the old code left the
                    // transparent backdrop and hidden desktop stuck until the process died.
                    handler.postDelayed(() -> {
                        if (overlayBackdropActive && !popupShowing() && !drawerShown && !drawerPending) {
                            setOverlayBackdrop(false);
                        }
                    }, 250);
                    return;
                }
                setOverlayBackdrop(false);
            }, 70);
        });
    }

    /** Drop the transparent backdrop without restoring the stack (the desktop stays front). */
    private void abandonOverlayBackdrop() {
        cancelScheduledOverlayExit();
        drawerPending = false;
        overlayLaunchPending = false;
        setOverlayBackdrop(false);
    }

    // ── Open-apps popup: what's running on this display, most recent
    // (topmost) first, each row with a kill button ──
    private void toggleRecentsPopup() {
        if (recentsPopup != null && recentsPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView header = new TextView(this);
        header.setText(getString(R.string.lx_open_apps));
        header.setTextColor(theme.textFaint);
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        header.setPadding(dp(10), dp(4), dp(10), dp(6));
        panel.addView(header);

        final int[] shown = {0};
        for (String pkg : new ArrayList<>(runningPkgs)) {
            AppEntry entry = findByPackage(pkg);
            if (entry == null) continue;
            final AppEntry app = entry;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(10), dp(5), dp(6), dp(5));
            row.setBackground(tapBackground(0x00000000, theme.hover, 9));
            ImageView icon = new ImageView(this);
            icon.setImageDrawable(app.icon);
            row.addView(icon, new LinearLayout.LayoutParams(dp(26), dp(26)));
            TextView label = new TextView(this);
            label.setText(app.label);
            label.setTextColor(theme.text);
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            label.setPadding(dp(10), 0, dp(12), 0);
            row.addView(label, new LinearLayout.LayoutParams(dp(210),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            // kill button: closes the app right here, row disappears
            TextView close = new TextView(this);
            close.setText("✕");
            close.setContentDescription(getString(R.string.lx_close_named, app.label));
            close.setTextColor(theme.textFaint);
            close.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12));
            close.setGravity(Gravity.CENTER);
            close.setBackground(tapBackground(0x00000000, 0xFFE81123, 12));
            row.addView(close, new LinearLayout.LayoutParams(dp(28), dp(28)));
            close.setOnClickListener(v -> {
                // v20.23: standalone devices have no PC request pump — go through wmd
                // directly (same as the taskbar menu), falling back to the PC queue only
                // when no live desktop task is known.
                if (!CaptionService.closePkg(pkg)) RequestProvider.enqueue("close", pkg);
                appClosedLocally(pkg);
                panel.removeView(row);
                if (--shown[0] <= 0) dismissPopups();
            });
            row.setOnClickListener(v -> {
                dismissPopups();
                launch(app); // relaunch = refocus
            });
            panel.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            shown[0]++;
        }
        if (shown[0] == 0) {
            TextView empty = new TextView(this);
            empty.setText(getString(R.string.lx_nothing_open));
            empty.setTextColor(theme.textFaint);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
            empty.setPadding(dp(10), dp(4), dp(10), dp(8));
            panel.addView(empty);
        }
        recentsPopup = makePopup(panel);
        showTrayPopup(recentsPopup, Gravity.START);
    }

    // ── Calendar popup: current month, today highlighted ──
    private void toggleCalendarPopup() {
        if (calendarPopup != null && calendarPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        calendarPopup = makePopup(buildCalendarView());
        showTrayPopup(calendarPopup, Gravity.END);
    }

    private View buildCalendarView() {
        Locale locale = Locale.getDefault();
        Calendar now = Calendar.getInstance();
        int today = now.get(Calendar.DAY_OF_MONTH);
        // v20.20: Chinese lunar calendar — every cell shows the Gregorian day on top and the
        // lunar day beneath (初一 shows the lunar month name, leap months prefixed 闰); the
        // header carries the sexagenary year and today's lunar date. Values come from the
        // platform's ICU ChineseCalendar (see LunarDate) — no bundled tables.
        int cellW = dp(36);
        int cellH = dp(44);

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(12), dp(14), dp(12));

        TextView title = new TextView(this);
        title.setText(new SimpleDateFormat("yyyy年M月", locale).format(now.getTime()));
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(4), 0, 0, dp(2));
        panel.addView(title);

        LunarDate ldToday = LunarDate.of(now.getTime());
        TextView lunarToday = new TextView(this);
        lunarToday.setText(ldToday == null ? "" : "农历" + ldToday.full() + " · " + ldToday.zodiac() + "年");
        lunarToday.setTextColor(theme.accent);
        lunarToday.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        lunarToday.setPadding(dp(4), 0, 0, dp(8));
        panel.addView(lunarToday);

        LinearLayout week = new LinearLayout(this);
        week.setOrientation(LinearLayout.HORIZONTAL);
        for (String wd : new String[]{"一", "二", "三", "四", "五", "六", "日"}) {
            TextView head = new TextView(this);
            head.setText(wd);
            head.setTextColor(theme.textFaint);
            head.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
            head.setGravity(Gravity.CENTER);
            week.addView(head, new LinearLayout.LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        panel.addView(week);

        Calendar first = (Calendar) now.clone();
        first.set(Calendar.DAY_OF_MONTH, 1);
        int offset = (first.get(Calendar.DAY_OF_WEEK) + 5) % 7; // Monday-start
        int days = now.getActualMaximum(Calendar.DAY_OF_MONTH);

        LinearLayout row = null;
        for (int slot = 0; slot < offset + days; slot++) {
            if (slot % 7 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                panel.addView(row);
            }
            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            if (slot >= offset) {
                int day = slot - offset + 1;
                TextView dayCell = new TextView(this);
                dayCell.setGravity(Gravity.CENTER);
                dayCell.setText(String.valueOf(day));
                dayCell.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
                if (day == today) {
                    dayCell.setTextColor(Color.WHITE);
                    dayCell.setTypeface(Typeface.DEFAULT_BOLD);
                    GradientDrawable dot = new GradientDrawable();
                    dot.setColor(theme.accent);
                    dot.setCornerRadius(dp(13));
                    dayCell.setBackground(dot);
                } else {
                    dayCell.setTextColor(theme.textDim);
                }
                cell.addView(dayCell, new LinearLayout.LayoutParams(dp(26), dp(26)));

                Calendar dayCal = (Calendar) first.clone();
                dayCal.set(Calendar.DAY_OF_MONTH, day);
                LunarDate ld = LunarDate.of(dayCal.getTime());
                TextView lunarCell = new TextView(this);
                lunarCell.setGravity(Gravity.CENTER);
                lunarCell.setText(ld == null ? "" : ld.cellLabel());
                lunarCell.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(8.5f));
                lunarCell.setTextColor(day == today ? theme.text : theme.textFaint);
                lunarCell.setSingleLine(true);
                cell.addView(lunarCell, new LinearLayout.LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            row.addView(cell, new LinearLayout.LayoutParams(cellW, cellH));
        }
        return panel;
    }

    // ── Tray: battery pill + info flyout ──

    /** Reflect the PC window's fullscreen state on the tray toggle glyph. */
    private void setPcFullscreen(boolean on) {
        pcFullscreen = on;
        if (fsButton != null) {
            fsButton.setText(on ? "❐" : "⛶");
            fsButton.setContentDescription(getString(
                    on ? R.string.lx_exit_fullscreen : R.string.lx_fullscreen));
        }
    }

    private int batteryPercent() {
        int level = lastBattery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = lastBattery.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        return scale > 0 && level >= 0 ? 100 * level / scale : 0;
    }

    private boolean isCharging() {
        int status = lastBattery.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
    }

    private void updateBatteryPill() {
        if (batteryPill == null) return;
        if (lastBattery == null) {
            batteryPill.setText("🔋 —");
            return;
        }
        // Narrow tray: the battery glyph is the first thing to go. The number
        // is what the pill is for, and charging still shows as ⚡.
        batteryPill.setText((compact || taskbarVertical)
                ? (isCharging() ? "⚡" : "") + batteryPercent() + "%"
                : (isCharging() ? "⚡ " : "🔋 ") + batteryPercent() + "%");
    }

    private void toggleBatteryPopup() {
        if (batteryPopup != null && batteryPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        batteryPopup = makePopup(buildBatteryView());
        showTrayPopup(batteryPopup, Gravity.END);
    }

    private void addInfoRow(LinearLayout panel, String emoji, String label, String value) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(5), 0, dp(5));
        TextView icon = new TextView(this);
        icon.setText(emoji);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12));
        icon.setPadding(0, 0, dp(10), 0);
        row.addView(icon);
        TextView lab = new TextView(this);
        lab.setText(label);
        lab.setTextColor(theme.textDim);
        lab.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        row.addView(lab, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView val = new TextView(this);
        val.setText(value);
        val.setTextColor(theme.text);
        val.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        val.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        row.addView(val);
        panel.addView(row, new LinearLayout.LayoutParams(dp(250),
                ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private View buildBatteryView() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), dp(14), dp(18), dp(12));
        int pct = lastBattery != null ? batteryPercent() : 0;

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView pctView = new TextView(this);
        pctView.setText(pct + "%");
        pctView.setTextColor(theme.text);
        pctView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(20));
        pctView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        head.addView(pctView);
        if (lastBattery != null && isCharging()) {
            TextView chip = new TextView(this);
            chip.setText("⚡ " + getString(R.string.lx_charging));
            chip.setTextColor(theme.positive);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
            chip.setBackground(roundedFill(0x2E22C55E, 9));
            chip.setPadding(dp(8), dp(3), dp(8), dp(3));
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chipLp.leftMargin = dp(10);
            head.addView(chip, chipLp);
        }
        panel.addView(head);

        // charge level bar — weights carve the green fill out of the track
        LinearLayout level = new LinearLayout(this);
        level.setOrientation(LinearLayout.HORIZONTAL);
        level.setBackground(roundedFill(theme.divider, 3));
        View fill = new View(this);
        fill.setBackground(roundedFill(0xFF22c55e, 3));
        level.addView(fill, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(pct, 2)));
        level.addView(new View(this), new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 100 - Math.max(pct, 2)));
        LinearLayout.LayoutParams levelLp = new LinearLayout.LayoutParams(dp(250), dp(6));
        levelLp.topMargin = dp(10);
        levelLp.bottomMargin = dp(12);
        panel.addView(level, levelLp);

        String plug = "—", temp = "—", volt = "—", health = "—", tech = "—";
        if (lastBattery != null) {
            switch (lastBattery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)) {
                case BatteryManager.BATTERY_PLUGGED_AC: plug = "AC"; break;
                case BatteryManager.BATTERY_PLUGGED_USB: plug = "USB"; break;
                case BatteryManager.BATTERY_PLUGGED_WIRELESS: plug = "Wireless"; break;
                case 8: plug = "Dock"; break; // BATTERY_PLUGGED_DOCK, API 33
                default: plug = "None";
            }
            int t = lastBattery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
            if (t != Integer.MIN_VALUE) temp = String.format(Locale.US, "%.1f °C", t / 10f);
            int v = lastBattery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
            if (v > 0) volt = String.format(Locale.US, "%.2f V", v / 1000f);
            switch (lastBattery.getIntExtra(BatteryManager.EXTRA_HEALTH, 0)) {
                case BatteryManager.BATTERY_HEALTH_GOOD: health = "GOOD"; break;
                case BatteryManager.BATTERY_HEALTH_OVERHEAT: health = "OVERHEAT"; break;
                case BatteryManager.BATTERY_HEALTH_DEAD: health = "DEAD"; break;
                case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: health = "OVER VOLTAGE"; break;
                case BatteryManager.BATTERY_HEALTH_COLD: health = "COLD"; break;
                case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: health = "FAILURE"; break;
                default: health = "UNKNOWN";
            }
            String technology = lastBattery.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
            if (technology != null && !technology.isEmpty()) tech = technology;
        }
        String current = "—";
        try {
            BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
            int now = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            if (now != Integer.MIN_VALUE) {
                // reported in µA on most devices, already-mA on a few
                current = (Math.abs(now) >= 5000 ? now / 1000 : now) + " mA";
            }
        } catch (Exception ignored) {
        }

        addInfoRow(panel, "🔌", getString(R.string.lx_plug_type), plug);
        addInfoRow(panel, "🌡", getString(R.string.lx_temperature), temp);
        addInfoRow(panel, "⚡", getString(R.string.lx_voltage), volt);
        addInfoRow(panel, "🔁", getString(R.string.lx_current), current);
        addInfoRow(panel, "💚", getString(R.string.lx_health), health);
        addInfoRow(panel, "🔬", getString(R.string.lx_technology), tech);
        // v20.27: 充电分离 (bypass charging) is a MyOS feature gated by
        // ro.vendor.feature.zte_feature_separation_charger; its state lives in
        // Settings.Global (charge_separation_switch / _function + the auto thresholds the
        // z50u_charge_separation module watches). Show the section only where the keys or
        // the feature property exist, and write the same values the dedicated tile app does.
        if (chargeSepSupported()) {
            View sep = new View(this);
            sep.setBackgroundColor(theme.divider);
            LinearLayout.LayoutParams sepLp = new LinearLayout.LayoutParams(dp(250), dp(1));
            sepLp.topMargin = dp(12);
            sepLp.bottomMargin = dp(10);
            panel.addView(sep, sepLp);
            panel.addView(buildChargeSepSection());
        }
        return panel;
    }

    // ── v20.27: 充电分离 (bypass charging) inside the battery flyout ──

    private static final String CS_SWITCH = "charge_separation_switch";
    private static final String CS_FUNCTION = "charge_separation_function";
    private static final String CS_AUTO = "charge_sep_auto";
    private static final String CS_HIGH = "charge_sep_high";
    private static final String CS_LOW = "charge_sep_low";

    private int globalInt(String key, int def) {
        try {
            return Settings.Global.getInt(getContentResolver(), key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    /** Feature detection: MyOS exposes these Settings.Global keys only when supported. */
    private boolean chargeSepSupported() {
        try {
            String fn = Settings.Global.getString(getContentResolver(), CS_FUNCTION);
            String sw = Settings.Global.getString(getContentResolver(), CS_SWITCH);
            if (fn != null || sw != null) return true;
        } catch (Throwable ignored) {
        }
        try {
            Process p = new ProcessBuilder("/system/bin/getprop",
                    "ro.vendor.feature.zte_feature_separation_charger")
                    .redirectErrorStream(true).start();
            String out = "";
            try (java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) out += line.trim();
            }
            p.waitFor();
            return "true".equalsIgnoreCase(out.trim());
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean chargeSepWriteInt(String key, int value) {
        try {
            Settings.Global.putInt(getContentResolver(), key, value);
            return true;
        } catch (SecurityException e) {
            Toast.makeText(this, "写入设置失败：需要 WRITE_SECURE_SETTINGS 权限", Toast.LENGTH_LONG).show();
            return false;
        } catch (Throwable t) {
            Toast.makeText(this, "写入设置失败：" + t, Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    private TextView chargeSepChip(String text, Runnable onClick) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(theme.text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(8), dp(6), dp(8), dp(6));
        b.setBackground(tapBackground(theme.field, theme.hover, 9));
        b.setOnClickListener(v -> onClick.run());
        return b;
    }

    /** v20.27: 充电分离 controls — switch, auto-threshold toggle and high/low steppers. */
    private View buildChargeSepSection() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setLayoutParams(new LinearLayout.LayoutParams(dp(250),
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView head = new TextView(this);
        head.setText("充电分离（直充供电）");
        head.setTextColor(theme.text);
        head.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        head.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        box.addView(head);

        final TextView status = new TextView(this);
        status.setTextColor(theme.textDim);
        status.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        status.setPadding(0, dp(3), 0, dp(6));
        box.addView(status);

        final Runnable[] refresh = new Runnable[1];
        final TextView toggle = chargeSepChip("", null);
        final TextView auto = chargeSepChip("", null);
        final TextView hiVal = new TextView(this);
        final TextView loVal = new TextView(this);

        toggle.setOnClickListener(v -> {
            boolean on = globalInt(CS_SWITCH, 0) == 1;
            if (!on) {
                boolean plugged = lastBattery != null
                        && lastBattery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
                int pct = batteryPercent();
                if (!plugged) {
                    Toast.makeText(this, "请先连接充电器再开启充电分离", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (pct >= 0 && pct < 20) {
                    Toast.makeText(this, "电量低于 20%，暂不能开启充电分离", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (chargeSepWriteInt(CS_FUNCTION, 3) && chargeSepWriteInt(CS_SWITCH, 1)) {
                    Toast.makeText(this, "充电分离已开启", Toast.LENGTH_SHORT).show();
                }
            } else {
                if (chargeSepWriteInt(CS_SWITCH, 0) && chargeSepWriteInt(CS_FUNCTION, -3)) {
                    Toast.makeText(this, "充电分离已关闭", Toast.LENGTH_SHORT).show();
                }
            }
            refresh[0].run();
        });
        auto.setOnClickListener(v -> {
            boolean on = globalInt(CS_AUTO, 1) != 0;
            if (chargeSepWriteInt(CS_AUTO, on ? 0 : 1)) {
                Toast.makeText(this, on ? "自动阈值切换已关闭" : "自动阈值切换已开启",
                        Toast.LENGTH_SHORT).show();
            }
            refresh[0].run();
        });

        box.addView(chargeSepLine("充电分离", toggle));
        box.addView(chargeSepLine("自动阈值切换", auto));

        LinearLayout hiRow = chargeSepStepperRow("高阈值（达到后开启）", hiVal, delta -> {
            int high = globalInt(CS_HIGH, 80);
            int low = globalInt(CS_LOW, 60);
            int next = Math.max(21, Math.min(100, high + delta));
            if (next <= low) next = Math.min(100, low + 1);
            chargeSepWriteInt(CS_HIGH, next);
            refresh[0].run();
        });
        box.addView(hiRow);
        LinearLayout loRow = chargeSepStepperRow("低阈值（低于后恢复）", loVal, delta -> {
            int high = globalInt(CS_HIGH, 80);
            int low = globalInt(CS_LOW, 60);
            int next = Math.max(20, Math.min(99, low + delta));
            if (next >= high) next = high - 1;
            if (next < 20) next = 20;
            chargeSepWriteInt(CS_LOW, next);
            refresh[0].run();
        });
        box.addView(loRow);

        refresh[0] = () -> {
            boolean on = globalInt(CS_SWITCH, 0) == 1;
            boolean autoOn = globalInt(CS_AUTO, 1) != 0;
            int high = Math.max(21, Math.min(100, globalInt(CS_HIGH, 80)));
            int low = Math.max(20, Math.min(99, globalInt(CS_LOW, 60)));
            boolean plugged = lastBattery != null
                    && lastBattery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
            int pct = batteryPercent();
            toggle.setText(on ? "已开启 ✓" : "已关闭");
            toggle.setTextColor(on ? theme.positive : theme.text);
            auto.setText(autoOn ? "已开启" : "已关闭");
            auto.setTextColor(autoOn ? theme.accent : theme.textDim);
            hiVal.setText(high + "%");
            loVal.setText(low + "%");
            StringBuilder sb = new StringBuilder();
            sb.append(plugged ? "已连接充电器" : "未连接充电器");
            if (pct >= 0) sb.append(" · 电量 ").append(pct).append("%");
            sb.append(" · ");
            sb.append(autoOn ? ("自动 ≥" + high + "% 开启 / ≤" + low + "% 恢复") : "仅手动开关");
            status.setText(sb.toString());
        };
        refresh[0].run();
        return box;
    }

    private LinearLayout chargeSepLine(String label, View control) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(5), 0, dp(5));
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(theme.textDim);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(control, new LinearLayout.LayoutParams(dp(78),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private LinearLayout chargeSepStepperRow(String label, TextView value,
                                             java.util.function.IntConsumer onStep) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(3), 0, dp(3));
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(theme.textDim);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11f));
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView minus = chargeSepChip("−", () -> onStep.accept(-5));
        value.setTextColor(theme.text);
        value.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        value.setGravity(Gravity.CENTER);
        TextView plus = chargeSepChip("+", () -> onStep.accept(5));
        row.addView(minus, new LinearLayout.LayoutParams(dp(34), dp(32)));
        row.addView(value, new LinearLayout.LayoutParams(dp(46), dp(32)));
        row.addView(plus, new LinearLayout.LayoutParams(dp(34), dp(32)));
        return row;
    }

    // ── Tray: quick-settings flyout (DeX-style toggle tiles) ──

    /** Read a Settings.Global int as a boolean, permission-free. */
    private boolean globalSettingOn(String key) {
        try {
            return android.provider.Settings.Global.getInt(
                    getContentResolver(), key, 0) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean locationOn() {
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
                return lm.isLocationEnabled();
            }
            return android.provider.Settings.Secure.getInt(getContentResolver(),
                    android.provider.Settings.Secure.LOCATION_MODE, 0) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void setTorch(boolean on) {
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                if (Boolean.TRUE.equals(cm.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) {
                    cm.setTorchMode(id, on);
                    return;
                }
            }
            Toast.makeText(this, getString(R.string.lx_no_flash), Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.lx_torch_unavailable),
                    Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * The phone's own panel, on or off, without disturbing the desktop.
     *
     * The desktop is on a virtual display with a power state of its own and no keyguard,
     * so darkening the phone costs the session nothing — no pause, no reconnect, and none
     * of what the Lock tile beside it brings with it (sleep, keyguard, always-on clock).
     *
     * Straight to the window daemon rather than through the PC's request queue: the work
     * is a framework call the daemon already holds the authority for, and 7191 answers in
     * well under a millisecond. The panel comes back by itself if anything wakes the
     * device, and the daemon restores it if the session ends while it is dark.
     */
    private void setPhoneScreen(boolean on) {
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        phoneScreenOn = on;
        PhoneCastBar.panelOff = !on;
        client.post(() -> {
            if (client.screen(on)) return;
            runOnUiThread(() -> {
                // Nothing moved, so the next tray build must not claim it did.
                phoneScreenOn = !on;
                PhoneCastBar.panelOff = on;
                Toast.makeText(this, getString(R.string.lx_cannot_screen),
                        Toast.LENGTH_SHORT).show();
            });
        });
    }

    /**
     * Framework icon by internal name(s) with a public-resource fallback —
     * quick-settings art (wifi/signal/flashlight) is not in android.R, but
     * loading it by name works on every device tried; tiles fall back to a
     * text glyph when neither resolves.
     */
    private Drawable sysIcon(String[] internalNames, int fallbackRes) {
        for (String name : internalNames) {
            try {
                int id = getResources().getIdentifier(name, "drawable", "android");
                if (id != 0) {
                    Drawable d = getResources().getDrawable(id, getTheme());
                    if (d != null) return d;
                }
            } catch (Exception ignored) {
            }
        }
        try {
            if (fallbackRes != 0) return getResources().getDrawable(fallbackRes, getTheme());
        } catch (Exception ignored) {
        }
        return null;
    }

    private void styleQsCircle(View circle, View iconView, boolean on) {
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(on ? theme.accent : theme.field);
        circle.setBackground(bg);
        int tint = on ? 0xFFFFFFFF : theme.text;
        if (iconView instanceof ImageView) {
            ((ImageView) iconView).setColorFilter(tint);
        } else if (iconView instanceof TextView) {
            ((TextView) iconView).setTextColor(tint);
        }
    }

    /**
     * One quick-settings tile: circular icon (white fill when active) over a
     * label. Toggling restyles optimistically; real state is re-read the next
     * time the panel opens (svc commands land within a poll period). Tiles
     * with toggles=false (Lock) fire the action without flipping visuals.
     */
    private View qsTile(String label, Drawable icon, String glyph,
                        boolean initialOn, boolean toggles, Consumer<Boolean> action) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(dp(4), dp(8), dp(4), dp(8));
        tile.setBackground(tapBackground(0x00000000, theme.hover, 14));

        FrameLayout circle = new FrameLayout(this);
        View iconView;
        if (icon != null) {
            ImageView iv = new ImageView(this);
            iv.setImageDrawable(icon);
            int p = dp(11);
            iv.setPadding(p, p, p, p);
            iconView = iv;
        } else {
            TextView tv = new TextView(this);
            tv.setText(glyph);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(16));
            tv.setGravity(Gravity.CENTER);
            iconView = tv;
        }
        circle.addView(iconView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        tile.addView(circle, new LinearLayout.LayoutParams(dp(46), dp(46)));

        TextView lab = new TextView(this);
        lab.setText(label);
        lab.setTextColor(theme.textDim);
        lab.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        lab.setGravity(Gravity.CENTER_HORIZONTAL);
        lab.setSingleLine(true);
        lab.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams labLp = new LinearLayout.LayoutParams(dp(84),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        labLp.topMargin = dp(6);
        tile.addView(lab, labLp);

        final boolean[] on = {initialOn};
        styleQsCircle(circle, iconView, on[0]);
        tile.setOnClickListener(v -> {
            boolean next = !on[0];
            action.accept(next);
            if (toggles) {
                on[0] = next;
                styleQsCircle(circle, iconView, next);
            }
        });
        return tile;
    }

    private void toggleQuickSettingsPopup() {
        if (qsPopup != null && qsPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        qsPopup = makePopup(buildQuickSettingsView());
        showTrayPopup(qsPopup, Gravity.END);
    }

    /** v20: taskbar layout menu — arrange all open app windows side by side / stacked / grid / cascade. */
    private void toggleLayoutPopup() {
        if (layoutPopup != null && layoutPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView header = new TextView(this);
        header.setText("窗口布局");
        header.setTextColor(theme.textFaint);
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        header.setPadding(dp(10), dp(4), dp(10), dp(6));
        panel.addView(header);

        final String[][] options = {
                {"◫  左右并排", "cols"},
                {"⬒  上下并排", "rows"},
                {"田  四方格", "grid"},
                {"▤  层叠窗口", "cascade"},
        };
        for (String[] opt : options) {
            final String mode = opt[1];
            TextView row = new TextView(this);
            row.setText(opt[0]);
            row.setTextColor(theme.text);
            row.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
            row.setPadding(dp(10), dp(9), dp(10), dp(9));
            row.setBackground(tapBackground(0x00000000, theme.hover, 10));
            row.setOnClickListener(v -> {
                dismissPopups();
                final int display = getDisplay().getDisplayId();
                overlayWm().post(() -> overlayWm().tile(display, mode));
            });
            panel.addView(row, new LinearLayout.LayoutParams(dp(190),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        layoutPopup = makePopup(panel);
        showTrayPopup(layoutPopup, Gravity.END);
    }

    /**
     * What the phone is playing, with the buttons to drive it — the card at the
     * top of the quick-settings panel.
     *
     * Null when nothing is playing OR when the notification grant is missing,
     * and the panel treats those the same on purpose: both mean there is no
     * transport to offer, and a card explaining a grant here would be the
     * second copy of an explanation the notification flyout already gives
     * properly.
     */
    private View buildMediaCard(int panelWidth) {
        DexMedia.Now now = DexMedia.now(this);
        if (now == null) return null;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setBackground(roundedFill(theme.field, 12));
        card.setPadding(dp(10), dp(8), dp(6), dp(8));

        ImageView art = new ImageView(this);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        if (now.art != null) {
            art.setImageBitmap(now.art);
        } else {
            // No album art is normal — a podcast app, a browser tab. The
            // playing app's own icon says as much as a grey square would.
            try {
                art.setImageDrawable(getPackageManager().getApplicationIcon(now.pkg));
            } catch (Exception ignored) {
            }
        }
        art.setClipToOutline(true);
        art.setBackground(roundedFill(theme.hover, 8));
        LinearLayout.LayoutParams artLp = new LinearLayout.LayoutParams(dp(38), dp(38));
        artLp.rightMargin = dp(10);
        card.addView(art, artLp);

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView title = new TextView(this);
        title.setText(now.title);
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        title.setSelected(true);   // what makes the marquee actually run
        texts.addView(title);
        TextView artist = new TextView(this);
        artist.setText(now.artist.isEmpty()
                ? getString(R.string.lx_media_playing) : now.artist);
        artist.setTextColor(theme.textFaint);
        artist.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        artist.setSingleLine(true);
        artist.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(artist);
        card.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // Skip buttons are drawn only where the session says it can take them:
        // a podcast on a live stream has no next track, and an inert button is
        // worse than an absent one.
        if (now.canSkipPrevious) {
            card.addView(mediaButton("⏮", getString(R.string.lx_media_previous),
                    () -> DexMedia.previous(this)));
        }
        final TextView play = mediaButton(now.playing ? "⏸" : "▶",
                getString(now.playing ? R.string.lx_media_pause : R.string.lx_media_play), null);
        play.setOnClickListener(v -> {
            boolean playing = DexMedia.togglePlay(this);
            play.setText(playing ? "⏸" : "▶");
            play.setContentDescription(getString(
                    playing ? R.string.lx_media_pause : R.string.lx_media_play));
        });
        card.addView(play);
        if (now.canSkipNext) {
            card.addView(mediaButton("⏭", getString(R.string.lx_media_next),
                    () -> DexMedia.next(this)));
        }

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.bottomMargin = dp(10);
        card.setLayoutParams(cardLp);
        return card;
    }

    /** One transport glyph. Carries its own LayoutParams — every caller is the same row. */
    private TextView mediaButton(String glyph, String description, Runnable onClick) {
        TextView button = new TextView(this);
        button.setText(glyph);
        button.setTextColor(theme.text);
        button.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        button.setGravity(Gravity.CENTER);
        button.setContentDescription(description);
        button.setBackground(tapBackground(0x00000000, theme.hover, 14));
        if (onClick != null) button.setOnClickListener(v -> onClick.run());
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(32), dp(32)));
        return button;
    }

    /**
     * One volume slider, v20.27 touch-friendly: the whole 52dp row is the target
     * (tap to jump, slide with one finger, wheel with a mouse), the thumb is large
     * and the current value is printed beside the label. While the media slider is
     * held, the Douyin-style upright volume HUD also appears at the screen edge so a
     * finger can slide up/down there instead of aiming at the small panel row.
     */
    private View buildVolumeRow(int stream, String label, int panelWidth) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(2), dp(2), dp(2), dp(4));

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(8), 0, dp(8), 0);
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(theme.textDim);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11f));
        head.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        final TextView val = new TextView(this);
        val.setTextColor(theme.textFaint);
        val.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        val.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        head.addView(val);
        wrap.addView(head, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final VolumeSliderView slider = new VolumeSliderView(this,
                theme.accent, theme.divider, theme.text);
        final int max = DexMedia.max(this, stream);
        final int start = DexMedia.volume(this, stream);
        slider.setRange(max, start);
        val.setText(start + " / " + max);
        if (stream == AudioManager.STREAM_MUSIC) mediaVolumeVal = val;
        slider.setListener(new VolumeSliderView.Listener() {
            /** Said once per drag, not once per pixel, when the phone refuses. */
            private boolean complained;

            @Override
            public void onStart(VolumeSliderView v) {
                complained = false;
                if (stream == AudioManager.STREAM_MUSIC) showVolumeHud(stream, v);
            }

            @Override
            public void onChanged(VolumeSliderView v, int value, boolean fromUser) {
                if (!fromUser) return;
                if (!DexMedia.setVolume(LauncherActivity.this, stream, value)
                        && !complained) {
                    complained = true;
                    Toast.makeText(LauncherActivity.this,
                            getString(R.string.lx_volume_refused), Toast.LENGTH_LONG).show();
                    int actual = DexMedia.volume(LauncherActivity.this, stream);
                    v.setValue(actual);
                    val.setText(actual + " / " + v.getMax());
                    if (stream == AudioManager.STREAM_MUSIC && volumeHudView != null) {
                        volumeHudView.setValue(actual);
                    }
                    return;
                }
                val.setText(value + " / " + v.getMax());
                if (stream == AudioManager.STREAM_MUSIC && volumeHudView != null
                        && volumeHudPeer == v) {
                    volumeHudView.setValue(value);
                }
            }

            @Override
            public void onStop(VolumeSliderView v, int value) {
                armVolumeHudHide();
            }
        });
        wrap.addView(slider, new LinearLayout.LayoutParams(panelWidth, dp(52)));
        wrap.setLayoutParams(new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    /** v20.27: field pointing at the media slider value text (kept in sync by the HUD). */
    private TextView mediaVolumeVal;

    /**
     * v20.27: the upright volume HUD (Douyin / 红果 style) — a floating bar at the right
     * edge of the external screen, slid up/down with a finger. It appears when the user
     * starts dragging the media slider, or from the 大音量条 chip.
     */
    private void showVolumeHud(int stream, VolumeSliderView peer) {
        hideVolumeHudState();
        if (rootFrame == null) return;
        volumeHudStream = stream;
        volumeHudPeer = peer;
        int max = DexMedia.max(this, stream);
        int cur = DexMedia.volume(this, stream);
        VolumeHudView v = new VolumeHudView(this, theme.accent, theme.divider);
        v.setRange(max, cur, stream == AudioManager.STREAM_MUSIC ? "媒体音量" : "铃声音量");
        volumeHudView = v;
        v.setListener(new VolumeHudView.Listener() {
            @Override
            public void onChanged(VolumeHudView view, int value) {
                volumeHudTouchedAt = SystemClock.uptimeMillis();
                if (!DexMedia.setVolume(LauncherActivity.this, volumeHudStream, value)) {
                    Toast.makeText(LauncherActivity.this, getString(R.string.lx_volume_refused),
                            Toast.LENGTH_SHORT).show();
                    view.setValue(DexMedia.volume(LauncherActivity.this, volumeHudStream));
                    return;
                }
                if (volumeHudPeer != null) volumeHudPeer.setValue(value);
                if (volumeHudStream == AudioManager.STREAM_MUSIC && mediaVolumeVal != null) {
                    mediaVolumeVal.setText(value + " / " + max);
                }
            }

            @Override
            public void onStop(VolumeHudView view, int value) {
                armVolumeHudHide();
            }
        });
        PopupWindow p = new PopupWindow(v, dp(72), dp(340));
        p.setBackgroundDrawable(roundedFill(0xE61B2230, 18));
        p.setOutsideTouchable(false);
        p.setFocusable(false);
        p.setElevation(dp(18));
        volumeHudPopup = p;
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        int y = Math.max(0, (size.y - dp(340)) / 2);
        try {
            p.showAtLocation(rootFrame, Gravity.TOP | Gravity.END, dp(12), y);
            v.setTranslationX(dp(40));
            v.animate().translationX(0f).setDuration(150).start();
            volumeHudTouchedAt = SystemClock.uptimeMillis();
            handler.removeCallbacks(volumeHudHide);
            handler.postDelayed(volumeHudHide, 1600L);
        } catch (Throwable t) {
            DexLog.warn("cast", "volume hud show failed", t);
            volumeHudPopup = null;
            volumeHudView = null;
        }
    }

    private void hideVolumeHudState() {
        handler.removeCallbacks(volumeHudHide);
        if (volumeHudPopup != null) {
            try {
                if (volumeHudPopup.isShowing()) volumeHudPopup.dismiss();
            } catch (Throwable ignored) {
            }
        }
        volumeHudPopup = null;
        volumeHudView = null;
    }

    private void hideVolumeHud() {
        hideVolumeHudState();
    }

    private void armVolumeHudHide() {
        handler.removeCallbacks(volumeHudHide);
        volumeHudTouchedAt = SystemClock.uptimeMillis();
        handler.postDelayed(volumeHudHide, 1500L);
    }

    /**
     * A quick-settings row: a label on the left, the current value and a chevron
     * on the right. The shape a setting takes when it has more than two states,
     * or when tapping it leads somewhere.
     */
    private View qsValueRow(String label, String value, int panelWidth, Runnable onClick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(9), dp(10), dp(9));
        row.setBackground(tapBackground(0x00000000, theme.hover, 10));
        row.setOnClickListener(v -> onClick.run());

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(theme.text);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        row.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView current = new TextView(this);
        current.setText(value);
        current.setTextColor(theme.textFaint);
        current.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        current.setSingleLine(true);
        current.setEllipsize(TextUtils.TruncateAt.END);
        current.setGravity(Gravity.END);
        row.addView(current, new LinearLayout.LayoutParams(dp(130),
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView chevron = new TextView(this);
        chevron.setText("›");
        chevron.setTextColor(theme.textFaint);
        chevron.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
        chevron.setPadding(dp(6), 0, 0, 0);
        row.addView(chevron);

        row.setLayoutParams(new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /**
     * Sound output: where the phone's audio goes, and which of the phone's own
     * outputs it comes out of.
     *
     * Two rows because they are two different reasons for "there is no sound",
     * and the first one is the one this desktop causes. scrcpy's default audio
     * source DIVERTS the phone's output to the computer rather than copying it,
     * so a video playing in a window here is silent on the handset — which
     * looks like a bug in the phone and is actually a choice nobody was ever
     * offered.
     *
     * The first row cycles rather than opening a submenu: three values, all of
     * them one word, in a flyout that is already the height of the display.
     */
    private void addSoundOutput(LinearLayout panel, int panelWidth) {
        View divider = new View(this);
        divider.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(panelWidth, dp(1));
        divLp.topMargin = dp(8);
        divLp.bottomMargin = dp(4);
        panel.addView(divider, divLp);

        TextView header = new TextView(this);
        header.setText(getString(R.string.lx_sound_output));
        header.setTextColor(theme.textFaint);
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10));
        header.setPadding(dp(10), dp(2), dp(10), dp(4));
        panel.addView(header, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // ONE row, and it opens OUR media-output flyout — every place this
        // desktop can send sound, one tap each, applied live.
        //
        // This used to open the phone's own picker instead, on the reasoning
        // that an ordinary app cannot SELECT a route (MODIFY_AUDIO_ROUTING is
        // a signature permission) and a list of our own would be buttons that
        // do nothing. Both facts still hold — but neither applies any more:
        // the forwarding rows are answered by the PC cycling its audio-only
        // scrcpy companion, and the phone's own outputs are switched by the
        // window daemon, which runs at uid 2000 and holds the routing
        // permission this app never will. The platform picker is still one
        // tap away, at the bottom of the flyout, for everything it alone can
        // do — casting, mostly.
        panel.addView(qsValueRow(getString(R.string.lx_media_output),
                AudioOutputs.selectedLabel(this, AudioOutputs.list(this)), panelWidth,
                this::toggleMediaOutputPopup));
    }

    /**
     * The media-output flyout: one flat list of everywhere the sound can go.
     *
     * Three kinds of row behind one look, because that is how a person thinks
     * about it — "play it there" — even though the mechanisms could not be
     * more different:
     * <ul>
     * <li>The two forwarding rows (computer / computer and phone) write the
     *     audio mode; the PC hears the cfg push and cycles its audio-only
     *     scrcpy companion. Audible in a couple of seconds, desktop untouched.</li>
     * <li>The phone's own outputs (speaker, each connected headset) turn
     *     forwarding off and ask the window daemon — uid 2000, which holds
     *     MODIFY_AUDIO_ROUTING — to pin the phone's media to that device.</li>
     * <li>The last row opens the platform's own picker, the one control that
     *     can reach what only the phone knows how to offer (casting targets).</li>
     * </ul>
     */
    private void toggleMediaOutputPopup() {
        if (mediaPopup != null && mediaPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(8), dp(8), dp(8), dp(8));

        TextView header = new TextView(this);
        header.setText(getString(R.string.lx_media_output));
        header.setTextColor(theme.textFaint);
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        header.setPadding(dp(10), dp(4), dp(10), dp(6));
        panel.addView(header);

        for (CaptionMenu.Item it : mediaOutputItems()) {
            panel.addView(it.separator() ? mediaDivider() : mediaRow(it.label, it.checked, it.action));
        }

        mediaPopup = makePopup(panel);
        showTrayPopup(mediaPopup, Gravity.END);
    }

    /**
     * The flyout's choices (v20.27): one unified list of every output the phone can play
     * through — system auto, built-in speaker, external HDMI, and each connected USB /
     * Bluetooth / wired audio device — exactly what the tray sound icon's flyout and the
     * cast centres offer. Picking one routes through wmd (AUDIOOUT / AUDIOROUTE); the last
     * row opens the platform's own picker for everything only it can do (casting targets).
     * Kept as items so a window's sound button (CaptionService#onSound) offers the same.
     */
    private List<CaptionMenu.Item> mediaOutputItems() {
        List<CaptionMenu.Item> items = new ArrayList<>();
        List<AudioOutputs.Out> outs = AudioOutputs.list(this);
        String sel = AudioOutputs.selectedId(this);
        for (AudioOutputs.Out o : outs) {
            items.add(CaptionMenu.item(o.label, null, o.id.equals(sel),
                    () -> chooseAudioOutput(o)));
        }
        items.add(CaptionMenu.separator());
        items.add(CaptionMenu.item(getString(R.string.lx_output_more), null, false,
                this::openPhoneOutputPicker));
        return items;
    }

    /** The flyout's choices for a window's sound button (CaptionService); null with no desktop. */
    static List<CaptionMenu.Item> soundMenuItems() {
        LauncherActivity desktop = liveDesktop();
        return desktop == null ? null : desktop.mediaOutputItems();
    }

    /** Whether quick settings offers the phone as this desktop's touchpad now. */
    static boolean touchpadOffered() {
        LauncherActivity desktop = liveDesktop();
        return desktop != null && desktop.touchpadUsable();
    }

    /** A window's More menu: the phone as this desktop's touchpad, as quick settings opens it. */
    static void openTouchpadFromCaption() {
        LauncherActivity desktop = liveDesktop();
        if (desktop != null && desktop.touchpadUsable()) desktop.openTouchpad();
    }

    /** One flyout row: a check column and a name. The check is the state. */
    private View mediaRow(String label, boolean selected, Runnable onPick) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), dp(7), dp(10), dp(7));
        row.setBackground(tapBackground(0x00000000, theme.hover, 9));
        TextView check = new TextView(this);
        check.setText(selected ? "✓" : "");
        check.setTextColor(theme.accent);
        check.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        row.addView(check, new LinearLayout.LayoutParams(dp(18),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(theme.text);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(name, new LinearLayout.LayoutParams(dp(230),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setOnClickListener(v -> {
            dismissPopups();
            onPick.run();
        });
        return row;
    }

    private View mediaDivider() {
        View divider = new View(this);
        divider.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(4);
        divider.setLayoutParams(lp);
        return divider;
    }

    /**
     * A forwarding pick: the mode does the work (the PC cycles its audio
     * companion), and any phone-output pin is handed back so the phone half
     * of "computer and phone" comes out of whatever the phone would use on
     * its own. Best effort on the unpin: with nothing pinned the daemon
     * answers ERR, which is the same outcome spelled differently.
     */
    private void pickForwarding(String mode) {
        DexMedia.setAudioMode(this, mode);   // also retires the phone pick
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(client::audioRouteClear);
    }

    /**
     * Send the sound to one of the phone's own outputs: the media route
     * pinned to the device by the window daemon — whose uid holds the routing
     * permission this app never will — and only THEN forwarding off. In that
     * order, and the order is the honesty (same shape as
     * {@link #setPhoneScreen}): a pin that failed must not have already
     * silenced the computer and moved the sound somewhere the user did not
     * tap. On failure nothing changes and the platform's own picker opens
     * instead, so the tap still ends somewhere the choice can be made.
     */
    private void routeToPhoneOutput(DexMedia.Output out) {
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            // Z50U: AudioSystem force-use is what actually flips media between the
            // handset speaker and HDMI on this platform; the strategy pin below is
            // kept for headsets/Bluetooth.
            boolean forced = false;
            if (out.builtin) forced = client.audioOut("speaker") != null;
            else if (out.type == android.media.AudioDeviceInfo.TYPE_HDMI) {
                forced = client.audioOut("hdmi") != null;
            }
            final boolean routed = forced || client.audioRoute(out.type, out.address);
            runOnUiThread(() -> {
                if (routed) {
                    DexMedia.setAudioMode(this, DexMedia.AUDIO_PHONE);
                    DexMedia.rememberPhonePick(this, out);
                } else {
                    DexLog.warn("media", "the daemon could not route to " + out.name
                            + " — offering the phone's own picker");
                    openPhoneOutputPicker();
                }
            });
        });
    }

    /** Z50U: tray sound flyout (v20.27) — unified output list + touch-friendly volume sliders. */
    private void toggleAudioPopup() {
        if (audioPopup != null && audioPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        int panelWidth = dp(316);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(10), dp(10), dp(10), dp(10));

        TextView header = new TextView(this);
        header.setText("声音输出");
        header.setTextColor(theme.textFaint);
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        header.setPadding(dp(4), 0, dp(4), dp(4));
        panel.addView(header);

        List<AudioOutputs.Out> outs = AudioOutputs.list(this);
        String sel = AudioOutputs.selectedId(this);
        TextView status = new TextView(this);
        status.setText("当前输出：" + AudioOutputs.selectedLabel(this, outs));
        status.setTextColor(theme.textDim);
        status.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        status.setPadding(dp(4), 0, dp(4), dp(6));
        panel.addView(status);

        // Scrollable so a desk full of Bluetooth / USB audio devices still fits; rows carry
        // a check column like the Settings SOUND OUTPUT chooser (both list AudioOutputs).
        ScrollView listScroll = new ScrollView(this);
        listScroll.setVerticalScrollBarEnabled(false);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (AudioOutputs.Out o : outs) {
            TextView row = audioOutputRow(o.label, o.id.equals(sel), panelWidth - dp(4));
            row.setOnClickListener(v -> chooseAudioOutput(o));
            list.addView(row, new LinearLayout.LayoutParams(panelWidth - dp(4),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        TextView more = audioOutputRow(getString(R.string.lx_output_more), false,
                panelWidth - dp(4));
        more.setOnClickListener(v -> {
            dismissPopups();
            openPhoneOutputPicker();
        });
        list.addView(more, new LinearLayout.LayoutParams(panelWidth - dp(4),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        listScroll.addView(list);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        scrollLp.height = Math.min(dp(140), Math.max(dp(44),
                dp(44) * Math.min(outs.size() + 1, 3)));
        panel.addView(listScroll, scrollLp);

        View divider = new View(this);
        divider.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(panelWidth, dp(1));
        divLp.topMargin = dp(8);
        divLp.bottomMargin = dp(6);
        panel.addView(divider, divLp);

        // Media volume: the slider is touch-friendly on its own and starting a drag also
        // raises the upright Douyin-style HUD at the screen edge.
        panel.addView(buildVolumeRow(AudioManager.STREAM_MUSIC, "媒体音量", panelWidth));
        panel.addView(buildVolumeRow(AudioManager.STREAM_RING, "铃声音量", panelWidth));

        TextView hudChip = new TextView(this);
        hudChip.setText("📱 触屏大音量条（上下滑动调节媒体音量）");
        hudChip.setTextColor(theme.accent);
        hudChip.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11f));
        hudChip.setGravity(Gravity.CENTER);
        hudChip.setPadding(dp(10), dp(9), dp(10), dp(9));
        hudChip.setBackground(tapBackground(theme.field, theme.hover, 10));
        hudChip.setOnClickListener(v -> {
            dismissPopups();
            showVolumeHud(AudioManager.STREAM_MUSIC, null);
        });
        LinearLayout.LayoutParams hudLp = new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hudLp.topMargin = dp(6);
        panel.addView(hudChip, hudLp);

        audioPopup = makePopup(panel);
        showTrayPopup(audioPopup, Gravity.END);
    }

    /** One checked row in the sound-output chooser (shared look for tray + Settings icon). */
    private TextView audioOutputRow(String label, boolean selected, int width) {
        TextView row = new TextView(this);
        row.setText((selected ? "✓  " : "    ") + label);
        row.setTextColor(selected ? theme.accent : theme.text);
        row.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        row.setSingleLine(true);
        row.setEllipsize(TextUtils.TruncateAt.END);
        row.setPadding(dp(10), dp(11), dp(10), dp(11));
        row.setBackground(tapBackground(0x00000000, theme.hover, 9));
        row.setLayoutParams(new LinearLayout.LayoutParams(width,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /**
     * v20.27: apply one unified audio output through wmd (AUDIOOUT / AUDIOROUTE), remember
     * the pick, and refresh whichever flyout is open. Used by the tray sound icon, the
     * Settings SOUND OUTPUT chooser and the cast centres.
     */
    private void chooseAudioOutput(AudioOutputs.Out o) {
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            boolean ok = AudioOutputs.apply(client, o);
            runOnUiThread(() -> {
                if (ok) {
                    AudioOutputs.remember(this, o);
                    Toast.makeText(this, "声音输出已切换到 " + o.label, Toast.LENGTH_SHORT).show();
                    if (audioPopup != null && audioPopup.isShowing()) {
                        dismissPopups();
                        toggleAudioPopup();
                    } else if (mediaPopup != null && mediaPopup.isShowing()) {
                        dismissPopups();
                        toggleMediaOutputPopup();
                    }
                } else {
                    Toast.makeText(this, "切换失败：设备可能已断开或 wmd 未响应", Toast.LENGTH_SHORT).show();
                }
            });
        });
    }

    /** The platform's own output picker — the pre-flyout behaviour, kept as the fallback. */
    private void openPhoneOutputPicker() {
        if (!DexMedia.openOutputSwitcher(this,
                desktopWindowOptions(desktopWindowRect(dp(560), dp(620))))) {
            Toast.makeText(this, getString(R.string.lx_output_no_switcher),
                    Toast.LENGTH_LONG).show();
        }
    }

    // ── v20.27: 网络连接 (Wi-Fi picker, Windows-style network flyout) ──────────────

    /** Tray 网络 entry: connection status + Wi‑Fi toggle + scanned network list + connect. */
    private void toggleNetworkPopup() {
        if (networkPopup != null && networkPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        final int panelWidth = dp(336);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(10), dp(12), dp(10));
        netPanel = panel;

        TextView header = new TextView(this);
        header.setText("网络连接");
        header.setTextColor(theme.textFaint);
        header.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        header.setPadding(dp(4), 0, dp(4), dp(4));
        panel.addView(header);

        netStatusView = new TextView(this);
        netStatusView.setText("正在读取 Wi‑Fi 状态…");
        netStatusView.setTextColor(theme.textDim);
        netStatusView.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        netStatusView.setPadding(dp(4), 0, dp(4), dp(8));
        panel.addView(netStatusView);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        netWifiToggle = chargeSepChip("打开 / 关闭 Wi‑Fi", this::toggleWifiFromUi);
        TextView scanBtn = chargeSepChip("刷新扫描", () -> refreshNetworkPanel(true));
        TextView sysBtn = chargeSepChip("系统设置", this::openSystemWifiSettings);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f);
        lp1.rightMargin = dp(5);
        actions.addView(netWifiToggle, lp1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f);
        lp2.rightMargin = dp(5);
        actions.addView(scanBtn, lp2);
        actions.addView(sysBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f));
        panel.addView(actions, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        View divider = new View(this);
        divider.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(panelWidth, dp(1));
        divLp.topMargin = dp(8);
        divLp.bottomMargin = dp(4);
        panel.addView(divider, divLp);

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        netListView = new LinearLayout(this);
        netListView.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(netListView);
        Point screen = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(screen);
        int listH = Math.min(dp(350), Math.max(dp(150), screen.y - dp(360)));
        panel.addView(scroll, new LinearLayout.LayoutParams(panelWidth, listH));

        // password entry for a secured network (hidden until one is tapped)
        netPwdBox = new LinearLayout(this);
        netPwdBox.setOrientation(LinearLayout.VERTICAL);
        netPwdBox.setVisibility(View.GONE);
        netPwdBox.setBackground(roundedFill(theme.field, 12));
        netPwdBox.setPadding(dp(10), dp(8), dp(10), dp(8));
        netPwdTitle = new TextView(this);
        netPwdTitle.setTextColor(theme.text);
        netPwdTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        netPwdTitle.setPadding(dp(2), 0, dp(2), dp(4));
        netPwdBox.addView(netPwdTitle);
        netPassEdit = new EditText(this);
        netPassEdit.setHint("输入 Wi‑Fi 密码");
        netPassEdit.setHintTextColor(theme.textFaint);
        netPassEdit.setTextColor(theme.text);
        netPassEdit.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13f));
        netPassEdit.setSingleLine(true);
        netPassEdit.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        netPassEdit.setBackground(roundedFill(theme.bar(), 9));
        netPassEdit.setPadding(dp(10), dp(8), dp(10), dp(8));
        netPwdBox.addView(netPassEdit, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout pwdBtns = new LinearLayout(this);
        pwdBtns.setOrientation(LinearLayout.HORIZONTAL);
        TextView connect = chargeSepChip("连接", () -> {
            String pass = netPassEdit != null ? netPassEdit.getText().toString() : "";
            if (pass.isEmpty()) {
                Toast.makeText(this, "请输入 Wi‑Fi 密码", Toast.LENGTH_SHORT).show();
                return;
            }
            connectWifi(netPwdSsid, netPwdSec, pass);
        });
        TextView cancel = chargeSepChip("取消", this::hideNetPassword);
        pwdBtns.addView(connect, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        cLp.leftMargin = dp(6);
        pwdBtns.addView(cancel, cLp);
        LinearLayout.LayoutParams btnsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        btnsLp.topMargin = dp(6);
        netPwdBox.addView(pwdBtns, btnsLp);
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        boxLp.topMargin = dp(6);
        panel.addView(netPwdBox, boxLp);

        networkPopup = makePopup(panel);
        // Focusable so the password field can take a physical keyboard (and the display's
        // IME) on the external screen; outside taps still dismiss (makePopup sets it).
        networkPopup.setFocusable(true);
        showTrayPopup(networkPopup, Gravity.END);
        refreshNetworkPanel(true);
    }

    private void refreshNetworkPanel(boolean scan) {
        if (networkPopup == null || !networkPopup.isShowing()) return;
        final int seq = ++netRefreshSeq;
        if (netStatusView != null) {
            netStatusView.setText(scan ? "正在扫描附近 Wi‑Fi…" : "正在读取网络…");
        }
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            WmClient.WifiStatus st = client.wifiStatus();
            List<WmClient.WifiNet> nets = null;
            if (st != null && st.enabled) {
                if (scan) {
                    client.wifiScan();
                    // A fresh 'cmd wifi start-scan' clears the previous result list; give the
                    // driver a moment (Android throttles scans) before reading it back, or
                    // the first list is only the handful of saved networks.
                    SystemClock.sleep(2200);
                }
                nets = client.wifiList();
            }
            final WmClient.WifiStatus fst = st;
            final List<WmClient.WifiNet> fnets = nets;
            runOnUiThread(() -> {
                if (seq != netRefreshSeq) return;
                if (networkPopup == null || !networkPopup.isShowing()) return;
                applyNetworkUi(fst, fnets);
            });
        });
    }

    private void applyNetworkUi(WmClient.WifiStatus st, List<WmClient.WifiNet> nets) {
        if (netStatusView == null || netListView == null) return;
        netWifiOn = st != null && st.enabled;
        if (st == null) {
            netStatusView.setText("无法读取 Wi‑Fi 状态（wmd 未响应）");
            if (netWifiToggle != null) netWifiToggle.setText("Wi‑Fi 开关");
        } else if (!st.enabled) {
            netStatusView.setText("Wi‑Fi 已关闭 · 打开后再扫描连接");
            if (netWifiToggle != null) netWifiToggle.setText("打开 Wi‑Fi");
        } else if (st.ssid != null && !st.ssid.isEmpty()) {
            netStatusView.setText("已连接：" + st.ssid
                    + (st.ip == null || st.ip.isEmpty() ? "" : " · IP " + st.ip)
                    + (nets == null ? "" : " · 发现 " + nets.size() + " 个网络"));
            if (netWifiToggle != null) netWifiToggle.setText("关闭 Wi‑Fi");
        } else {
            netStatusView.setText("Wi‑Fi 已开启 · 未连接"
                    + (nets == null ? "" : " · 发现 " + nets.size() + " 个网络"));
            if (netWifiToggle != null) netWifiToggle.setText("关闭 Wi‑Fi");
        }
        netListView.removeAllViews();
        if (st == null) {
            netListView.addView(netInfoRow("wmd 未响应，无法列出网络"));
            return;
        }
        if (!st.enabled) {
            netListView.addView(netInfoRow("Wi‑Fi 已关闭。点击上方“打开 Wi‑Fi”后会自动扫描。"));
            return;
        }
        if (nets == null) {
            netListView.addView(netInfoRow("读取网络列表失败（wmd 未响应或扫描超时）"));
            return;
        }
        if (nets.isEmpty()) {
            netListView.addView(netInfoRow("附近没有发现 Wi‑Fi 网络，点“刷新扫描”重试"));
            return;
        }
        final int rowWidth = Math.max(dp(200), dp(312));
        for (WmClient.WifiNet n : nets) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(8), dp(10), dp(8), dp(10));
            row.setBackground(tapBackground(0x00000000, theme.hover, 9));
            TextView sig = new TextView(this);
            sig.setText(wifiSignalGlyph(n.rssi));
            sig.setTextColor(n.connected ? theme.accent : theme.textDim);
            sig.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
            sig.setGravity(Gravity.CENTER);
            row.addView(sig, new LinearLayout.LayoutParams(dp(38),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView label = new TextView(this);
            label.setText(n.ssid + (isOpenSec(n.security) ? "" : "  🔒"));
            label.setTextColor(n.connected ? theme.accent : theme.text);
            label.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
            label.setSingleLine(true);
            label.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(label, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            TextView state = new TextView(this);
            state.setText(n.connected ? "已连接" : (n.saved ? "已保存" : ""));
            state.setTextColor(n.connected ? theme.accent : theme.textFaint);
            state.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
            state.setPadding(dp(6), 0, dp(2), 0);
            row.addView(state);
            row.setOnClickListener(v -> onNetworkTap(n));
            if (n.saved) {
                row.setOnLongClickListener(v -> {
                    new android.app.AlertDialog.Builder(this)
                            .setTitle("忘记网络")
                            .setMessage("从已保存列表移除 “" + n.ssid + "”？")
                            .setPositiveButton("忘记", (d, w) -> forgetWifi(n.ssid))
                            .setNegativeButton("取消", null)
                            .show();
                    return true;
                });
            }
            netListView.addView(row, new LinearLayout.LayoutParams(rowWidth,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private TextView netInfoRow(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(theme.textFaint);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12f));
        t.setPadding(dp(8), dp(14), dp(8), dp(14));
        return t;
    }

    private static String wifiSignalGlyph(int rssi) {
        if (rssi >= -55) return "▂▄▆█";
        if (rssi >= -65) return "▂▄▆";
        if (rssi >= -75) return "▂▄";
        if (rssi >= -92) return "▂";
        return "▁";
    }

    private static boolean isOpenSec(String sec) {
        return sec == null || "open".equalsIgnoreCase(sec) || "owe".equalsIgnoreCase(sec);
    }

    private void onNetworkTap(WmClient.WifiNet n) {
        if (n.connected) {
            Toast.makeText(this, "已连接到 " + n.ssid, Toast.LENGTH_SHORT).show();
            return;
        }
        if (isOpenSec(n.security)) {
            connectWifi(n.ssid, n.security, "");
            return;
        }
        netPwdSsid = n.ssid;
        netPwdSec = n.security == null || n.security.isEmpty() ? "wpa2" : n.security;
        if (netPwdBox != null && netPwdTitle != null && netPassEdit != null) {
            netPwdTitle.setText((n.saved ? "已保存的网络 · " : "") + n.ssid
                    + (n.saved ? "（重新输入密码可直接连接）" : ""));
            netPassEdit.setText("");
            netPwdBox.setVisibility(View.VISIBLE);
            // Let the external screen's IME/physical keyboard reach the EditText.
            if (networkPopup != null) {
                try {
                    networkPopup.update();
                } catch (Throwable ignored) {
                }
            }
            netPassEdit.requestFocus();
            try {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager)
                                getSystemService(INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(netPassEdit, 0);
            } catch (Throwable ignored) {
            }
        }
    }

    private void hideNetPassword() {
        if (netPwdBox != null) netPwdBox.setVisibility(View.GONE);
        if (netPassEdit != null) netPassEdit.setText("");
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null && netPassEdit != null) imm.hideSoftInputFromWindow(
                    netPassEdit.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
        if (networkPopup != null) {
            try {
                networkPopup.update();
            } catch (Throwable ignored) {
            }
        }
    }

    private void connectWifi(String ssid, String security, String pass) {
        hideNetPassword();
        if (netStatusView != null) netStatusView.setText("正在连接 " + ssid + " …");
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            final String r = client.wifiConnect(ssid, security, pass);
            boolean ok = r != null && r.startsWith("OK");
            boolean connected = false;
            if (ok) {
                SystemClock.sleep(1600);
                WmClient.WifiStatus st = client.wifiStatus();
                connected = st != null && ssid.equals(st.ssid);
            }
            final boolean fconnected = connected;
            runOnUiThread(() -> {
                if (ok) {
                    Toast.makeText(this, fconnected
                                    ? "已连接到 " + ssid
                                    : "已发起连接：" + ssid + "（若长时间未连接，请检查密码/信号）",
                            Toast.LENGTH_SHORT).show();
                    if (networkPopup != null && networkPopup.isShowing()) {
                        refreshNetworkPanel(false);
                    }
                } else {
                    String msg = r == null ? "wmd 未响应" : r;
                    if (msg.length() > 120) msg = msg.substring(0, 120);
                    Toast.makeText(this, "连接失败：" + msg, Toast.LENGTH_LONG).show();
                    if (netStatusView != null) netStatusView.setText("连接失败：" + msg);
                }
            });
        });
    }

    private void toggleWifiFromUi() {
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        final boolean target = !netWifiOn;
        if (netStatusView != null) netStatusView.setText(target ? "正在打开 Wi‑Fi…" : "正在关闭 Wi‑Fi…");
        client.post(() -> {
            boolean ok = client.wifiEnabled(target);
            if (ok) SystemClock.sleep(900);
            runOnUiThread(() -> {
                if (!ok) {
                    Toast.makeText(this, "Wi‑Fi 切换失败（wmd 未响应）", Toast.LENGTH_SHORT).show();
                }
                if (networkPopup != null && networkPopup.isShowing()) {
                    refreshNetworkPanel(target);
                }
            });
        });
    }

    private void forgetWifi(String ssid) {
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        client.post(() -> {
            boolean ok = client.wifiForget(ssid);
            runOnUiThread(() -> {
                Toast.makeText(this, ok ? "已忘记 " + ssid : "忘记失败（网络未保存或 wmd 未响应）",
                        Toast.LENGTH_SHORT).show();
                if (networkPopup != null && networkPopup.isShowing()) refreshNetworkPanel(false);
            });
        });
    }

    private void openSystemWifiSettings() {
        dismissPopups();
        try {
            Intent intent = new Intent(Settings.ACTION_WIFI_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent, desktopWindowOptions(desktopWindowRect(dp(560), dp(720))));
        } catch (Exception e) {
            Toast.makeText(this, "无法打开系统 Wi‑Fi 设置：" + e, Toast.LENGTH_SHORT).show();
        }
    }

    private View buildQuickSettingsView() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(12), dp(12), dp(8));

        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        boolean muted = false;
        try {
            muted = am.isStreamMute(AudioManager.STREAM_MUSIC);
        } catch (Exception ignored) {
        }

        List<View> tiles = new ArrayList<>();
        tiles.add(qsTile(getString(R.string.lx_wifi),
                sysIcon(new String[]{"ic_wifi_signal_4", "ic_qs_wifi_full_4",
                        "stat_sys_wifi_signal_4"}, 0), "📶",
                globalSettingOn("wifi_on"), true,
                on -> RequestProvider.enqueue("qs", on ? "wifi.on" : "wifi.off")));
        tiles.add(qsTile(getString(R.string.lx_bluetooth),
                sysIcon(new String[0], android.R.drawable.stat_sys_data_bluetooth), "ᛒ",
                globalSettingOn("bluetooth_on"), true,
                on -> RequestProvider.enqueue("qs", on ? "bt.on" : "bt.off")));
        tiles.add(qsTile(getString(R.string.lx_mobile_data),
                sysIcon(new String[]{"ic_signal_cellular_4_4_bar", "ic_qs_signal_full_4",
                        "stat_sys_signal_4"}, 0), "⇅",
                globalSettingOn("mobile_data") || globalSettingOn("mobile_data0"), true,
                on -> RequestProvider.enqueue("qs", on ? "data.on" : "data.off")));
        tiles.add(qsTile(getString(R.string.lx_airplane),
                sysIcon(new String[]{"ic_qs_airplane", "ic_airplanemode_active",
                        "stat_sys_airplane_mode"}, 0), "✈",
                globalSettingOn(android.provider.Settings.Global.AIRPLANE_MODE_ON), true,
                on -> RequestProvider.enqueue("qs", on ? "airplane.on" : "airplane.off")));
        tiles.add(qsTile(getString(R.string.lx_mute),
                sysIcon(new String[0], android.R.drawable.ic_lock_silent_mode), "🔇",
                muted, true,
                on -> {
                    try {
                        am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                                AudioManager.ADJUST_TOGGLE_MUTE, 0);
                    } catch (Exception e) {
                        Toast.makeText(this, getString(R.string.lx_cannot_volume),
                                Toast.LENGTH_SHORT).show();
                    }
                }));
        tiles.add(qsTile(getString(R.string.lx_rotate),
                sysIcon(new String[0], android.R.drawable.ic_menu_rotate), "⟳",
                android.provider.Settings.System.getInt(getContentResolver(),
                        android.provider.Settings.System.ACCELEROMETER_ROTATION, 0) != 0, true,
                on -> RequestProvider.enqueue("qs", on ? "rotate.on" : "rotate.off")));
        tiles.add(qsTile(getString(R.string.lx_location),
                sysIcon(new String[0], android.R.drawable.ic_menu_mylocation), "◎",
                locationOn(), true,
                on -> RequestProvider.enqueue("qs", on ? "location.on" : "location.off")));
        tiles.add(qsTile(getString(R.string.lx_torch),
                sysIcon(new String[]{"ic_qs_flashlight", "ic_signal_flashlight"}, 0), "🔦",
                torchOn, true,
                this::setTorch));
        tiles.add(qsTile(getString(R.string.lx_phone_screen), null, "📱",
                !PhoneCastBar.panelOff, true,
                this::setPhoneScreen));
        // Beside the tile that turns the phone's screen off, the other one here about
        // the phone in the user's hand: it turns that screen into this desktop's
        // touchpad. Not a toggle — it opens a screen over there.
        if (touchpadUsable()) {
            tiles.add(qsTile(getString(R.string.lx_pad_title), null, "🖱",
                    false, false,
                    on -> {
                        dismissPopups();
                        openTouchpad();
                    }));
        }
        tiles.add(qsTile(getString(R.string.lx_lock),
                sysIcon(new String[0], android.R.drawable.ic_lock_idle_lock), "🔒",
                false, false,
                on -> {
                    RequestProvider.enqueue("qs", "lock.on");
                    dismissPopups();
                }));
        // Not a toggle and not a PC request: the whole desktop display, captured
        // in this process (see DexShot) and saved to the phone's own screenshot
        // folder. Beside Lock because they are the two tiles here that DO
        // something rather than turning something on.
        tiles.add(qsTile(getString(R.string.lx_screenshot),
                sysIcon(new String[]{"ic_qs_screenshot", "ic_screenshot"},
                        android.R.drawable.ic_menu_camera), "📷",
                false, false,
                on -> takeDesktopShot()));

        // Every child gets an explicit width: a MATCH_PARENT plain View in a
        // wrap-content panel measures to the whole available width and used
        // to blow the popup up ~120dp wider than the tile grid.
        // Clamped to the display for the same reason NotificationPanel.fit
        // exists: the tile grid was sized against a 1920dp desktop, and the
        // phone's own screen is 381dp.
        int panelWidth = Math.min(dp(92) * 3, Math.max(dp(220), uiWidthPx - dp(24)));

        // What is playing goes ABOVE the toggles, where every shell this one
        // dresses as puts it — and because it is the one control here that is
        // about right now rather than about a setting.
        View media = buildMediaCard(panelWidth);
        if (media != null) panel.addView(media);

        LinearLayout row = null;
        for (int i = 0; i < tiles.size(); i++) {
            if (i % 3 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                panel.addView(row, new LinearLayout.LayoutParams(panelWidth,
                        ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            row.addView(tiles.get(i), new LinearLayout.LayoutParams(dp(92),
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        // Volume under the toggles: two sliders, not the platform's eight
        // streams — see DexMedia.STREAMS. Unlike everything above them these
        // need no grant and no PC, so they are the one part of this panel that
        // works on a phone with nothing plugged into it.
        panel.addView(buildVolumeRow(AudioManager.STREAM_MUSIC,
                getString(R.string.lx_volume_media), panelWidth));
        panel.addView(buildVolumeRow(AudioManager.STREAM_RING,
                getString(R.string.lx_volume_ring), panelWidth));
        // v20.27: the finger-first alternative to aiming at the sliders above.
        TextView hudChip = new TextView(this);
        hudChip.setText("📱 触屏大音量条（上下滑动）");
        hudChip.setTextColor(theme.accent);
        hudChip.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        hudChip.setGravity(Gravity.CENTER);
        hudChip.setPadding(dp(8), dp(7), dp(8), dp(7));
        hudChip.setBackground(tapBackground(theme.field, theme.hover, 9));
        hudChip.setOnClickListener(v -> {
            dismissPopups();
            showVolumeHud(AudioManager.STREAM_MUSIC, null);
        });
        LinearLayout.LayoutParams hudLp = new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        hudLp.topMargin = dp(2);
        panel.addView(hudChip, hudLp);

        // Under the sliders, because it answers the question a slider that
        // changed nothing audible leaves behind.
        addSoundOutput(panel, panelWidth);

        View divider = new View(this);
        divider.setBackgroundColor(theme.divider);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(panelWidth, dp(1));
        divLp.topMargin = dp(8);
        divLp.bottomMargin = dp(2);
        panel.addView(divider, divLp);

        LinearLayout allRow = new LinearLayout(this);
        allRow.setOrientation(LinearLayout.HORIZONTAL);
        allRow.setGravity(Gravity.CENTER_VERTICAL);
        allRow.setPadding(dp(10), dp(8), dp(10), dp(8));
        allRow.setBackground(tapBackground(0x00000000, theme.hover, 10));
        allRow.setOnClickListener(v -> launchSettings());
        ImageView gear = new ImageView(this);
        gear.setImageResource(android.R.drawable.ic_menu_preferences);
        gear.setColorFilter(theme.textDim);
        allRow.addView(gear, new LinearLayout.LayoutParams(dp(18), dp(18)));
        TextView allLabel = new TextView(this);
        allLabel.setText(getString(R.string.lx_all_settings));
        allLabel.setTextColor(theme.text);
        allLabel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        allLabel.setPadding(dp(10), 0, 0, 0);
        allRow.addView(allLabel);
        panel.addView(allRow, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView foot = new TextView(this);
        foot.setText(getString(R.string.lx_qs_footer));
        foot.setTextColor(theme.textFaint);
        foot.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10));
        foot.setPadding(dp(10), dp(2), dp(10), dp(4));
        panel.addView(foot, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return panel;
    }

    /**
     * Photograph the desktop.
     *
     * <p>The panel goes first and the capture waits for it: a tap on this tile
     * lands while the popup is still on screen, and a screenshot of the desktop
     * with the screenshot button in it is not what was asked for. One frame is
     * not enough — dismissing animates — so this is a short delay rather than a
     * post, and it is deliberately longer than the popup's own fade.
     */
    private void takeDesktopShot() {
        dismissPopups();
        if (shotHud == null) shotHud = new ShotHud(this);
        final ShotHud hud = shotHud;
        handler.postDelayed(() -> DexShot.take(this, new DexShot.Result() {
            @Override
            public void captured() {
                // The flash, the moment the pixels are the system's — see
                // ShotHud: raising it any earlier would put it IN the image.
                if (shotHud == hud) hud.flash();
            }

            @Override
            public void saved(Bitmap thumb, Uri uri) {
                // A rebuild (density, theme, display change) replaces the hud,
                // and the old one's windows are already gone by then.
                if (shotHud != hud) {
                    if (thumb != null) thumb.recycle();
                    return;
                }
                if (uri != null) hud.show(thumb, uri);
            }
        }), 320);
    }

    // ── The phone's screen as this desktop's touchpad (Touchpad) ──

    /** This desktop put the touchpad or its notification up, and so must take them down. */
    private boolean touchpadOffered;

    /**
     * Whether the phone's screen can be this desktop's touchpad: the desktop is on a
     * display of its own with a computer showing it — so the phone is free in the
     * user's hand, and the window daemon is up to carry the pointer — on Android 11 or
     * later (see Touchpad). The desktop drawn on the phone's own screen has the
     * dock's strip instead.
     */
    private boolean touchpadUsable() {
        return !onPhone() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && pcAlive();
    }

    /** Put the touchpad's notification up on the phone, or take it down, as things stand. */
    private void maybeOfferTouchpad() {
        if (!touchpadUsable()) return;
        if (!DexPrefs.getBool(this, DexPrefs.KEY_PAD_NOTICE, DexPrefs.DEF_PAD_NOTICE)) {
            TouchpadNotice.hide(this);
            return;
        }
        TouchpadNotice.show(this, displayId());
        touchpadOffered = true;
    }

    /**
     * Quick settings' Touchpad: the pad opens on the PHONE's screen, which is where it is
     * used. The same pad the notification opens, for a phone that shows no notification —
     * Android 13 does only with a permission — or a user who swiped it away. Straight from
     * here, with no activity started on the phone, so nothing about focus moves at all.
     */
    private void openTouchpad() {
        if (Touchpad.open(this, displayId())) touchpadOffered = true;
    }

    // ── Dock: the phone's touchpad ──

    /**
     * Turn the touchpad and its pointer on or off.
     *
     * <p>Both grants this needs are the PC's to give over adb, and on a phone
     * that was never plugged into one they may simply be absent. Say which one
     * is missing rather than flipping a switch that then does nothing: a
     * pointer you cannot see and a pointer that cannot click look identical
     * from the outside, and neither looks like a permission.
     */
    private void togglePad() {
        dismissPopups();
        if (pointer == null) pointer = new DexPointer(this);
        if (pointer.showing()) {
            pointer.detach();
            DexPrefs.put(this, DexPrefs.KEY_PAD_ON, false);
            relayoutDock();
            updatePadButton();
            return;
        }
        if (!pointer.canDrawOverlay()) {
            Toast.makeText(this, getString(R.string.lx_pad_no_overlay), Toast.LENGTH_LONG).show();
            return;
        }
        if (!pointer.attach()) {
            Toast.makeText(this, getString(R.string.lx_pad_failed), Toast.LENGTH_LONG).show();
            return;
        }
        DexPrefs.put(this, DexPrefs.KEY_PAD_ON, true);
        relayoutDock();
        updatePadButton();
        // Attached, visible, and unable to click a thing. The pad is still
        // worth leaving up — the accessibility service is granted from the
        // Settings window this very dock opens — but the pointer has to say so
        // itself, because nothing else about it looks broken.
        if (!pointer.canInject()) {
            Toast.makeText(this, getString(R.string.lx_pad_no_service), Toast.LENGTH_LONG).show();
        }
    }

    /** Bring the touchpad back on a fresh desktop if it was on when the last one ended. */
    private void restorePad() {
        if (!onPhone()) return;
        if (!DexPrefs.getBool(this, DexPrefs.KEY_PAD_ON, DexPrefs.DEF_PAD_ON)) return;
        if (pointer == null) pointer = new DexPointer(this);
        if (!pointer.attach()) return;
        relayoutDock();
        updatePadButton();
    }

    /** The Mouse button carries the only state the dock has. */
    private void updatePadButton() {
        if (padButton == null) return;
        boolean on = pointer != null && pointer.showing();
        padButton.setText(dockLabel("🖱", getString(on ? R.string.lx_pad_on : R.string.lx_pad)));
        padButton.setTextColor(on ? theme.accent : theme.text);
        padButton.setBackground(tapBackground(on ? theme.accentSoft : 0x00000000, theme.hover, 16));
    }

    /**
     * The touchpad's settings, on a hold of the Mouse button.
     *
     * <p>The same three dials the Linux viewer's interaction sheet offers for
     * its Mouse method, in the same order and with the same ranges — pointer
     * speed, scroll direction, and how much of the screen the pad takes. They
     * are here rather than in the Settings window because this surface only
     * exists on the phone's display and only while the pad is up; a row in
     * Settings would be a control for something the user cannot see from
     * there, on a desktop where it can never appear.
     */
    private void showPadOptions() {
        if (padPopup != null && padPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        hideDrawer();
        padPopup = makePopup(buildPadOptionsView());
        showTrayPopup(padPopup, Gravity.CENTER_HORIZONTAL);
    }

    private View buildPadOptionsView() {
        int panelWidth = dp(280);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(14), dp(12), dp(14), dp(10));

        TextView title = new TextView(this);
        title.setText(getString(R.string.lx_pad_title));
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        panel.addView(title);

        TextView body = new TextView(this);
        body.setText(getString(R.string.lx_pad_body));
        body.setTextColor(theme.textDim);
        body.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        body.setPadding(0, dp(4), 0, dp(8));
        panel.addView(body, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        panel.addView(padSliderRow(getString(R.string.lx_pad_speed),
                DexPrefs.KEY_PAD_SPEED, DexPointer.MIN_SPEED, DexPointer.MAX_SPEED,
                DexPrefs.DEF_PAD_SPEED, panelWidth));
        panel.addView(padSliderRow(getString(R.string.lx_pad_size),
                DexPrefs.KEY_PAD_HEIGHT, DexPointer.MIN_HEIGHT, DexPointer.MAX_HEIGHT,
                DexPrefs.DEF_PAD_HEIGHT, panelWidth));

        TextView scrollName = new TextView(this);
        scrollName.setText(getString(R.string.lx_pad_scrolling));
        scrollName.setTextColor(theme.textDim);
        scrollName.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        scrollName.setPadding(dp(6), dp(6), 0, dp(4));
        panel.addView(scrollName);

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        boolean natural = DexPrefs.getBool(this, DexPrefs.KEY_PAD_NATURAL, DexPrefs.DEF_PAD_NATURAL);
        chips.addView(padChip(getString(R.string.lx_pad_natural), natural, true));
        chips.addView(padChip(getString(R.string.lx_pad_reverse), !natural, false));
        panel.addView(chips, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView foot = new TextView(this);
        foot.setText(getString(R.string.lx_pad_foot));
        foot.setTextColor(theme.textFaint);
        foot.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        foot.setPadding(dp(6), dp(10), dp(6), dp(2));
        panel.addView(foot, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return panel;
    }

    /**
     * One touchpad dial.
     *
     * <p>Committed on release, not live: both of these rebuild the pad's
     * windows, and doing that once per pixel of a drag would take the very
     * surface the finger is dragging on out from under it.
     */
    private View padSliderRow(String label, String key, int min, int max, int def, int panelWidth) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.setPadding(dp(4), dp(2), dp(4), dp(2));

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(theme.textDim);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(10.5f));
        name.setPadding(dp(6), 0, 0, 0);
        wrap.addView(name);

        SeekBar bar = new SeekBar(this);
        bar.setMax(max - min);
        bar.setProgress(Math.max(0, Math.min(max - min,
                DexPrefs.getInt(this, key, def) - min)));
        // Same null-checked tint as the volume rows, and for the same reason:
        // an OEM SeekBar style is free to supply neither drawable.
        android.graphics.PorterDuffColorFilter tint = new android.graphics.PorterDuffColorFilter(
                theme.accent, android.graphics.PorterDuff.Mode.SRC_IN);
        if (bar.getProgressDrawable() != null) bar.getProgressDrawable().setColorFilter(tint);
        if (bar.getThumb() != null) bar.getThumb().setColorFilter(tint);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int value, boolean fromUser) {
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                DexPrefs.put(LauncherActivity.this, key, seekBar.getProgress() + min);
                if (pointer == null) return;
                pointer.refresh();
                relayoutDock();
                // A taller pad moves the dock, and this flyout is anchored to
                // the dock — but a PopupWindow does not follow its anchor. Show
                // it again where the dock now is, rather than leave it lying
                // across the pad it just resized.
                if (DexPrefs.KEY_PAD_HEIGHT.equals(key)) {
                    dismissPopups();
                    showPadOptions();
                }
            }
        });
        wrap.addView(bar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        wrap.setLayoutParams(new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    /** Natural / reverse, as a pair of chips — the viewer sheet's own control. */
    private TextView padChip(String label, boolean selected, boolean natural) {
        TextView chip = new TextView(this);
        chip.setText(label);
        chip.setTextColor(selected ? 0xFFFFFFFF : theme.textDim);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11.5f));
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(14), dp(7), dp(14), dp(7));
        chip.setBackground(selected
                ? tapBackground(theme.accent, lighten(theme.accent), 14)
                : tapBackground(theme.field, theme.hover, 14));
        chip.setOnClickListener(v -> {
            DexPrefs.put(this, DexPrefs.KEY_PAD_NATURAL, natural);
            if (pointer != null) pointer.refresh();
            dismissPopups();
            showPadOptions();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        chip.setLayoutParams(lp);
        return chip;
    }

    // ── Dock: the home app ──

    /**
     * Does the phone's Home button / swipe-up gesture come back to this
     * desktop?
     *
     * <p>Only if we hold the home role. The manifest declares
     * {@code category.HOME}, so the shell is ELIGIBLE — but eligibility is not
     * the same as being chosen, and while the phone's own launcher holds the
     * role, Home from an app the desktop launched leaves the desktop entirely.
     * Back does not, which is why it is the one that already behaves.
     *
     * <p>There is no way to take the role from code: it is a user choice the
     * platform guards, and the most an app may do is ask. See
     * {@link #openHomeChooser}.
     *
     * <p>Static and Context-based so the Settings window can ask the same
     * question without a live desktop.
     */
    static boolean isDefaultHome(Context ctx) {
        try {
            ResolveInfo info = ctx.getPackageManager().resolveActivity(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                    PackageManager.MATCH_DEFAULT_ONLY);
            return info != null && info.activityInfo != null
                    && ctx.getPackageName().equals(info.activityInfo.packageName);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Ask to become the home app.
     *
     * <p>The role dialog first — one tap, in place, and it names us — falling
     * back to the phone's home-app screen where the role is unavailable (below
     * API 29, and on builds that have taken it out). Neither is something we
     * can answer on the user's behalf, and that is the point: taking over Home
     * is exactly the kind of change that should cost a deliberate yes.
     */
    static void openHomeChooser(Context ctx) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                android.app.role.RoleManager roles =
                        ctx.getSystemService(android.app.role.RoleManager.class);
                if (roles != null
                        && roles.isRoleAvailable(android.app.role.RoleManager.ROLE_HOME)) {
                    Intent ask = roles.createRequestRoleIntent(
                            android.app.role.RoleManager.ROLE_HOME);
                    ask.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(ask);
                    return;
                }
            } catch (Exception e) {
                DexLog.warn("home", "role request refused — falling back to settings", e);
            }
        }
        try {
            ctx.startActivity(new Intent(android.provider.Settings.ACTION_HOME_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            DexLog.warn("home", "no home-app screen on this phone", e);
            Toast.makeText(ctx, ctx.getString(R.string.lx_home_no_chooser),
                    Toast.LENGTH_LONG).show();
        }
    }

    /**
     * Offer the home role, once, on the phone's own screen.
     *
     * <p>Once: a prompt that returns every session is a prompt people learn to
     * dismiss without reading, and the answer is remembered either way — taking
     * the role settles it, and declining is a decision too. The Settings
     * window's Windows section carries the same action permanently, so "Not
     * now" is never a door that closes.
     */
    private void maybeOfferHome() {
        if (isFinishing() || !onPhone()) return;
        if (isDefaultHome(this)) return;
        if (DexPrefs.getBool(this, DexPrefs.KEY_HOME_ASKED, false)) return;
        if (taskbarView == null || taskbarView.getWindowToken() == null) return;
        DexLog.step("home", "phone's launcher holds the home role — offering to take it");
        dismissPopups();
        homePopup = makePopup(buildHomeView());
        showTrayPopup(homePopup, Gravity.CENTER_HORIZONTAL);
    }

    private View buildHomeView() {
        int panelWidth = dp(280);
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(10));

        TextView title = new TextView(this);
        title.setText(getString(R.string.lx_home_title));
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        panel.addView(title);

        TextView body = new TextView(this);
        body.setText(getString(R.string.lx_home_body));
        body.setTextColor(theme.textDim);
        body.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12));
        body.setPadding(0, dp(6), 0, dp(12));
        panel.addView(body, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        TextView later = new TextView(this);
        later.setText(getString(R.string.lx_home_not_now));
        later.setTextColor(theme.textDim);
        later.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        later.setGravity(Gravity.CENTER);
        later.setPadding(dp(16), dp(8), dp(16), dp(8));
        later.setBackground(tapBackground(0x00000000, theme.hover, 10));
        later.setOnClickListener(v -> {
            DexPrefs.put(this, DexPrefs.KEY_HOME_ASKED, true);
            dismissPopups();
        });
        buttons.addView(later);

        TextView confirm = new TextView(this);
        confirm.setText(getString(R.string.lx_home_set));
        confirm.setTextColor(0xFFFFFFFF);
        confirm.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        confirm.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        confirm.setGravity(Gravity.CENTER);
        confirm.setPadding(dp(18), dp(8), dp(18), dp(8));
        confirm.setBackground(tapBackground(theme.accent, lighten(theme.accent), 10));
        confirm.setOnClickListener(v -> {
            DexPrefs.put(this, DexPrefs.KEY_HOME_ASKED, true);
            dismissPopups();
            openHomeChooser(this);
        });
        LinearLayout.LayoutParams confirmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        confirmLp.leftMargin = dp(8);
        buttons.addView(confirm, confirmLp);

        panel.addView(buttons, new LinearLayout.LayoutParams(panelWidth,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return panel;
    }

    // ── Tray: exit DeX ──

    private void toggleExitPopup() {
        if (exitPopup != null && exitPopup.isShowing()) {
            dismissPopups();
            return;
        }
        dismissPopups();
        hideDrawer();
        exitPopup = makePopup(buildExitView());
        showTrayPopup(exitPopup, Gravity.END);
    }

    /**
     * Confirm flyout for leaving DeX. A tray popup rather than a dialog on
     * purpose: it inherits the taskbar's overlay window, so it is visible over
     * app windows — an Activity dialog would open behind whatever is
     * maximized, which is exactly when someone reaches for this button.
     */
    private View buildExitView() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(10));

        TextView title = new TextView(this);
        title.setText(getString(R.string.lx_exit_title));
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(14));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        panel.addView(title);

        TextView body = new TextView(this);
        // The extra sentence only where it is true — and where it warns about
        // the one thing this button does that nothing else here does: send the
        // user through a system chooser. See requestExit.
        body.setText(onPhone() && !pcAlive() && isDefaultHome(this)
                ? getString(R.string.lx_exit_body) + " " + getString(R.string.lx_exit_body_home)
                : getString(R.string.lx_exit_body));
        body.setTextColor(theme.textDim);
        body.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12));
        body.setPadding(0, dp(6), 0, dp(12));
        panel.addView(body, new LinearLayout.LayoutParams(dp(270),
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);

        TextView cancel = new TextView(this);
        cancel.setText(getString(R.string.lx_cancel));
        cancel.setTextColor(theme.textDim);
        cancel.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        cancel.setGravity(Gravity.CENTER);
        cancel.setPadding(dp(16), dp(8), dp(16), dp(8));
        cancel.setBackground(tapBackground(0x00000000, theme.hover, 10));
        cancel.setOnClickListener(v -> dismissPopups());
        buttons.addView(cancel);

        TextView confirm = new TextView(this);
        confirm.setText(getString(R.string.lx_exit_dex));
        confirm.setTextColor(0xFFFFFFFF);
        confirm.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
        confirm.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        confirm.setGravity(Gravity.CENTER);
        confirm.setPadding(dp(18), dp(8), dp(18), dp(8));
        confirm.setBackground(tapBackground(theme.danger, lighten(theme.danger), 10));
        confirm.setOnClickListener(v -> requestExit());
        LinearLayout.LayoutParams confirmLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        confirmLp.leftMargin = dp(8);
        buttons.addView(confirm, confirmLp);

        panel.addView(buttons, new LinearLayout.LayoutParams(dp(270),
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return panel;
    }

    /**
     * Ask the PC to end the session and put the phone back the way it was.
     *
     * It has to be the PC: the display belongs to scrcpy on the host, and so
     * does everything the desktop profile switched on here (freeform support,
     * the hidden-API policy, the caption service, the window daemon). All this
     * side can do is raise the request — which the queue logs, so an exit that
     * is never drained reads as a gap in the trace instead of a dead button.
     */
    private void requestExit() {
        dismissPopups();
        hideDrawer();
        DexLog.step("exit", "exit requested from the " + (onPhone() ? "dock" : "taskbar"));
        RequestProvider.enqueue("exit", "dex");
        // Raised even when nothing is listening: the queue is durable, and a PC
        // that is merely slow to poll must still get the real exit rather than
        // a phone that closed its own window and left the session up.
        //
        // But on the phone's own screen the queue may genuinely have nobody on
        // the other end — the desktop runs unplugged there — and then this is
        // the whole of the exit. Without this branch the dock's one
        // irreversible button would be the one that does nothing at all.
        if (onPhone() && !pcAlive()) {
            DexLog.step("exit", "no PC on the channel — closing the desktop here");
            if (pointer != null) pointer.detach();
            // A home screen cannot close itself: finishing the one the platform
            // has chosen just relaunches it, and Exit DeX would read as a dead
            // button. Hand the role back first — that IS the exit once the
            // desktop is what Home comes back to.
            if (isDefaultHome(this)) {
                DexLog.step("exit", "we hold the home role — handing it back on the way out");
                openHomeChooser(this);
            }
            finishAndRemoveTask();
            return;
        }
        Toast.makeText(this, getString(R.string.lx_exiting), Toast.LENGTH_LONG).show();
    }

    /**
     * Is there a computer driving this session?
     *
     * <p>Two independent answers, because either can be the stale one. The
     * window daemon's desktop display is authoritative but only while the
     * caption service is up and the daemon is answering; the PC's heartbeat
     * (see {@link #pcSeenAt}) needs neither, but lags a session that has only
     * just started. A yes from either is a yes.
     */
    private boolean pcAlive() {
        if (CaptionService.desktopDisplay() > Display.DEFAULT_DISPLAY) return true;
        return pcSeenAt > 0 && SystemClock.uptimeMillis() - pcSeenAt < PC_SILENCE_MS;
    }

    // ── Open-apps row (center of the taskbar) ──
    AppEntry findByPackage(String pkg) {
        for (AppEntry a : allApps) {
            if (a.component.getPackageName().equals(pkg)) return a;
        }
        return null;
    }

    /**
     * Resolve a stored desktop shortcut. An app update can rename its launcher
     * activity, which would orphan the icon — fall back to the package's
     * current entry point, and the next save rewrites the record.
     */
    AppEntry findByComponent(ComponentName component) {
        for (AppEntry a : allApps) {
            if (a.component.equals(component)) return a;
        }
        // Every Linux app shares one package: a removed one is gone, not
        // another app under the same name.
        if (LINUX_PKG.equals(component.getPackageName())) return null;
        return findByPackage(component.getPackageName());
    }

    /** Drop an app we just closed ourselves — no need to wait for the poll. */
    void appClosedLocally(String pkg) {
        if (runningPkgs.remove(pkg)) refreshOpenApps();
    }

    private void refreshOpenApps() {
        if (openAppsRow == null) return;
        openAppsRow.removeAllViews();
        // v20.28: drop temporary hides whose app has fully closed; refreshOpenApps is also
        // called by every other writer of runningPkgs/phonePkgs, so this keeps the set tight.
        if (!tempHiddenPkgs.isEmpty()) {
            java.util.Iterator<String> it = tempHiddenPkgs.iterator();
            while (it.hasNext()) {
                String p = it.next();
                if (!runningPkgs.contains(p) && !phonePkgs.contains(p)) it.remove();
            }
        }
        // Our own windows (Settings, Linux) never resolve to an AppEntry —
        // loadApps() skips our package — so the loop below drops them. Add them
        // by hand, or an open Linux window would have no taskbar presence at
        // all and a minimised one no way back.
        addOwnWindowTiles();
        for (String pkg : runningPkgs) {
            if (tempHiddenPkgs.contains(pkg)) continue;
            AppEntry entry = findByPackage(pkg);
            if (entry == null) continue;
            final AppEntry app = entry;

            ImageView icon = new ImageView(this);
            icon.setImageDrawable(app.icon);
            icon.setContentDescription(app.label);
            LinearLayout item = taskbarTile(icon);

            item.setOnClickListener(v -> launch(app)); // relaunch = refocus
            // right-click (forwarded by scrcpy) or long-press → app menu
            item.setOnContextClickListener(v -> {
                showTaskbarAppMenu(v, app);
                return true;
            });
            item.setOnLongClickListener(v -> {
                showTaskbarAppMenu(v, app);
                return true;
            });
            openAppsRow.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        // v20.27: apps running on the PHONE side (background tasks / live processes) also
        // get a tile, marked with a small 📱 badge. They are not windows on this desktop, so
        // a click casts them over; long-press offers 在手机屏幕显示 / 投到外接屏显示.
        for (String pkg : phonePkgs) {
            if (runningPkgs.contains(pkg)) continue;
            if (tempHiddenPkgs.contains(pkg)) continue;
            AppEntry entry = findByPackage(pkg);
            if (entry == null) continue;
            final AppEntry app = entry;
            final String phonePkg = pkg;
            ImageView icon = new ImageView(this);
            icon.setImageDrawable(app.icon);
            icon.setContentDescription(app.label);
            LinearLayout item = taskbarTile(icon, true);
            item.setTooltipText(app.label + " · 手机后台运行");
            item.setOnClickListener(v -> {
                dismissPopups();
                hideDrawer();
                openCastApp(phonePkg, "max");
            });
            item.setOnContextClickListener(v -> {
                showTaskbarAppMenu(v, app);
                return true;
            });
            item.setOnLongClickListener(v -> {
                showTaskbarAppMenu(v, app);
                return true;
            });
            openAppsRow.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    /**
     * One tile in the open-apps strip: an icon, and the line under it that says
     * the app is running.
     *
     * Shared by the two things that can be open on this display — an app, whose
     * icon is a Drawable, and one of our own windows, whose icon is an emoji —
     * and by both shells: Windows 11 draws a smaller icon over a longer
     * indicator and tucks it into a tighter corner radius, which is the whole
     * of the difference between them.
     *
     * Built on every app launch, long after the taskbar's own tree pass, so it
     * asks for its pointer here rather than relying on that walk.
     */
    private LinearLayout taskbarTile(View icon) {
        return taskbarTile(icon, false);
    }

    /** v20.27: phoneSide tiles carry a small 📱 badge and a green running dot. */
    private LinearLayout taskbarTile(View icon, boolean phoneSide) {
        LinearLayout item = new LinearLayout(this);
        item.setOrientation(LinearLayout.VERTICAL);
        item.setGravity(Gravity.CENTER_HORIZONTAL);
        item.setPadding(dp(compact ? 3 : 5), dp(4), dp(compact ? 3 : 5), dp(3));
        item.setBackground(tapBackground(0x00000000, theme.hover, theme.win11 ? 6 : 10));

        int side = theme.win11 ? dp(compact ? 22 : 26) : dp(compact ? 27 : 34);
        if (!phoneSide) {
            item.addView(icon, new LinearLayout.LayoutParams(side, side));
        } else {
            FrameLayout box = new FrameLayout(this);
            box.addView(icon, new FrameLayout.LayoutParams(side, side));
            TextView badge = new TextView(this);
            badge.setText("📱");
            badge.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(compact ? 7.5f : 8.5f));
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(roundedFill(0xCC1B2230, 4));
            FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                    dp(compact ? 13 : 15), dp(compact ? 13 : 15), Gravity.END | Gravity.BOTTOM);
            box.addView(badge, blp);
            item.addView(box, new LinearLayout.LayoutParams(side, side));
        }

        View dot = new View(this);
        dot.setBackground(roundedFill(phoneSide ? theme.positive : theme.accent, 2));
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(
                theme.win11 ? dp(compact ? 12 : 16) : dp(compact ? 10 : 12), dp(3));
        dotLp.topMargin = dp(theme.win11 ? 5 : 3);
        item.addView(dot, dotLp);

        DexCursors.apply(item, DexCursors.ROLE_HAND);
        return item;
    }

    /** Phone-side filter for the taskbar: system apps / preloads stay off the strip. */
    private boolean isSystemApp(String pkg) {
        try {
            android.content.pm.ApplicationInfo ai =
                    getPackageManager().getApplicationInfo(pkg, 0);
            boolean system = (ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
            boolean updated = (ai.flags
                    & android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
            return system && !updated;
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * Taskbar tiles for our own windows (Settings, Linux). They carry no
     * AppEntry, so they get an emoji glyph instead of an icon.
     *
     * The set comes from {@link OwnWindows} — the activities themselves, same
     * process — and NOT from the minimised broadcast, which is what it used to
     * be. Two things were wrong with that: an open-but-not-minimised window had
     * no tile at all (so the Linux session was invisible in the taskbar until
     * you hid it), and the one state that DID show a tile was the one that
     * depended on a caption, a hide transition and a broadcast all landing.
     * CaptionService's set is still consulted, but only to decide what a click
     * means: a hidden window has to be un-hidden through the service, since
     * `am start` does not clear the hidden flag.
     */
    private void addOwnWindowTiles() {
        LinkedHashSet<String> windows = new LinkedHashSet<>(OwnWindows.list());
        // Belt: a window minimised by the service but somehow not registered
        // still deserves its way back.
        windows.addAll(minimisedActivities);
        for (String activity : windows) {
            final String label;
            final String glyph;
            if (LinuxActivity.class.getName().equals(activity)) {
                label = getString(R.string.ln_label);
                glyph = "🐧";
            } else if (SettingsActivity.class.getName().equals(activity)) {
                label = getString(R.string.settings_label);
                glyph = "⚙"; // gear
            } else if (DockerActivity.class.getName().equals(activity)) {
                label = getString(R.string.dk_label);
                glyph = "🐳";
            } else if (TaskManagerActivity.class.getName().equals(activity)) {
                label = getString(R.string.tm_title);
                glyph = "📊";
            } else if (FileTransferActivity.class.getName().equals(activity)) {
                label = getString(R.string.ft_label);
                glyph = "📁";
            } else if (LinuxRemoteActivity.class.getName().equals(activity)) {
                label = getString(R.string.rm_label);
                glyph = "📡";
            } else if (LinuxSettingsActivity.class.getName().equals(activity)) {
                label = getString(R.string.ln_settings_title);
                glyph = "⚙"; // gear
            } else if (WebActivity.class.getName().equals(activity)) {
                label = getString(R.string.wb_label);
                glyph = "🌐"; // the drawer's own tile for it
            } else {
                continue;
            }

            TextView icon = new TextView(this);
            icon.setText(glyph);
            icon.setGravity(Gravity.CENTER);
            icon.setTextSize(TypedValue.COMPLEX_UNIT_PX,
                    theme.win11 ? sp(compact ? 15 : 18) : sp(compact ? 18 : 22));
            icon.setContentDescription(label);
            LinearLayout item = taskbarTile(icon);

            // Every launcher already starts with the "is it minimised?" check,
            // so one click handler covers restore and raise.
            final String target = activity;
            item.setOnClickListener(v -> {
                if (LinuxActivity.class.getName().equals(target)) {
                    launchLinux();
                } else if (DockerActivity.class.getName().equals(target)) {
                    launchDocker();
                } else if (TaskManagerActivity.class.getName().equals(target)) {
                    launchTaskManager();
                } else if (FileTransferActivity.class.getName().equals(target)) {
                    launchFileTransfer();
                } else if (LinuxRemoteActivity.class.getName().equals(target)) {
                    openLinuxRemote();
                } else if (LinuxSettingsActivity.class.getName().equals(target)) {
                    openLinuxSettings();
                } else if (WebActivity.class.getName().equals(target)) {
                    launchWeb();
                } else {
                    launchSettings();
                }
            });
            item.setOnContextClickListener(v -> {
                showOwnWindowMenu(v, target);
                return true;
            });
            item.setOnLongClickListener(v -> {
                showOwnWindowMenu(v, target);
                return true;
            });
            openAppsRow.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        addLinuxWindowTiles();
    }

    private void showOwnWindowMenu(View anchor, String activity) {
        showTileMenu(anchor, new String[]{getString(R.string.lw_close_window)},
                pick -> closeOwnWindowNamed(activity));
    }

    /**
     * A taskbar tile's right-click menu: {@code items} top to bottom, {@code pick} told the
     * index chosen. Where the taskbar is inside the desktop ({@link #overlaysBuried()}: a
     * Samsung phone's untrusted display, the Galaxy A13) a popup of it lies under every app
     * window over it — a window's Close opened behind that window (2026-11-24) — so there the
     * menu is a window of its own, which comes above them ({@link TaskbarMenuActivity}).
     */
    private void showTileMenu(View anchor, String[] items, java.util.function.IntConsumer pick) {
        if (!onPhone() && (overlaysBuried() || taskbarMenuAsWindow)) {
            TaskbarMenuActivity.show(this, anchor, items, pick);
            return;
        }
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        for (int i = 0; i < items.length; i++) menu.getMenu().add(0, i, i, items[i]);
        menu.setOnMenuItemClickListener(item -> {
            pick.accept(item.getItemId());
            return true;
        });
        menu.show();
    }

    /**
     * Close one of our windows from its taskbar tile. Below Android 14 none of our windows
     * wears a bar (CaptionService can draw none there), so nothing on the desktop closed
     * them: MIUI's floating-window handle has no ✕ either (Redmi Note 7, Android 10, the
     * file transfer window). The windows that ask first are asked, as their ✕ does
     * (OwnWindows.askToClose); any other has its task removed by this app itself
     * (ActivityManager.AppTask), which needs neither the daemon nor a task id.
     */
    private void closeOwnWindowNamed(String activity) {
        if (activity == null || activity.equals(LauncherActivity.class.getName())) return;
        if (OwnWindows.askToClose(this, -1, activity)) return;
        ActivityManager am = getSystemService(ActivityManager.class);
        if (am == null) return;
        for (ActivityManager.AppTask task : am.getAppTasks()) {
            ActivityManager.RecentTaskInfo info;
            try {
                info = task.getTaskInfo();
            } catch (IllegalArgumentException gone) {
                continue;
            }
            ComponentName top = info.topActivity;
            ComponentName base = info.baseActivity;
            if ((top != null && activity.equals(top.getClassName()))
                    || (base != null && activity.equals(base.getClassName()))) {
                task.finishAndRemoveTask();
                return;
            }
        }
    }

    /**
     * One tile per Linux app window (LinuxWindows), with the window's own icon
     * and title: they are separate tasks of our own package, so the PC's
     * running list cannot name them any more than it can our other windows.
     * A dialog over another window gets no tile of its own, as on any desktop.
     */
    private void addLinuxWindowTiles() {
        LinuxWindows lw = LinuxWindows.get(this);
        for (LinuxWindows.Entry e : lw.taskbar()) {
            ImageView icon = new ImageView(this);
            if (e.icon != null) {
                icon.setImageBitmap(e.icon);
            } else {
                icon.setImageResource(R.mipmap.ic_linux);
            }
            icon.setContentDescription(e.title());
            LinearLayout item = taskbarTile(icon);
            item.setTooltipText(e.title());
            final int task = e.taskId;
            item.setOnClickListener(v -> lw.raiseTask(task));
            item.setOnContextClickListener(v -> {
                showLinuxWindowMenu(v, task);
                return true;
            });
            item.setOnLongClickListener(v -> {
                showLinuxWindowMenu(v, task);
                return true;
            });
            openAppsRow.addView(item, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private void showLinuxWindowMenu(View anchor, int task) {
        showTileMenu(anchor, new String[]{
                getString(R.string.lx_maximize_restore),
                getString(R.string.lw_close_window),
        }, pick -> {
            if (pick == 0) {
                CaptionService.maximiseTask(task, !CaptionService.maximisedTask(task));
            } else {
                LinuxWindows.closeTask(task);
            }
        });
    }

    /**
     * Linux apps join the app list where their windows can open: a desktop
     * display, a container that is installed and ready, an ABI that runs it.
     */
    private boolean linuxAppsWanted() {
        return Linux.abiSupported() && !onPhone() && Linux.isInstalled(this)
                && "ready".equals(Linux.readStatus(this).phase);
    }

    /** When the guest's apps were last read; they change only when something is installed in there. */
    private long linuxAppsReadAt;

    /** Read the guest's apps again, off the main thread, and join them to the list when done. */
    private void loadLinuxApps(boolean force) {
        if (!linuxAppsWanted()) return;
        long now = SystemClock.uptimeMillis();
        if (!force && linuxAppsReadAt != 0 && now - linuxAppsReadAt < 120_000) return;
        linuxAppsReadAt = now;
        LinuxWindows.get(this).loadApps(() -> {
            if (!isDestroyed()) loadApps();
        });
    }

    /**
     * A Linux app's icon, with the desktop's Linux mark in its corner — the
     * same app is often on the phone too, and the two open very different
     * windows. One without an icon of its own gets the mark alone.
     */
    private Drawable linuxIcon(android.graphics.Bitmap bitmap) {
        Drawable mark = getDrawable(R.mipmap.ic_linux);
        if (bitmap == null) return mark;
        Drawable base = new android.graphics.drawable.BitmapDrawable(getResources(), bitmap);
        android.graphics.drawable.LayerDrawable layers =
                new android.graphics.drawable.LayerDrawable(new Drawable[]{base, mark});
        int side = dp(iconDp());
        int badge = Math.round(side * 0.42f);
        layers.setLayerSize(0, side, side);
        layers.setLayerSize(1, badge, badge);
        layers.setLayerGravity(1, Gravity.END | Gravity.BOTTOM);
        return layers;
    }

    private void showTaskbarAppMenu(View anchor, AppEntry app) {
        // v20.6 (TNT-inspired): the tile menu doubles as the window-mode menu.
        // v20.27: the first rows switch the app between the phone screen and the external
        // display (phone-side background apps now get tiles too), then the existing window
        // actions follow.
        DexLog.step("tilemenu", "menu for " + app.label + " anchor="
                + anchor.getWidth() + "x" + anchor.getHeight());
        boolean prevMenuAsWindow = taskbarMenuAsWindow;
        taskbarMenuAsWindow = true;
        try {
            CaptionService.refreshPinned();
            final String pkg = app.component.getPackageName();
            final boolean onExt = runningPkgs.contains(pkg);
            final boolean onPhoneIcon = phonePkgs.contains(pkg);
            final boolean onPhoneTask = phoneTaskPkgs.contains(pkg);
            final boolean pinned = CaptionService.isPinnedPkg(pkg);
            final List<String> labels = new ArrayList<>();
            final List<Runnable> actions = new ArrayList<>();

            if (onExt || onPhoneIcon) {
                labels.add("在手机屏幕显示");
                actions.add(() -> showAppOnPhone(app, onExt, onPhoneTask));
                labels.add("投到外接屏显示");
                actions.add(() -> showAppOnExternal(app, onExt));
            }
            // v20.28: declutter always-on background apps — hide this icon until the app is
            // closed & reopened (or the desktop restarts); nothing is killed.
            labels.add("临时隐藏图标（关闭重开恢复）");
            actions.add(() -> {
                tempHiddenPkgs.add(pkg);
                refreshOpenApps();
                Toast.makeText(this, "已临时隐藏：" + app.label + "（关闭并重新打开应用后恢复）",
                        Toast.LENGTH_SHORT).show();
            });

            labels.add(getString(R.string.lx_maximize_restore));
            actions.add(() -> {
                // Z50U standalone: the PC request queue has no pump here, so toggle
                // maximize/restore directly through wmd's WindowChrome. Fall back
                // to the upstream PC request channel only when no live task is known.
                if (!CaptionService.toggleMaximisePkg(pkg)) {
                    RequestProvider.enqueue("window", pkg);
                }
            });
            labels.add("手机比例小窗");
            actions.add(() -> {
                if (!CaptionService.setWindowModePkg(pkg, 1)) toastNoWindow();
            });
            labels.add("等比放大");
            actions.add(() -> {
                if (!CaptionService.setWindowModePkg(pkg, 2)) toastNoWindow();
            });
            labels.add("横屏适配（最大化）");
            actions.add(() -> {
                if (!CaptionService.setWindowModePkg(pkg, 3)) toastNoWindow();
            });
            labels.add("全屏显示");
            actions.add(() -> {
                if (!CaptionService.setWindowModePkg(pkg, 4)) toastNoWindow();
            });
            labels.add("恢复默认窗口");
            actions.add(() -> {
                if (!CaptionService.setWindowModePkg(pkg, 0)) toastNoWindow();
            });
            labels.add(getString(R.string.lx_close_app));
            actions.add(() -> {
                // Same for Close: end the app task through wmd on-device; drop the
                // icon immediately so the menu feels instant.
                boolean closed = CaptionService.closePkg(pkg);
                if (!closed && onPhoneIcon) {
                    // v20.28: a phone-side background app has no external task — close it
                    // by force-stopping its process (so reopening it restores a 临时隐藏 icon).
                    if (qsWm == null) qsWm = new WmClient();
                    final WmClient cc = qsWm;
                    cc.post(() -> {
                        try {
                            cc.forceStop(pkg);
                        } catch (Throwable ignored) {
                        }
                    });
                    phonePkgs.remove(pkg);
                    phoneTaskPkgs.remove(pkg);
                    closed = true;
                }
                if (!closed) RequestProvider.enqueue("close", pkg);
                appClosedLocally(pkg);
                Toast.makeText(this, getString(R.string.lx_closing, app.label),
                        Toast.LENGTH_SHORT).show();
            });
            labels.add(getString(R.string.lx_app_info));
            actions.add(() -> openAppInfo(app));
            labels.add(pinned ? "取消窗口置顶" : "窗口置顶");
            actions.add(() -> {
                // v20.7 (TNT): pin the window on top / release it.
                boolean on = !CaptionService.isPinnedPkg(pkg);
                if (!CaptionService.setPinnedPkg(pkg, on)) {
                    Toast.makeText(this, "窗口置顶：未找到运行中的窗口", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, (on ? "已置顶：" : "已取消置顶：") + app.label,
                            Toast.LENGTH_SHORT).show();
                }
            });
            labels.add("关闭其它应用");
            actions.add(() -> {
                // v20.7 (TNT): close every other app window, keep this one.
                if (!CaptionService.closeOthersPkg(pkg)) {
                    Toast.makeText(this, "关闭其它应用：未找到运行中的窗口", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, "已关闭其它应用", Toast.LENGTH_SHORT).show();
                }
            });
            labels.add("横屏小窗（19.5:9）");
            actions.add(() -> {
                if (!CaptionService.setWindowModePkg(pkg, 5)) toastNoWindow();
            });
            for (final int deg : new int[]{0, 90, 180, 270}) {
                labels.add("外接屏旋转 " + deg + "°" + (deg == 0 ? "（正向）" : ""));
                actions.add(() -> {
                    // v20.14: whole external display rotation (display-level, not this window).
                    if (qsWm == null) qsWm = new WmClient();
                    final WmClient rotClient = qsWm;
                    rotClient.post(() -> {
                        final String r = rotClient.tvRot(deg);
                        runOnUiThread(() -> Toast.makeText(this,
                                r != null ? "外接屏旋转 " + deg + "°" : "外接屏旋转失败：wmd 未响应",
                                Toast.LENGTH_SHORT).show());
                    });
                });
            }
            labels.add("竖屏全屏（全屏观看）");
            actions.add(() -> {
                // v20.19: 竖屏全屏（全屏观看）— flip this task to a real system fullscreen root
                // task (WINDOWMODE 6); WMS letterboxes it to a phone-proportioned window and
                // Douyin then draws its 「全屏观看」 entry (freeform / 最大化 hides it).
                if (CaptionService.setWindowModePkg(pkg, 6)) {
                    Toast.makeText(this, "竖屏全屏：" + app.label
                            + "（点顶部退出胶囊或 ESC 还原小窗）", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "竖屏全屏：未找到运行中的窗口", Toast.LENGTH_SHORT).show();
                }
            });

            showTileMenu(anchor, labels.toArray(new String[0]), pick -> {
                if (pick >= 0 && pick < actions.size() && actions.get(pick) != null) {
                    actions.get(pick).run();
                }
            });
        } finally {
            taskbarMenuAsWindow = prevMenuAsWindow;
        }
    }

    private void toastNoWindow() {
        Toast.makeText(this, "窗口模式：未找到运行中的窗口", Toast.LENGTH_SHORT).show();
    }

    /** v20.27: "在手机屏幕显示" — raise the phone copy, or move an external task back. */
    private void showAppOnPhone(AppEntry app, boolean onExt, boolean onPhoneTask) {
        final String pkg = app.component.getPackageName();
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        if (onPhoneTask) {
            client.post(() -> {
                boolean ok = client.focusPhone(pkg);
                runOnUiThread(() -> {
                    Toast.makeText(this, ok ? "已切到手机屏幕：" + app.label
                                    : "已在手机屏幕显示：" + app.label, Toast.LENGTH_SHORT).show();
                    if (ok) handler.postDelayed(phoneAppPoll, 600L);
                });
            });
            return;
        }
        if (onExt) {
            Toast.makeText(this, "正在把 " + app.label + " 切回手机屏幕…", Toast.LENGTH_SHORT).show();
            client.post(() -> {
                final String r = client.pullPkg(pkg);
                runOnUiThread(() -> {
                    Toast.makeText(this, r != null ? "已切回手机屏幕：" + app.label
                                    : "切回失败：" + app.label + "（应用可能不允许跨屏移动）",
                            Toast.LENGTH_SHORT).show();
                    if (r != null) {
                        runningPkgs.remove(pkg);
                        phonePkgs.add(pkg);
                        phoneTaskPkgs.add(pkg);
                        refreshOpenApps();
                        handler.postDelayed(phoneAppPoll, 800L);
                    }
                });
            });
            return;
        }
        // Only a background process on the phone (no task yet, nothing on the TV): let
        // FOCUSPHONE launch its launcher activity on display 0.
        client.post(() -> {
            boolean ok = client.focusPhone(pkg);
            runOnUiThread(() -> {
                Toast.makeText(this, ok ? "已在手机屏幕显示：" + app.label
                                : "无法在手机屏幕显示：" + app.label, Toast.LENGTH_SHORT).show();
                handler.postDelayed(phoneAppPoll, 600L);
            });
        });
    }

    /** v20.27: "投到外接屏显示" — focus its external window, or cast it from the phone. */
    private void showAppOnExternal(AppEntry app, boolean onExt) {
        final String pkg = app.component.getPackageName();
        if (onExt) {
            boolean ok = CaptionService.focusPkg(pkg);
            Toast.makeText(this, ok ? "已切到外接屏：" + app.label : "正在切换到外接屏…",
                    Toast.LENGTH_SHORT).show();
            if (ok) return;
        }
        dismissPopups();
        openCastApp(pkg, "max");
    }

    private void openAppInfo(AppEntry app) {
        Intent intent = new Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + app.component.getPackageName()))
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        ActivityOptions opts = shapeForDesktop(ActivityOptions.makeBasic(),
                new Rect(size.x / 4, size.y / 8, size.x * 3 / 4, size.y * 7 / 8));
        try {
            startActivity(intent, opts.toBundle());
        } catch (Exception e) {
            Toast.makeText(this, getString(R.string.lx_cannot_open_app_info),
                    Toast.LENGTH_SHORT).show();
        }
    }

    // ── Desktop widgets: picker + the bind/configure detours ──

    /**
     * The "Add widget" panel: every provider on the phone, grouped by app,
     * with the provider's own preview image where it ships one. Opened from
     * the desktop's right-click menu; the cell that was clicked is where the
     * widget will try to land.
     */
    void showWidgetPicker(int prefCol, int prefRow) {
        dismissPopups();
        hideDrawer();
        // the picker lives in the activity window — make sure it is in front
        bringDesktopForward();

        List<AppWidgetProviderInfo> providers = new ArrayList<>();
        try {
            providers.addAll(widgetManager.getInstalledProviders());
        } catch (Exception e) {
            DexLog.warn("widgets", "cannot list widget providers", e);
        }

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(18), dp(14), dp(18), dp(12));

        TextView title = new TextView(this);
        title.setText(getString(R.string.lx_widgets));
        title.setTextColor(theme.text);
        title.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(15));
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setPadding(dp(4), 0, 0, dp(6));
        panel.addView(title);

        if (providers.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(getString(R.string.lx_no_widgets));
            empty.setTextColor(theme.textFaint);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(12.5f));
            empty.setPadding(dp(4), dp(8), dp(4), dp(10));
            panel.addView(empty);
        } else {
            panel.addView(buildWidgetList(providers, prefCol, prefRow),
                    new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }

        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        int w = Math.min(dp(460), size.x * 4 / 5);
        int h = providers.isEmpty()
                ? ViewGroup.LayoutParams.WRAP_CONTENT
                : Math.min(dp(560), size.y * 3 / 4);
        widgetPicker = new PopupWindow(panel, w, h);
        widgetPicker.setBackgroundDrawable(roundedFill(theme.card(), 16));
        widgetPicker.setOutsideTouchable(true);
        widgetPicker.setFocusable(true);    // Esc closes it, like a dialog
        widgetPicker.setElevation(dp(16));
        DexFonts.applyTo(this, panel);
        DexCursors.decorate(panel);   // built inline, so makePopup misses it
        widgetPicker.showAtLocation(rootFrame, Gravity.CENTER, 0, 0);
        Glass.apply(this, widgetPicker, uiDensity);
    }

    /** One app-group after another, each provider a row with preview + size. */
    private View buildWidgetList(List<AppWidgetProviderInfo> providers,
                                 int prefCol, int prefRow) {
        PackageManager pm = getPackageManager();

        // group by app, sorted by app label — the order people scan a list in
        List<String> pkgOrder = new ArrayList<>();
        java.util.Map<String, List<AppWidgetProviderInfo>> byPkg = new java.util.HashMap<>();
        java.util.Map<String, CharSequence> labels = new java.util.HashMap<>();
        java.util.Map<String, Drawable> icons = new java.util.HashMap<>();
        for (AppWidgetProviderInfo info : providers) {
            String pkg = info.provider.getPackageName();
            if (!byPkg.containsKey(pkg)) {
                byPkg.put(pkg, new ArrayList<>());
                pkgOrder.add(pkg);
                try {
                    android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                    labels.put(pkg, ai.loadLabel(pm));
                    icons.put(pkg, ai.loadIcon(pm));
                } catch (Exception e) {
                    labels.put(pkg, pkg);
                }
            }
            byPkg.get(pkg).add(info);
        }
        pkgOrder.sort((a, b) -> labels.get(a).toString()
                .compareToIgnoreCase(labels.get(b).toString()));

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (String pkg : pkgOrder) {
            LinearLayout header = new LinearLayout(this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setPadding(dp(4), dp(10), dp(4), dp(4));
            Drawable appIcon = icons.get(pkg);
            if (appIcon != null) {
                ImageView iv = new ImageView(this);
                iv.setImageDrawable(appIcon);
                header.addView(iv, new LinearLayout.LayoutParams(dp(18), dp(18)));
            }
            TextView appName = new TextView(this);
            appName.setText(labels.get(pkg));
            appName.setTextColor(theme.textFaint);
            appName.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
            appName.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            appName.setSingleLine(true);
            appName.setEllipsize(TextUtils.TruncateAt.END);
            appName.setPadding(dp(8), 0, 0, 0);
            header.addView(appName);
            list.addView(header, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            for (AppWidgetProviderInfo info : byPkg.get(pkg)) {
                list.addView(widgetPickerRow(info, icons.get(pkg), prefCol, prefRow),
                        new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    private View widgetPickerRow(AppWidgetProviderInfo info, Drawable appIcon,
                                 int prefCol, int prefRow) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(6), dp(8), dp(6));
        row.setBackground(tapBackground(0x00000000, theme.hover, 12));

        Drawable preview = null;
        try {
            preview = info.loadPreviewImage(this, uiDensity);
        } catch (Exception ignored) {
        }
        ImageView pv = new ImageView(this);
        pv.setImageDrawable(preview != null ? preview : appIcon);
        pv.setScaleType(ImageView.ScaleType.FIT_CENTER);
        LinearLayout.LayoutParams pvLp = new LinearLayout.LayoutParams(dp(96), dp(60));
        row.addView(pv, pvLp);

        LinearLayout text = new LinearLayout(this);
        text.setOrientation(LinearLayout.VERTICAL);
        text.setPadding(dp(12), 0, 0, 0);
        TextView name = new TextView(this);
        CharSequence label = null;
        try {
            label = info.loadLabel(getPackageManager());
        } catch (Exception ignored) {
        }
        name.setText(label != null ? label : info.provider.getShortClassName());
        name.setTextColor(theme.text);
        name.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(13));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(name);
        TextView cells = new TextView(this);
        int[] span = desktopGrid.spanFor(info);
        cells.setText(span[0] + " × " + span[1]);
        cells.setTextColor(theme.textFaint);
        cells.setTextSize(TypedValue.COMPLEX_UNIT_PX, sp(11));
        text.addView(cells);
        row.addView(text, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        row.setOnClickListener(v -> {
            dismissPopups();
            addWidgetFlow(info, prefCol, prefRow);
        });
        return row;
    }

    /**
     * Allocate an id and walk it through bind → configure → place. Straight
     * through when the PC granted us bind (`cmd appwidget grantbind`);
     * otherwise via the system's confirmation dialog, opened as a desktop
     * window like everything else here — but from a task of its own, because
     * launch bounds belong to the task the started activity lands in (see
     * {@link WidgetDetourActivity}).
     */
    private void addWidgetFlow(AppWidgetProviderInfo info, int col, int row) {
        // One add at a time. finishActivity cannot reach the detour any more:
        // it matches on the result link, and the detour now runs from a task
        // this one did not start it for a result in. So it is closed by name,
        // unconditionally — an add that binds silently still has to clear a
        // dialog a previous add left standing. Releasing the previous id first
        // is what makes that detour's parting report harmless: it can no
        // longer match pendingWidgetId.
        WidgetDetourActivity.dismiss();
        abandonPendingWidget();     // a superseded add must not leak its id
        int id;
        try {
            id = widgetHost.allocateAppWidgetId();
        } catch (Exception e) {
            DexLog.warn("widgets", "cannot allocate a widget id", e);
            Toast.makeText(this, getString(R.string.lx_widget_failed),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        pendingWidgetId = id;
        pendingWidgetInfo = info;
        pendingWidgetCol = col;
        pendingWidgetRow = row;
        // survives the process dying mid-detour — reconciled by onCreate
        DexPrefs.prefs(this).edit().putInt(KEY_PENDING_WIDGET, id).apply();
        boolean bound = false;
        try {
            bound = widgetManager.bindAppWidgetIdIfAllowed(
                    id, info.getProfile(), info.provider, null);
        } catch (Exception e) {
            DexLog.warn("widgets", "bindAppWidgetIdIfAllowed threw for "
                    + info.provider.flattenToShortString(), e);
        }
        if (bound) {
            if (DexWidgetHost.needsConfigure(info)) {
                startDetour(WidgetDetourActivity.STAGE_CONFIGURE, id, info);
            } else {
                placePendingWidget();
            }
            return;
        }
        startDetour(WidgetDetourActivity.STAGE_BIND, id, info);
    }

    /**
     * Hand a system detour to a task of its own. Both rects ride along: the
     * stage's rect sizes the detour's task, and the other is there so it can
     * size a second stage without needing the desktop's density.
     */
    private void startDetour(int stage, int id, AppWidgetProviderInfo info) {
        Rect bind = desktopWindowRect(dp(520), dp(560));
        Rect configure = desktopWindowRect(dp(640), dp(680));
        Intent detour = new Intent(this, WidgetDetourActivity.class)
                // A task of its own — the whole point. NOT MULTIPLE_TASK: one
                // detour task ever is what keeps a stray one findable and
                // closable.
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(WidgetDetourActivity.EXTRA_STAGE, stage)
                .putExtra(WidgetDetourActivity.EXTRA_DISPLAY, getDisplay().getDisplayId())
                .putExtra(WidgetDetourActivity.EXTRA_BOUNDS_BIND, bind)
                .putExtra(WidgetDetourActivity.EXTRA_BOUNDS_CONFIGURE, configure)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, info.provider)
                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_PROVIDER_PROFILE, info.getProfile());
        try {
            startActivity(detour, desktopWindowOptions(
                    stage == WidgetDetourActivity.STAGE_BIND ? bind : configure));
        } catch (Exception e) {
            DexLog.warn("widgets", "widget detour could not open", e);
            abandonPendingWidget();
            Toast.makeText(this, getString(R.string.lx_widget_failed),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void placePendingWidget() {
        int id = pendingWidgetId;
        AppWidgetProviderInfo info = pendingWidgetInfo;
        int col = pendingWidgetCol, row = pendingWidgetRow;
        pendingWidgetId = -1;
        pendingWidgetInfo = null;
        if (id < 0 || info == null || desktopGrid == null) return;
        if (desktopGrid.addWidget(id, info, col, row)) {
            DexLog.step("widgets", "placed " + info.provider.flattenToShortString()
                    + " as widget " + id);
        } else {
            try {
                widgetHost.deleteAppWidgetId(id);
            } catch (Exception ignored) {
            }
            Toast.makeText(this, getString(R.string.lx_no_room), Toast.LENGTH_SHORT).show();
        }
        // cleared AFTER the record exists: dying between the two leaves the id
        // both recorded and marked pending, which releaseOrphanedAdd forgives —
        // the reverse order would leak it
        DexPrefs.prefs(this).edit().remove(KEY_PENDING_WIDGET).apply();
    }

    private void abandonPendingWidget() {
        if (pendingWidgetId >= 0) {
            try {
                widgetHost.deleteAppWidgetId(pendingWidgetId);
            } catch (Exception ignored) {
            }
            DexPrefs.prefs(this).edit().remove(KEY_PENDING_WIDGET).apply();
        }
        pendingWidgetId = -1;
        pendingWidgetInfo = null;
    }

    /**
     * Release the id a previous life of this activity allocated and then died
     * on, mid bind/configure. Skipped when the id made it into the desktop
     * records — that means the add actually completed and only the marker
     * survived the crash window between saving and clearing.
     */
    private void releaseOrphanedAdd() {
        int orphan = DexPrefs.prefs(this).getInt(KEY_PENDING_WIDGET, -1);
        if (orphan < 0) return;
        if (!isRecordedWidget(orphan)) {
            try {
                widgetHost.deleteAppWidgetId(orphan);
            } catch (Exception ignored) {
            }
            DexLog.step("widgets", "released widget id " + orphan
                    + " orphaned by a death mid-add");
        }
        DexPrefs.prefs(this).edit().remove(KEY_PENDING_WIDGET).apply();
    }

    /** Is this id on the desktop? Then the add completed and only a marker survived. */
    private boolean isRecordedWidget(int id) {
        for (String record : DexPrefs.prefs(this)
                .getString(DesktopGrid.KEY_WIDGETS, "").split("\\|")) {
            if (record.startsWith(id + ":")) return true;
        }
        return false;
    }

    /** Centered rect for a desktop window of this size, clamped to the display. */
    Rect desktopWindowRect(int wPx, int hPx) {
        // Settings, Linux, Docker, the Web viewer, the Task Manager and the
        // File transfer window all ask for a rect in the high hundreds of dp
        // — sizes chosen for a 1920x1080
        // desktop. On a 381dp-wide phone every one of them clamps to the same
        // nine tenths of the screen, which is a window with a sliver of
        // wallpaper around it and the dock across its foot. Maximize instead,
        // for the reason nextWindowBounds gives.
        if (onPhone()) return nextWindowBounds();
        Point size = displaySize();
        // Centred in the room above the taskbar, as an app's window is
        // (DisplaySize.newWindow). Centred on the whole display, File transfer
        // ran 28px under the taskbar on a Galaxy S25 Ultra's 1518px-high desktop.
        int room = size.y - bottomReserve();
        int w = Math.min(wPx, size.x * 9 / 10);
        int h = Math.min(hPx, room * 9 / 10);
        int x = (size.x - w) / 2;
        int y = (room - h) / 2;
        return new Rect(x, y, x + w, y + h);
    }

    /**
     * The same rect for one of OUR windows, but put back where that window was
     * last left.
     *
     * Our own windows are keyed on the activity rather than the package,
     * because six of them share one package name — see
     * {@link WindowMemory#keyFor(Context, String, String)}. The centred default
     * below is what a window that has never been moved still gets.
     */
    private Rect desktopWindowRect(Class<?> own, int wPx, int hPx) {
        // Nothing to recall on the phone: every window there opens maximized,
        // and a rect scaled down from a 1920x1080 desktop would land a window
        // somewhere in the middle of a screen that has room for one.
        if (onPhone()) return nextWindowBounds();
        Rect remembered = WindowMemory.recall(this, WindowMemory.keyFor(this, own),
                displaySize(), bottomReserve());
        return remembered != null ? remembered : desktopWindowRect(wPx, hPx);
    }

    /** The desktop display in pixels — what every launch rect is clamped against. */
    private Point displaySize() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        return size;
    }

    /**
     * Freeform launch options for a rect on this display. NEW-TASK LAUNCHES
     * ONLY: bounds and windowing mode are applied to the TASK the activity
     * resolves into, so handing these to a start that joins our own task
     * resizes the desktop itself.
     */
    Bundle desktopWindowOptions(Rect bounds) {
        return shapeForDesktop(ActivityOptions.makeBasic(), bounds).toBundle();
    }

    /**
     * Stamp "this belongs on the desktop, freeform, at this rect" onto options.
     *
     * MUTATES rather than replaces, because one caller ({@link WidgetLaunch})
     * hands us the PLATFORM'S own options for a click inside a widget — they
     * carry the provider's transition, its shared elements and the
     * background-start mode that lets the send through at all, and rebuilding
     * would drop every one of them.
     *
     * setLaunchWindowingMode is hidden API, reachable only because the PC sets
     * hidden_api_policy=1: bounds alone are not honored on a decoration-free
     * display.
     */
    @Override
    public ActivityOptions shapeForDesktop(ActivityOptions opts, Rect bounds, int displayId) {
        // -1 is a real value to the framework; leaving the field unset is what
        // lets a click from an already-detached view inherit ours instead.
        if (displayId >= 0) opts.setLaunchDisplayId(displayId);
        if (bounds != null) opts.setLaunchBounds(bounds);
        // Kept for withoutLaunchDisplay: the retry there cannot read the bounds back
        // off a Bundle (ActivityOptions.fromBundle is hidden), and a window that opens
        // in the corner of the screen instead of where it was asked for reads as a bug.
        if (bounds != null) lastShapedBounds = new Rect(bounds);
        Z50UCompat.applyFreeformWindowingMode(opts);
        return opts;
    }

    private ActivityOptions shapeForDesktop(ActivityOptions opts, Rect bounds) {
        return shapeForDesktop(opts, bounds, displayId());
    }

    /**
     * Launch options for a window opened by clicking a notification, or null
     * when no desktop is live.
     *
     * Static, and reached through the live-desktop reference, because the
     * caller is {@link DexNotifications} — a Service, which has no display of
     * its own and would otherwise open the app on the phone's screen. See the
     * note on its {@code send}.
     *
     * The app's remembered rect, so a notification opens its app in the same
     * place the drawer or a taskbar icon would. The cascade is the fallback for
     * an app that has never been moved, exactly as it is for every other
     * launch — a notification is not a special kind of window.
     */
    static Bundle notificationLaunchOptions(String pkg) {
        LauncherActivity desktop = liveDesktop();
        if (desktop == null || pkg == null || pkg.isEmpty()) return null;
        try {
            return desktop.desktopWindowOptions(desktop.windowBoundsFor(pkg));
        } catch (Exception e) {
            DexLog.warn("notifications", "cannot shape a window for " + pkg, e);
            return null;
        }
    }

    /** Display of the live OAD desktop, or -1 when there is no external desktop. */
    static int notificationDesktopDisplayId() {
        LauncherActivity desktop = liveDesktop();
        if (desktop == null) return -1;
        int id = desktop.displayId();
        return id > 0 ? id : -1;
    }

    /** The freeform rect a notification-opened app should get on the desktop, or null. */
    static Rect notificationLaunchBounds(String pkg) {
        LauncherActivity desktop = liveDesktop();
        if (desktop == null || pkg == null || pkg.isEmpty()) return null;
        try {
            return desktop.windowBoundsFor(pkg);
        } catch (Exception e) {
            return null;
        }
    }

    /** Never -1 in practice; a caller holding a detached view gets "leave it unset". */
    @Override
    public int displayId() {
        Display display = getDisplay();
        return display != null ? display.getDisplayId() : -1;
    }

    @Override
    public Context desktopContext() {
        return this;
    }

    /**
     * Open the app behind a widget that has not drawn yet — the placeholder
     * tap the platform would otherwise start with no options at all.
     *
     * Resolved through LauncherApps rather than rebuilt as an ACTION_MAIN
     * intent, because that is what keeps a work-profile or Dual-App widget
     * opening the right user's copy.
     */
    void launchWidgetApp(AppWidgetProviderInfo info, View tapped) {
        if (info == null || tapped == null) return;
        try {
            LauncherApps apps = getSystemService(LauncherApps.class);
            List<LauncherActivityInfo> activities = apps.getActivityList(
                    info.provider.getPackageName(), info.getProfile());
            if (activities.isEmpty()) return;
            LauncherActivityInfo target = activities.get(0);
            // Where the tap came from — some apps animate out of it.
            int[] at = new int[2];
            tapped.getLocationOnScreen(at);
            Rect from = new Rect(at[0], at[1],
                    at[0] + tapped.getWidth(), at[1] + tapped.getHeight());
            apps.startMainActivity(target.getComponentName(), target.getUser(), from,
                    desktopWindowOptions(windowBoundsFor(info.provider.getPackageName())));
        } catch (Exception e) {
            DexLog.warn("widgets", "cannot open the app behind "
                    + info.provider.flattenToShortString(), e);
        }
    }

    private void updateClock() {
        Date now = new Date();
        Locale locale = Locale.getDefault();
        if (clockView != null) {
            clockView.setText(new SimpleDateFormat("HH:mm", locale).format(now));
        }
        if (dateView != null) {
            dateView.setText(new SimpleDateFormat("EEE, d MMM", locale).format(now));
        }
    }

    private void loadApps() {
        PackageManager pm = getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        allApps.clear();
        for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
            if (ri.activityInfo == null) continue;
            if (getPackageName().equals(ri.activityInfo.packageName)) continue;
            allApps.add(new AppEntry(
                    ri.loadLabel(pm),
                    ri.loadIcon(pm),
                    new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)));
        }
        // Linux apps beside the Android ones, each opening as a window of its
        // own on this desktop. The list is read off the main thread
        // (loadLinuxApps) and simply joins whenever this runs next.
        if (linuxAppsWanted()) {
            LinuxWindows lw = LinuxWindows.get(this);
            for (LinuxApps.App a : lw.apps()) {
                allApps.add(new AppEntry(a.name, linuxIcon(lw.appIcon(a)),
                        new ComponentName(LINUX_PKG, a.id), a));
            }
        }
        allApps.sort((a, b) -> a.label.toString().compareToIgnoreCase(b.label.toString()));
        filter("");
        refreshOpenApps();
        // desktop shortcuts are stored as components and resolved against this
        // list, so they can only be built once it exists
        if (desktopGrid != null) desktopGrid.reload();
        // AFTER the grid: the Start menu pins what is on the desktop, and the
        // menu itself was built by buildUi before either list existed. A no-op
        // under the DeX shell.
        fillStartPinned();
    }

    private void filter(String query) {
        shownApps.clear();
        String q = query.trim().toLowerCase(Locale.getDefault());
        for (AppEntry app : allApps) {
            if (q.isEmpty()
                    || app.label.toString().toLowerCase(Locale.getDefault()).contains(q)
                    || app.component.getPackageName().toLowerCase(Locale.getDefault()).contains(q)) {
                shownApps.add(app);
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
        // Typing is what puts the Start menu on its list page — see
        // updateStartMode. A no-op under the DeX shell.
        updateStartMode();
    }

    private void loadRecents() {
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        String stored = prefs.getString(KEY_RECENTS, "");
        for (String flat : stored.split("\\|")) {
            if (!flat.isEmpty()) recents.add(flat);
        }
    }

    private void saveRecents() {
        StringBuilder sb = new StringBuilder();
        for (String flat : recents) {
            if (sb.length() > 0) sb.append('|');
            sb.append(flat);
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_RECENTS, sb.toString()).apply();
    }

    private void noteRecent(ComponentName cn) {
        String flat = cn.flattenToString();
        recents.remove(flat);
        List<String> ordered = new ArrayList<>(recents);
        recents.clear();
        recents.add(flat);
        for (String s : ordered) {
            if (recents.size() >= MAX_RECENTS) break;
            recents.add(s);
        }
        saveRecents();
    }

    /** Launch windowed from the first frame; relaunching refocuses the task. */
    void launch(AppEntry app) {
        lastLaunchUptime = SystemClock.uptimeMillis();
        if (overlayBackdropActive) {
            overlayLaunchPending = true;
        }
        hideDrawer();
        dismissPopups();
        // v20.28: opening (or reopening) an app brings its taskbar icon back after 临时隐藏.
        if (tempHiddenPkgs.remove(app.component.getPackageName())) refreshOpenApps();
        if (app.linux != null) {
            // Every launch is a new window, as running the program again would
            // be on any desktop; the app decides whether it is a second one.
            noteRecent(app.component);
            LinuxWindows.get(this).launch(app.linux);
            Toast.makeText(this, getString(R.string.lw_opening, app.label), Toast.LENGTH_SHORT).show();
            return;
        }
        // A minimised app is already running; it just needs un-hiding. `am start` does
        // NOT clear the hidden flag — measured: the task stays visible=false and the
        // click appears to do nothing — so ask CaptionService, which owns the window
        // connection, to restore it instead of launching a second time.
        final String pkg = app.component.getPackageName();
        if (minimisedPkgs.contains(pkg)) {
            sendBroadcast(new Intent(ACTION_RESTORE)
                    .setPackage(getPackageName())
                    .putExtra("pkg", pkg));
            // Only CaptionService knows which task that package's minimised window is, and
            // it is restarted on every reconnect. If the restore is not acknowledged — the
            // pin disappears once the window is back — assume nobody is listening and start
            // the app normally, so the icon is never a dead end.
            handler.postDelayed(() -> {
                if (!minimisedPkgs.contains(pkg)) return;
                minimisedPkgs.remove(pkg);
                startWindowed(app);
            }, RESTORE_FALLBACK_MS);
            return;
        }
        // v20: an already-visible window is refocused in place instead of relaunched
        // through startWindowed(). Relaunching from the background desktop task raises the
        // full-screen HOME task and hides every other freeform window on MyOS.
        if (!onPhone() && runningPkgs.contains(pkg) && CaptionService.focusPkg(pkg)) {
            return;
        }
        startWindowed(app);
    }

    /**
     * How long a restore gets before the click falls back to a plain launch.
     *
     * Must clear a WORKING restore comfortably — the un-hide is a transition, and the pin
     * is only dropped by the poll that sees it committed. Firing early would re-launch a
     * window that is already on its way back, and a launch carries bounds, so it would
     * resize it too.
     */
    private static final long RESTORE_FALLBACK_MS = 2_000L;

    private Rect castWindowBounds() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        int[] r = DisplaySize.newWindow(size.x, size.y, uiDensity, bottomReserve(),
                topSystemInset(), "maximized",
                DexPrefs.getString(this, DexPrefs.KEY_WINDOW_SIZE, DexPrefs.DEF_WINDOW_SIZE),
                cascade);
        return new Rect(r[0], r[1], r[0] + r[2], r[1] + r[3]);
    }

    /** Z50U: fetch the launchable entry for a package and open it maximized on the TV display. */
    private void openCastApp(String pkg, String mode) {
        PackageManager pm = getPackageManager();
        AppEntry entry = null;
        for (AppEntry a : allApps) {
            if (pkg.equals(a.component.getPackageName())) {
                entry = a;
                break;
            }
        }
        if (entry == null) {
            try {
                Intent launch = pm.getLaunchIntentForPackage(pkg);
                ComponentName cn = launch == null ? null : launch.getComponent();
                if (cn == null) {
                    Toast.makeText(this, "该应用没有可投屏的启动入口", Toast.LENGTH_SHORT).show();
                    return;
                }
                CharSequence label = pkg;
                android.graphics.drawable.Drawable icon = null;
                try {
                    android.content.pm.ActivityInfo ai = pm.getActivityInfo(cn, 0);
                    label = ai.loadLabel(pm);
                    icon = ai.loadIcon(pm);
                } catch (Exception ignored) {
                }
                entry = new AppEntry(label, icon, cn);
            } catch (Exception e) {
                Toast.makeText(this, "无法打开 " + pkg, Toast.LENGTH_SHORT).show();
                return;
            }
        }
        final boolean video = isVideoPackage(pkg);
        final boolean phoneFullCast = "pfull".equals(mode);
        final AppEntry targetEntry = entry;
        if (qsWm == null) qsWm = new WmClient();
        final WmClient client = qsWm;
        // Video-fit is content-aware: wmd captures the external display, detects the
        // real video rectangle (black bars + flat UI bars) and applies a SurfaceFlinger
        // projection crop; wm size is unchanged.
        // v20.19: 竖屏全屏 casts run as a system fullscreen task that WMS letterboxes to a
        // phone-proportioned window — leave 去黑边 off there (a projection crop would zoom
        // the letterbox and misalign taps on the app's own 「全屏观看」 button).
        client.post(() -> {
            String reply = client.tvFit(video && !phoneFullCast);
            boolean ok = reply != null && reply.startsWith("OK ");
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                Runnable launch = () -> {
                    if (isFinishing() || isDestroyed()) return;
                    final boolean asWindow = "window".equals(mode);
                    final boolean asFull = "full".equals(mode);
                    final boolean asPhoneFull = "pfull".equals(mode);
                    startWindowed(targetEntry, !asWindow, true);
                    if (asFull) {
                        // v20.12: fullscreen = the OAD chrome fullscreen mode (WINDOWMODE 4);
                        // the chrome attaches to the new task a moment after it starts, so
                        // try a few times until the task is tracked.
                        final int[] tries = {0};
                        final Runnable[] arm = new Runnable[1];
                        arm[0] = () -> {
                            if (isFinishing() || isDestroyed() || tries[0] >= 8) return;
                            tries[0]++;
                            if (!CaptionService.setWindowModePkg(pkg, 4)) {
                                handler.postDelayed(arm[0], 500);
                            }
                        };
                        handler.postDelayed(arm[0], 700);
                    }
                    if (asPhoneFull) {
                        // v20.19: 竖屏全屏 (WINDOWMODE 6) flips the fresh task to a real system
                        // fullscreen root task; WMS letterboxes the portrait-locked app to a
                        // phone-proportioned window on the TV, where Douyin draws 「全屏观看」
                        // (a freeform window / 最大化 hides that entry in every density).
                        // The chrome attaches a moment after the task starts: retry until
                        // wmd tracks it, same pattern as the fullscreen mode above.
                        final int[] tries = {0};
                        final Runnable[] arm = new Runnable[1];
                        arm[0] = () -> {
                            if (isFinishing() || isDestroyed() || tries[0] >= 10) return;
                            tries[0]++;
                            if (!CaptionService.setWindowModePkg(pkg, 6)) {
                                handler.postDelayed(arm[0], 500);
                            }
                        };
                        handler.postDelayed(arm[0], 900);
                    }
                    String label = String.valueOf(targetEntry.label);
                    String how = asPhoneFull ? "竖屏全屏" : (asWindow ? "以窗口" : (asFull ? "全屏" : "最大化"));
                    String note = asPhoneFull
                            ? "已投到外接屏 · 竖屏全屏（手机竖屏布局，抖音可点「全屏观看」）"
                            : (video ? ("已" + how + "投到外接屏并开启智能去黑边")
                            : ("已" + how + "投到外接屏"));
                    // MyOS 13 rejects TYPE_ACCESSIBILITY_OVERLAY windows on the external display
                    // (WMS BadTokenException), so the confirmation shown ON the TV is this Toast
                    // from the external-display LauncherActivity; it is the maximize/video-fit hint.
                    Toast.makeText(this, "TV 模式 · " + label + "\n" + note, Toast.LENGTH_LONG).show();
                };
                if (ok) new Handler(Looper.getMainLooper()).postDelayed(launch, 450);
                else launch.run();
            });
        });
    }

    private static boolean isVideoPackage(String pkg) {
        if (pkg == null) return false;
        String p = pkg.toLowerCase(Locale.ROOT);
        return p.contains("aweme") || p.contains("douyin") || p.contains("bili")
                || p.contains("kuaishou") || p.contains("phoenix") || p.contains("hongguo")
                || p.contains("kylin.read") || p.contains("ireader") || p.contains("qiyi")
                || p.contains("iqiyi") || p.contains("youku") || p.contains("mgtv")
                || p.contains("qqlive") || p.contains("tencent.video") || p.contains("huoshan")
                || p.contains("haokan") || p.contains("videoplayer") || p.contains(".video");
    }

    /**
     * The rect the next desktop window gets, from the "App launch mode" and
     * "Default window size" settings.
     *
     * One copy, because two paths reach it: the drawer/taskbar (startWindowed)
     * and a click inside a hosted widget ({@link WidgetLaunch}). A
     * widget-opened window that ignored those settings is the bug this was
     * split out for.
     *
     * Maximized deliberately stops 2px short of the display edges: the PC-side
     * enforcer reads a window that truly fills the display as the user pressing
     * One UI's maximize button, and would immediately un-maximize it again
     * (scrcpy.rs, Enforcer::fills).
     *
     * Advances the cascade counter, so the two paths interleave instead of
     * dealing two windows onto the same spot.
     *
     * The FALLBACK, not the first answer: {@link #windowBoundsFor} asks the
     * window memory before it comes here, and only reaches this when the app
     * has never been moved.
     *
     * The arithmetic is {@link DisplaySize#newWindow}, shared with the Display
     * size card, which draws the window this would give at the density it is
     * showing and says what layout an app would choose in it.
     */
    public Rect nextWindowBounds() {
        Point size = new Point();
        getWindowManager().getDefaultDisplay().getRealSize(size);
        // The phone's screen has room for exactly one window, so the launch
        // mode does not apply there: a cascade deals 380dp-wide windows down a
        // diagonal that runs off the bottom in three, and "center" leaves a
        // border of wallpaper on all four sides of the only thing on screen.
        // Maximized is the only one of the three that means anything here — and
        // maximized, not fullscreen: it stops above the dock, so the way out
        // stays visible instead of being covered by what it launched.
        String mode = onPhone() ? "maximized"
                : DexPrefs.getString(this, DexPrefs.KEY_LAUNCH_MODE, DexPrefs.DEF_LAUNCH_MODE);
        // The top inset is zero on a desktop display, which has no status bar,
        // so a maximized window there is the same rect it has always been. On
        // the phone it is what keeps the window's caption out from under the
        // clock.
        int[] r = DisplaySize.newWindow(size.x, size.y, uiDensity, bottomReserve(),
                topSystemInset(), mode,
                DexPrefs.getString(this, DexPrefs.KEY_WINDOW_SIZE, DexPrefs.DEF_WINDOW_SIZE),
                cascade);
        if (!"maximized".equals(mode) && !"center".equals(mode)) cascade++;
        return new Rect(r[0], r[1], r[0] + r[2], r[1] + r[3]);
    }

    /**
     * Where this app's window goes: back where the user last left it, or onto
     * the launch mode when it has never been moved.
     *
     * Asked per app rather than per launch, which is the whole difference
     * between this and {@link #nextWindowBounds()} — and why the fallback is
     * only reached when there is no record: {@code nextWindowBounds} advances
     * the cascade counter, so calling it speculatively would deal an empty slot
     * on every remembered launch and walk the cascade across the display.
     */
    @Override
    public Rect windowBoundsFor(String pkg) {
        if (onPhone()) return nextWindowBounds();   // see desktopWindowRect(Class,…)
        Rect remembered = WindowMemory.recall(this, WindowMemory.keyFor(this, pkg, null),
                displaySize(), bottomReserve());
        return remembered != null ? remembered : nextWindowBounds();
    }

    /** Start an app in a freeform window on the desktop display. */
    private void startWindowed(AppEntry app) {
        startWindowed(app, false);
    }

    /** Z50U: open a phone app on the TV desktop; {@code maximize} gives it the full TV work area. */
    private void startWindowed(AppEntry app, boolean maximize) {
        startWindowed(app, maximize, false);
    }

    /** Z50U: open a phone app on the TV desktop; {@code maximize} gives it the full TV work area. */
    private void startWindowed(AppEntry app, boolean maximize, boolean freshDesktopCopy) {
        final String pkg = app.component.getPackageName();
        Rect bounds = maximize ? castWindowBounds() : windowBoundsFor(pkg);

        final Intent intent = new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(app.component)
                .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        // Reduce quality: skip the open transition on the launch the user
        // actually waits for. Mostly redundant while the PC has the animation
        // scales at zero — and that is the point, because this is the half
        // that still works when the request queue has not been drained yet, or
        // when a hardened device dropped the `settings put`.
        if (theme.perf) intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
        // Whether this launch may adopt an existing task is the whole of the
        // phone-vs-desktop question, so it is decided here rather than left to the
        // platform's default.
        //
        // NEW_TASK alone means "reuse a task for this component if there is one", and
        // ActivityStarter looks for that task on EVERY display: RootWindowContainer
        // #findTask searches the preferred display area first and then all the others.
        // So launching an app that happens to be open on the PHONE did not open it here
        // — it dragged the phone's task onto this display, and the phone lost its window.
        // The same search running the other way (the phone's own launcher, a notification)
        // is what makes a tap on the phone surface the window over HERE instead.
        //
        // MULTIPLE_TASK says "mint your own task", which is what keeps the two screens
        // independent: the phone keeps its instance, the desktop gets one of its own.
        // It is added only when the app has no window here yet, because relaunching IS
        // how the taskbar icon and the desktop shortcut refocus an app that is already
        // open — with MULTIPLE_TASK on that path every click would open another copy.
        //
        // runningPkgs is the right question to ask: the PC builds it from the task list
        // of THIS display alone (scrcpy.rs, Enforcer::broadcast) and minimised windows
        // are merged into it, so it means "has a window on the desktop", open or hidden.
        //
        // Apps whose launcher activity is singleTask/singleInstance ignore MULTIPLE_TASK
        // (getReusableTask forces task reuse) and are dragged here from the phone; Douyin
        // then leaves a full-screen Presentation window above its activity that swallows
        // every touch, so only the OADChrome title bar's buttons still worked. On this
        // standalone Z50U fork there is no PC-side reclaim pass; instead force-stop the
        // package first so the activity starts fresh on this display. Protected system
        // packages (phone/dialer/IME/default launcher) are never force-stopped.
        boolean ownTask = freshDesktopCopy || !runningPkgs.contains(pkg);
        if (ownTask) {
            intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        }
        final ActivityOptions opts = shapeForDesktop(ActivityOptions.makeBasic(), bounds);
        final Bundle optsBundle = opts.toBundle();
        // v9 switching rule: only singleTask/singleInstance activities (and an explicit
        // phone->TV cast) need the phone's copy killed first. Standard apps get their own
        // MULTIPLE_TASK instance on the desktop and keep running on the phone untouched.
        boolean killFirst = ownTask && !isProtectedFromForceStop(pkg)
                && (freshDesktopCopy || isSingleTaskActivity(app.component));
        if (killFirst) {
            if (!launchingPkgs.add(pkg)) return;   // this package is already being prepared
            if (qsWm == null) qsWm = new WmClient();
            final WmClient client = qsWm;
            DexLog.step("launch", "force-stop " + pkg + " before fresh desktop launch");
            client.post(() -> {
                try {
                    client.forceStop(pkg);
                } catch (Throwable t) {
                    DexLog.warn("launch", "force-stop " + pkg + " failed", t);
                }
                runOnUiThread(() -> {
                    launchingPkgs.remove(pkg);
                    if (isFinishing() || isDestroyed()) return;
                    if (freshDesktopCopy) {
                        // Casting the foreground phone app restarts it fresh on the TV display
                        // with launch bounds; stale taskbar bookkeeping must not make Android
                        // reuse/drag the phone's fullscreen task instead.
                        runningPkgs.remove(pkg);
                        minimisedPkgs.remove(pkg);
                    }
                    startWindowedNow(app, intent, optsBundle, bounds, ownTask);
                });
            });
        } else {
            startWindowedNow(app, intent, optsBundle, bounds, ownTask);
        }
    }

    /** True for launchMode=singleTask/singleInstance, which ignore MULTIPLE_TASK. */
    private boolean isSingleTaskActivity(ComponentName cn) {
        try {
            ActivityInfo ai = getPackageManager().getActivityInfo(cn, 0);
            return ai.launchMode == ActivityInfo.LAUNCH_SINGLE_TASK
                    || ai.launchMode == ActivityInfo.LAUNCH_SINGLE_INSTANCE;
        } catch (Throwable t) {
            // Unknown launch mode: keep the old conservative fresh-launch path.
            return true;
        }
    }

    /**
     * Packages that must never be force-stopped just to open a desktop copy: killing the
     * phone/dialer during a call, the active IME, SystemUI or the stock launcher would break
     * the phone itself. Everything else is fair game for a fresh window.
     */
    private boolean isProtectedFromForceStop(String pkg) {
        if (pkg == null || pkg.isEmpty()) return true;
        if (pkg.equals(getPackageName())
                || "android".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "com.android.phone".equals(pkg)
                || "com.qti.phone".equals(pkg)
                || "com.android.server.telecom".equals(pkg)
                || "com.android.dialer".equals(pkg)
                || "com.qti.confuridialer".equals(pkg)
                || "com.android.incallui".equals(pkg)
                || "com.zte.mifavor.launcher".equals(pkg)) {
            return true;
        }
        try {
            String ime = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.DEFAULT_INPUT_METHOD);
            if (ime != null && ime.startsWith(pkg + "/")) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void startWindowedNow(AppEntry app, Intent intent, Bundle optsBundle,
                                  Rect bounds, boolean ownTask) {
        final String pkg = app.component.getPackageName();
        try {
            // startActivity is overridden below: a display that refuses launches from
            // our uid is dealt with there, once, for every screen this desktop opens.
            startActivity(intent, optsBundle);
        } catch (Exception e) {
            DexLog.warn("launch", "cannot open " + app.component.flattenToShortString(), e);
            Toast.makeText(this, getString(R.string.lx_cannot_open, app.label),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        noteLaunched(app, pkg, bounds, ownTask);
    }

    /**
     * What both launch paths owe the desktop once an app is actually starting.
     *
     * The flags are in the log line on purpose: when a window turns up on the wrong
     * screen, the first question is whether this launch asked for a task of its own or
     * was content to adopt one that already existed somewhere.
     */
    private void noteLaunched(AppEntry app, String pkg, Rect bounds, boolean ownTask) {
        DexLog.step("launch", app.component.flattenToShortString()
                + " → display " + getDisplay().getDisplayId()
                + " at " + bounds.left + "," + bounds.top
                + " " + bounds.width() + "x" + bounds.height()
                + (ownTask ? " [NEW_TASK|MULTIPLE_TASK — no window here yet]"
                           : " [NEW_TASK — refocusing the window already here]"));
        noteRecent(app.component);
        // Show the taskbar icon immediately — the running broadcast would only confirm
        // it a poll later; the titlebar appears the moment the tracker sees the real
        // window. This also closes the MULTIPLE_TASK decision above for the next click:
        // from here on the app counts as "open here", so a second tap refocuses this
        // window instead of minting a second one.
        // v20.28: launching an app (again) always brings its icon back if it was hidden.
        tempHiddenPkgs.remove(pkg);
        if (runningPkgs.add(pkg)) refreshOpenApps();
    }
}

