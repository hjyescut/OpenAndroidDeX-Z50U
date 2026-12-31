# z50u_openandroiddex — Magisk bridge for OpenAndroidDeX standalone

**Target:** nubia Z50 Ultra (NX712J), MyOS 13 (Android 13), Magisk root.
**License:** GPL-3.0-or-later. Bundles `openandroiddex-wmd.dex` from the
`OpenAndroidDeX-Z50U` fork; source is in that repository under
`openandroiddex-wmd/src` (see `Z50U-FORK-NOTICE.md`).

## What it does

OpenAndroidDeX standalone mode normally relies on the Windows/macOS companion
to set several things over adb. This module applies them at boot:

1. `settings put global hidden_api_policy 1` — lets `setLaunchWindowingMode(5)`
   put apps into freeform windows on MyOS 13.
2. Grants `SYSTEM_ALERT_WINDOW` (via `appops android:system_alert_window`),
   `WRITE_SECURE_SETTINGS`, `POST_NOTIFICATIONS`, Doze whitelist.
3. Enables the `CaptionService` accessibility service (window tracking /
   taskbar Home minimise-restore; API 33 does not draw custom title bars).
4. Allows the `DexNotifications` notification listener.
5. Runs `openandroiddex-wmd.dex` as **uid 2000 (shell)** on `127.0.0.1:7191`,
   restarting it after each boot.
6. Watches `dumpsys display` every 2 s for `EXTERNAL` / `WIFI` displays. When a
   new display id > 0 appears, launches
   `com.ccrstech.openandroiddex.launcher/.LauncherActivity` on that display
   with root `am start --display <id>`.

## MyOS 13 behaviour verified on NX712J (v16 / module v1.9, 2026-12-31)

- **Ghost title bar after returning to the desktop — root cause fixed.** When
  the OAD desktop task is raised above a freeform app, MyOS can leave that
  app's `TaskInfo` visible (`LIST` showed `TASK 1 506 2 5 1 1 ...` below the
  desktop task `TASK 0 500 ...`). The old `WindowChrome.pollOnce()` therefore
  treated the covered app as still eligible and kept `OADChromeBar-<taskId>`
  above the launcher. The same race happened after closing a foreground app
  when another freeform app remained `visible=1` underneath the desktop.
  `WindowChrome` now computes `desktopOnTop` from the first visible root task
  (task list order is top-to-bottom, verified against `dumpsys activity
  activities` and `LIST`) and takes down every app chrome window while the
  desktop is on top, regardless of a stale `visible=true`.
- **State-preserving suppression.** The `Entry` stays in the map with
  `suppressed=true` while its overlay views are detached. Fullscreen exit-pill
  state, maximized/restore bounds, window bounds and task token survive a trip
  to the desktop and reattach correctly when the app is brought back (verified:
  freeform → desktop → restore, fullscreen → desktop → restore keeps only
  `OADChromeFullExit`, maximized `0,0-2560,1371` survives both directions).
- **Immediate task-stack callback (Android-Dex `TaskStackMonitor` idea).**
  `Wm.registerTaskStackListener()` registers an `ITaskStackListener` bridge
  through `ActivityTaskManager`; every AIDL callback wakes `WindowChrome` on its
  main looper instead of waiting for the next 150 ms poll (the poll remains as
  fallback). Logs show `task observer registered` / `task observer wakeup active`.
- **No more orphan overlay handles.** `removeViews()` returns success/failure
  and keeps failed handles; poll sweeps, close-button cleanup, ineligible
  cleanup, desktop suppression and fullscreen transitions retry instead of
  dropping the `Entry`. Pause/stop failures move to an orphan retry list.
  `ensureViews()` detects partially built overlay sets and clears them before
  rebuilding, so a failed detach cannot turn into an unreachable ghost bar.
- **Real-device verification (Z50U MyOS 13, HDMI 2560×1440@213).** 红果 and
  X浏览器 opened freeform: both title bars present. Raising desktop with
  `FRONT 2 500` while both tasks stayed `visible=1`: log
  `chrome desktop-on-top suppressed views=2 pending=0 kept=2`, `OADChrome*`
  window count 0, screenshot shows a clean desktop with no ghost bars.
  Restoring each app reattached exactly its four chrome windows. Closing
  foreground 红果 left background X浏览器 `visible=1` below the desktop: its
  chrome stayed suppressed until the taskbar icon raised it. Actual mouse
  clicks on title-bar close and fullscreen/exit pills worked; closing the
  maximized 红果 left the desktop task top and zero `OADChrome` windows.
  The phone-side APK is unchanged (APK v15), only the bundled wmd dex is v16.

