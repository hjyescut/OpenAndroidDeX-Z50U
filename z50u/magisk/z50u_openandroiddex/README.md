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

## MyOS 13 behaviour verified on NX712J (v1.2)

- **Android 13 window chrome (`WindowChrome`, v1.2).** Android 13 lacks
  `AccessibilityService.attachAccessibilityOverlayToWindow` (API 34), and
  MyOS 13's native freeform caption bar is dark/non-interactive on the
  secondary display. `openandroiddex-wmd` now draws its own 44dp title bar
  and 16dp resize edges as `TYPE_NAVIGATION_BAR_PANEL` overlay windows above
  each freeform task: drag to move, drag left/right/bottom edges or top edge
  to resize, right-hand buttons minimize / maximize-or-restore / close, and
  double-tap the title bar to maximize/restore. The window manager reserves
  the title-bar strip via `setAppBounds` so app content starts below it.
  Verified on an Android 13 overlay display (2560×1440, 213dpi) with
  Settings: move +100/+100, left/right/top/bottom/corner resize, maximize to
  0,0–2560,1371, restore to exact prior rect, minimize → `MIN` event →
  CaptionService hide, close → task removed, and daemon restart keeps the
  maximized/restore state.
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

1. Install the fork APK (`OpenAndroidDeX-Z50U-debug-v6.apk`) normally or silently.
2. Flash `z50u_openandroiddex_v1.2.zip` in Magisk (or copy the folder to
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