## MyOS 13 behaviour verified on NX712J (v1.4 / APK v8)

- **TV <-> mirror, resolution/DPI, current-App cast and audio/keyboard (v1.4).**
  The phone-side `PhoneCastBar` menu switches the external display between TV
  desktop mode and a centered phone mirror (with touch forwarding through
  `MirrorInputActivity`), applies resolution presets or a custom width/height,
  applies DPI presets or a custom DPI, toggles video-fit overscan (~12.5%),
  casts the foreground phone App to the external display maximized with a
  TV-side confirmation Toast, switches audio output between phone speaker and
  HDMI, adjusts media/ring volume, and keeps external display focus after a
  phone touch so a USB keyboard/mouse keeps working. `WindowChrome` refreshes
  its work area when the logical size/density changes and forces the mirror
  touch-capture Activity to cover the whole logical display. Verified on the
  real HDMI display: 1280x720@213, 1600x900@213, custom 1600x900, DPI 240,
  native 2560x1440@213 restore, video-fit on/off, Douyin cast maximized with
  no black bars, fullscreen exit pill, mirror tap forwarding and TV-mode return.

## MyOS 13 behaviour verified on NX712J (v1.3)

- **Android 13 window chrome (`WindowChrome`, v1.3).** Android 13 lacks
  `AccessibilityService.attachAccessibilityOverlayToWindow` (API 34), and
  MyOS 13's native freeform caption bar is dark/non-interactive on the
  secondary display. `openandroiddex-wmd` draws its own 44dp title bar
  and 20dp resize edges as panel overlay windows above each freeform task,
  plus a thin visible border on the boundary. Title-bar controls are
  minimize / maximize-or-restore / fullscreen / close (4 buttons), and
  double-tap the title bar toggles maximize/restore. Fullscreen makes the task
  cover the whole physical display (including the OAD taskbar), removes the
  normal chrome, and shows a small top-center exit pill; exiting fullscreen
  restores the exact saved bounds and maximized state. Verified on the real
  Xiaomi P27QBB-RA HDMI display (2560×1440, 213dpi): title-bar drag,
  left-edge resize, minimize → taskbar restore, maximize/restore,
  fullscreen/exit, close, and content taps inside Douyin/X browser.
- **`FORCESTOP <pkg>` socket command + fresh-launch cleanup.** When the OAD
  drawer launches an app that has no freeform task yet, the launcher first asks
  wmd to `am force-stop <pkg>` (protected list: OAD itself, system UI, phone,
  dialer, default input method and ZTE launcher), then starts it with freeform
  options. This prevents a pre-existing phone-screen task from being migrated
  to the external display and spawning a full-screen `TYPE_PRESENTATION`
  window that intercepts touches. Verified end-to-end with Douyin already
  running on the phone display: after tapping its drawer icon, the phone task
  was gone, a new freeform task opened on HDMI, no `TYPE_PRESENTATION` window
  remained, and taps inside the app switched tabs normally. Trade-off: a fresh
  launch ends that app's existing phone-screen task/background process.
- **App overlays are force-hidden on the secondary display.** MyOS marks
  `TYPE_APPLICATION_OVERLAY` windows on a secondary display
  `mForceHideNonSystemOverlayWindow=true`; the OAD drawer and taskbar therefore
  run inside `LauncherActivity` (in-activity fallback), then move to
  `CaptionService`'s `TYPE_ACCESSIBILITY_OVERLAY` (`ty=2032`) once the service
  binds. The script's `ensure_a11y_bound` re-binds the service after a
  force-stop or cold start because MyOS clears the enabled setting.
- **Launch exactly as explicit component, without HOME categories.**
  `am start --user 0 --display N -n pkg/.LauncherActivity` works;
  adding `-a MAIN -c HOME` can land the singleTask launcher on display 0.
  Inside the watcher, redirect `am`/`settings`/`pm`/`appops` stdin from
  `/dev/null` and never redirect `am` output directly to a file under
  `/data/adb` — both trigger `Failed transaction (2147483646)` on MyOS 13.
- **Desktop task gets narrowed when the first freeform window opens.** MyOS
  shrinks the launcher task to a 405×720 column centered on a 1280×720 display
  (`438,0-843,720`). The fork's `LauncherActivity.ensureMyOsDesktopBounds`
  asks `wmd` to restore `0,0-1280,720` on resume, window focus and taskbar Home.
  Verified on display 2: after opening Settings and pressing Home the desktop
  is full width again.

## Install

1. Install the fork APK (`OpenAndroidDeX-Z50U-debug-v8.apk`) normally or silently.
2. Flash `z50u_openandroiddex_v1.4.zip` in Magisk (or copy the folder to
   `/data/adb/modules/z50u_openandroiddex` and reboot).
3. Reboot. Check logs:
   - `/data/adb/z50u_openandroiddex/oad.log`
   - `/data/adb/z50u_openandroiddex/service.log`
   - `/data/local/tmp/z50u_openandroiddex/wmd.log`
   - `logcat -s OpenDeX` for the app side (`[z50u]` lines).

The wmd launcher copy and its log live in `/data/local/tmp/z50u_openandroiddex`
(chmod 755) because `/data/adb` is root-only and wmd intentionally runs as the
unprivileged `shell` uid 2000; it could not read the dex or write its log from
`/data/adb/z50u_openandroiddex`.

## Usage

- **External USB-C / HDMI monitor**: plug it in. The watcher launches the
  desktop on the external display automatically.
- **Manual launch / status**: tap the module's Action button in Magisk (runs
  `action.sh`), or as root:
  ```sh
  sh /data/adb/modules/z50u_openandroiddex/bin/oadctl.sh status
  sh /data/adb/modules/z50u_openandroiddex/bin/oadctl.sh action
  ```
- **Config** `/data/adb/z50u_openandroiddex/config`:
  ```sh
  WATCH_TYPES="EXTERNAL WIFI"   # add OVERLAY only for adb overlay-display tests
  WATCH_POLL=2
  ```
  Do **not** add `VIRTUAL` unless you want Olyvexis/scrcpy virtual displays to
  be taken over by OpenAndroidDeX.
- **Stop wmd / module**: `oadctl.sh stop-wmd`, or disable the module in Magisk
  and reboot. Removing the module kills wmd and cleans up
  `/data/adb/z50u_openandroiddex` and `/data/local/tmp/z50u_openandroiddex`.
- **Coexistence with Taskbar/Olyvexis**: this module does not change default
  HOME. It only launches on watched external displays. Keep Taskbar's desktop
  mode off if you want OpenAndroidDeX to own the external display; both use
  `SECONDARY_HOME` otherwise.

## Notes / limits on Z50U MyOS 13

- Android 13 lacks OpenAndroidDeX's upstream accessibility-attached captions
  (API 34); on Z50U MyOS 13 the fork's wmd `WindowChrome` title bar and resize
  edges replace them for freeform tasks on displays > 0. The strip is
  suppressed while the phone is on its keyguard (external display shows the
  lock screen); unlock to use the window controls.
- `hidden_api_policy` is read when an app process starts; the boot script sets
  it before the watcher launches the desktop. If the setting was missing when
  the Launcher process started, relaunch the desktop after the boot script
  fixes it.
- The `wmd` daemon must run as uid 2000 (`shell`) for `am start --display` on
  untrusted/overlay displays and for `DESKTOP`/taskbar actions. Do not start it
  as root from `su -c` unless debugging: the launcher only accepts uid 2000 or
  root for the full command set; shell is what upstream expects.

## v1.7 / APK v11 (2026-12-30)

- `wmd` v11 (526092 bytes, sha256 499964e1acf424f8cb5e1a02d094b9ac5493f1e17f0d2d4d3436cffba560e675):
  - physical mouse takeover while focus is on the phone screen: `FOCUSANY 0` now starts
    `bin/oad-mouse` (copied to `/data/local/tmp/z50u_openandroiddex/` by `start_wmd`), a
    dynamic-PIE helper that EVIOCGRABs every relative mouse, forwards `HID dx dy buttons
    wheel hwheel` to wmd, and exits when its socket closes; `MouseRouter.java` draws a
    virtual pointer at the top of phone display 0 and injects hover/click/wheel through
    `AppInput(0)`; returning focus to the external display kills the helper and restores
    the ROM's native mouse. `CASTSTATE` adds `mouse=0|1`.
  - HDMI hot-plug: `DisplayMirror.tick()` keeps a rolling snapshot of apps living on the
    external display, promotes it on display removal / id change, re-applies saved freeform
    bounds, and re-launches the OAD desktop and mirror-input activity on the rebuilt display.
  - `WindowChrome`: vanished-task sweep now covers the union of `entries` and `strippedIds`
    (no orphan title bars after close/hide races), close button guards the dying task for
    3.5 s so a poll cannot reattach its bar, and a touch interaction stale for 12 s is dropped.
  - `Wallpapers`: custom wallpapers decode through `ExifInterface` and apply all 8 EXIF
    orientation transforms before centre-cropping; imported files are not rewritten.
- APK v11 (`0.3.41-z50u.11`, versionCode 347): phone-panel text/Toast for the physical
  mouse takeover and `CastState.mouse`.
- Verified on NX712J (2026-12-30): physical Logitech mouse pointer moved on phone and clicked
  Notepad icon; wheel scrolled phone home pages; physical keyboard Home returned phone home;
  physical mouse clicked the panel's 外接显示器 chip, stopped the helper, and restored focus
  to display 6; EXIF Orientation=6 test image imported and rendered rotated 90° CW.

## v1.6 / APK v10 (2026-12-30)

- Movable desktop taskbar: drag the grip (`⋮` on horizontal bars, `⋯` on vertical
  rails) or the bar body to snap to the nearest screen edge — bottom, top, left
  or right. The chosen edge is stored in `taskbar_edge` (`openandroiddex.xml`).
- `wmd` v10 (503444 bytes, sha256 4b99e5353cd377143fd796f18b385fd8d94f4228200588a99954328014082772):
  - new `TASKBAR bottom|top|left|right` protocol updates `workLeft/Top/Right/Bottom`
    live; maximised windows fill the work rectangle, restored/dragged/resized
    windows are clamped into it, and fullscreen ignores it (covers the whole display).
  - side docks reserve a 52 dp rail on the left/right; top/bottom docks reserve it
    vertically. Layouts refresh on TV resolution, DPI and caption-bar changes.
- APK v10 (`0.3.41-z50u.10`, versionCode 346): horizontal taskbar with left grip and
  vertical rail variant for left/right edges (navigation at top, scrollable open
  apps in the middle, clock/battery/sound/settings/fullscreen/power/bell tray at
  bottom); desktop title, app grid, drawer, tray popups and performance gauge all
  avoid the docked edge. OAD 设置 → 窗口与应用 → 任务栏位置 offers bottom/top/left/right.
  The external launcher re-pushes the saved edge every 2 s, so a watchdog/wmd
  restart or boot order cannot rewind a top/left/right bar to bottom; the phone
  activity no longer overwrites the external dock.

## v1.5 / APK v9 (2026-12-30)

- `wmd` v9 (501672 bytes, sha256 baf1598273b0739c435a3e1c5dfd5c9791f5f3d617f57780fcf812052aea411e):
  - `FOCUSANY <display>`: switches the virtual keyboard/input focus between display 0
    (phone) and the external display using a cancelled touch on the target display
    before raising its top task (Android 13 cannot raise a non-top display with
    `setFocusedTask` alone).
  - `PULLAPP`: moves the external display's foreground app task back to the phone
    display and focuses it.
  - `BARS <dp>`: changes the WindowChrome four-button title bar height live (28–64 dp).
  - TV size/DPI/fit changes snapshot the apps on the TV and, if MyOS tears down and
    recreates the logical display with a new id, move those tasks back to the new
    display, focus them and re-apply maximised bounds (fixes "video turns windowed
    or jumps back to the phone after switching TV resolution").
  - `CASTSTATE` now also reports `focus=<displayId> extPkg=<pkg|-> extTask=<id|-1>`.
- APK v9 (`0.3.41-z50u.9`, versionCode 345): right-edge collapsible "投屏" tab
  (hidden when no external display; no longer covers the system cast area),
  opaque compact panel with grouped resolution dropdowns (16:9 / 16:10 / 3:2 / 4:3 /
  21:9 plus custom) and DPI dropdown, video-fit toggle with maximised reflow, focus
  chips 手机屏幕/外接显示器, App switch buttons (phone app → TV maximised; TV app →
  phone), settings section 窗口与应用 → 状态条高度 sliders (desktop top bar 28–96 dp,
  caption bar 28–64 dp), and 壁纸 → 自定义桌面背景 (JPG/PNG/WebP copied into the app,
  centre-cropped, automatic light/dark text selection).
- Known ROM limit: on MyOS 13 the input dispatcher may keep the physical mouse
  pointer on the external display even after ATM focus moves to display 0; the
  focus chips switch the keyboard/input focus and are honoured by wmd's phone
  key injection. Physical mouse pointer behaviour depends on MyOS's multi-display
  policy.

## v1.8 / APK v12–v15 / commit dc07ba9 (2026-12-30)

- `wmd` dex 533580 bytes, SHA256 `8a2edbbcfdabdcab03f2c6b8de5cce3fa04d48b001f12910286f183d8dfb9e26`:
  - `PULLAPP` now resets the moved task's bounds to the phone's portrait size after
    `moveTaskToDisplay(…, 0)` (previously it kept the external 2560×1371 bounds and
    Hongguo rendered as a cropped landscape strip above a black area).
  - `WindowChrome` caption bar is opaque (`0xFF1A1F29`); the old 90% alpha bar let
    bright video/title text bleed through behind the window buttons.
- APK v15 (`0.3.41-z50u.15`, versionCode 351): right-edge "投屏" tab hides when
  wmd is unreachable for 3 polls (stop-wmd test: handle count 0; recovers after
  start-wmd); opening the app drawer now always sends `DESKTOP_CLEAR_FOR_DRAWER`
  so an old maximised app is hidden and cannot leave a ghost title bar after
  closing a newly launched app; `CaptionService` publishes visible app packages
  over `ACTION_RUNNING` when there is no PC heartbeat, so closing an app removes
  its standalone taskbar icon immediately (verified Douyin close/minimise/restore
  and Bilibili launch/close).
- Not changed / known limits: MyOS hides the phone status bar in HDMI desktop
  mode (not OAD); when a maximised app sits at y=0–1371 the system expands its
  touchable region 39 px downward over the centred taskbar buttons, so tap the
  lower part of the taskbar (y≈1426 at 2560×1440) or minimise first; Douyin's own
  channel strip is slightly clipped at windowed/maximised sizes; physical HDMI
  unplug and a full reboot were not repeated remotely.

## v2.0 / wmd v17 (2026-12-31) — P0-2 display state machine + P0-3 TV keep-alive

- `wmd` dex 549924 bytes, SHA256 `4626285b04a6f8699994af8dfc2bf59eae211d971377c03884fcfd3d1a6b6931`.
- **Display state machine (P0-2).** `DisplayMirror` tracks `none -> connected ->
  waiting_ready -> ready` (with `error` fallback). `ready` requires the external
  display to exist in state ON with a stable `w×h@dpi/layerStack/rotation/phys`
  signature for >=950 ms; >6 s unstable records `display_error`. Display
  connect/remove/replace/geometry change bump `dispGen`.
- **Ready barrier.** `LAUNCH`, `RECLAIM`, `MOVEDISPLAY` (target > 0), `CASTAPP`,
  `CASTMODE`, `TVSIZE`, `TVDPI`, `TVFIT` call `waitReady(..., 3000 ms)` before
  acting. Display removed -> `app_start_cancelled: display_removed`; display id
  changed/replaced -> `display_replaced` / `display_id_mismatch`; timeout ->
  `ERR app_start_timeout: display_not_ready ...`; post-start gen check ->
  `app_start_cancelled`. Same-id geometry changes wait for the new geometry
  instead of cancelling; other commands issued while `waiting_ready` enter the
  same barrier.
- **Events / diagnostics.** Bounded 96-entry event ring in memory + `wmd.log`:
  `display_connected`, `display_ready`, `display_changed`, `display_removed`,
  `display_error`, `app_start_ok`, `app_start_timeout`, `app_start_cancelled`.
  New protocol: `DISPLAYSTATE` (state/id/gen/seq/stateMs/stableMs/sig/ext...),
  `DISPLAYEVENTS [afterSeq]`; `CASTSTATE` appends `dstate/dgen/dseq/did`.
- **Hot-plug cleanup.** On external removal/id replacement `tick()` records
  `display_removed`, calls `WindowChrome.displayInvalidated(oldId)` (clears old
  overlays/entries/orphans/pending events; restores chrome automatically when
  the new display is ready) and `AppKeepAlive.releaseAll(...)`; saved apps,
  desktop, mirror layer and keep-alive only resume after `ready`.
- **TV keep-alive leases (P0-3).** `AppKeepAlive` scans external-display tasks
  each second in TV mode; apps (excluding launcher/home/recents/MirrorInput)
  acquire: `am set-standby-bucket <pkg> active`, `am set-inactive --user 0 <pkg>
  false`, `cmd deviceidle tempwhitelist -u 0 -d 21600000 <pkg>` (6 h, refreshed
  every 2 h), `cmd netpolicy add restrict-background-whitelist <uid>` (only if
  not already whitelisted; never removes pre-existing entries). Original
  bucket/inactive are recorded and restored on release. Release happens 1.5 s
  after an app leaves the TV, immediately on `CASTMODE MIRROR`, on unplug, and
  before watchdog exit; `/data/local/tmp/oad_keepalive.state` (TSV) lets
  `AppKeepAlive.init()` at wmd start restore/clean leases left by an abnormal
  exit. New protocol: `KEEPALIVE` (`OK leases=N`, `LEASE pkg=... uid=...
  origBucket=... origInactive=... temp=0|1 net=0|1 ageMs=...`, `END`).
- **Verified on NX712J MyOS 13 / HDMI 2560×1440@213 (2026-12-31).** State
  reaches ready in ~1.0 s; `TVSIZE 1920 1080` -> `waiting_ready`, immediate
  `CASTAPP` waits ~1.6 s then returns `OK`; error display id returns
  `ERR display_not_ready`; sustained display-geometry flapping makes `LAUNCH`
  return `ERR app_start_timeout: display_not_ready ...` after ~3.17 s and logs
  event 15; red app + X浏览器 both get leases, `KEEPALIVE leases=2`; closing
  one releases only its lease; closing both leaves `leases=0`, tempwhitelist and
  netpolicy back to baseline, state file deleted; `CASTMODE MIRROR` releases
  immediately; `kill -9 wmd` leaves stale entries and the next start logs
  `keepalive: cleaned stale pkg=...` and re-acquires only for tasks still on
  the TV; desktop-on-top chrome suppression and restore still pass (desktop
  `OADChrome*` count 0 with two visible apps behind, chrome returns on restore).
- **Not physically tested remotely:** real HDMI cable unplug/replug and real
  display-id teardown/recreate path; timeout was verified by controlled
  geometry flapping rather than unplugging.

## v2.1 / wmd v18 (2026-12-31) — edge resize reliability + Douyin Presentation guard

- `wmd` dex rebuilt from v18 sources (556336 bytes, SHA256
  `5a51097419635e67b19d53b0b9310b5e46eaacc3f25aaf3e23e84a82c542043f`).
- **Root cause of "edge resize never catches" fixed (`WindowChrome.edgeTouch`).**
  `edgeTouch` never updated `Interaction.lastTouchAt` (only `barTouch` did), so the
  150 ms reconciliation poll saw `lastTouchAt=0` and logged
  `dropping stale interaction task=...`, clearing the interaction mid-drag. All
  subsequent ACTION_MOVE were ignored and the window never resized. `edgeTouch`
  now refreshes `lastTouchAt` on every event and initializes it on ACTION_DOWN.
- **Wider, outer-biased resize grips.** `EDGE_DP` 20→36, split 10 dp inside the
  window + 26 dp outside (`EDGE_INNER_DP=10`), clamped to the display bounds so a
  maximised edge still keeps a full 36 px grip. Top-edge zone 9→12 dp, corner
  zone 24→30 dp (but `cornerPx=max(edgePx, ...)` = 36 px at 160 dpi). Strip border
  line now draws at the true window boundary (not strip centre).
- **Resize cursor icons.** `EdgeView.onResolvePointerIcon` returns system
  horizontal/vertical/diagonal-double-arrow icons; `TitleBarView` returns
  diagonal/top-edge arrows over its top resize zones. No text/fonts are used.
- **Douyin Presentation guard (companion Vector/LSPosed module, v1.2).**
  Douyin creates a full-screen `TYPE_PRESENTATION` window on HDMI with focus and
  a full-screen touchable region, swallowing all touch inside Douyin and outside
  on the desktop. Module `com.ccrstech.oad.guard` hooks `Dialog.show` for
  `Presentation` in `com.ss.android.ugc.aweme` and adds
  `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`; its transparent danmaku surface
  still draws, but focus/touch return to the Douyin Activity and OAD desktop.
  Source/README/APK under `z50u/oad-guard/` and release `APK\`.
- **Verified on NX712J MyOS 13 / HDMI 2560×1440@160 (2026-12-31).**
  - Before guard: `ty=PRESENTATION` full-screen was `FocusedWindow`, OAD chrome
    was the only clickable layer.
  - After guard: Presentation has `fl=NOT_FOCUSABLE NOT_TOUCHABLE`; `dumpsys
    input` FocusedWindows = Douyin Activity; Douyin swipe to next video, like
    (count +0.1万 / heart red), comment panel open all succeed; tapping desktop
    icon launches 红果, taskbar switches Douyin↔红果.
  - Edge resize: dragging right edge in the outer-only zone (x=1490 on a window
    ending at 1472) moved right 1472→1374; bottom 1073→1131; left 64→124;
    top-left corner titlebar zone (130,42)→(+20,+20) gave left 124→144, top
    36→56. Titlebar minimise→taskbar restore 红果 works.
- **Known limits:** guard scope currently only `com.ss.android.ugc.aweme` (other
  apps may need their own scope entry if they also create Presentation overlays);
  physical USB mouse hover cursor not confirmed via synthetic input; HDMI
  unplug/replug and full reboot not repeated remotely.

## v20.5.5 fullscreen interaction (2026-12-31, module v2.8 / versionCode 19)

- **Transparent fullscreen exit icon:** WindowChrome.FullscreenExitView no longer
  draws a dark rounded pill or border. It draws four inward corner brackets with a
  subtle dark halo for contrast and a 48x32 dp touch target at top centre; it follows
  the smart-crop video centre when active. Verified on device: a tap at (1120, 30)
  on the 2240x1260 logical display exits fullscreen and restores the previous bounds.
- **Physical keyboard ESC exits OAD fullscreen:** MyOS 13's multi-display
  InputDispatcher routes hardware key events only through the external display's
  input chain, where the default-display accessibility KeyboardInterceptor is not
  installed, so CaptionService.onKeyEvent() never fires. A new root helper
  in/oad-kbd (built from z50u/keyboard/oad-kbd.c) is launched by wmd through
  KeyRouter. It scans /dev/input/event* for keyboards exposing KEY_ESC, reads
  them without EVIOCGRAB (normal typing is untouched), and sends ESCKEY 1 to wmd
  on each ESC press. wmd calls WindowChrome.exitFullscreenActive(), which restores
  every active fullscreen window and logs ESC exit fullscreen task=<id>; when no
  window is fullscreen the message is ignored. oadctl.sh start-wmd copies the
  helper from in/ to /data/local/tmp/z50u_openandroiddex/oad-kbd.
  CaptionService keeps its accessibility key-filter fallback (ESC consumed only
  while FULL 1 is active) for ROMs that do deliver filtered keys.
- **Verified on Z50U / MyOS 13:** injecting a real evdev ESC stream into the
  Logitech keyboard node (vent9) exited fullscreen task 692: bounds returned from
  [0,0][2240,1260] to [85,59][1317,966], oad-kbd.log showed sc, wmd log
  showed ESC exit fullscreen task=692 / ullscreen state -> false. The
  launcher (ersionCode 360 / 0.3.41-z50u.24) was silently reinstalled and the
  socket, accessibility service and helper restarted cleanly.
