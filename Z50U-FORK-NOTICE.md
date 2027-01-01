# Z50U fork notice / GPL-3.0 compliance

This repository is a **fork of Open Android DeX** for the **nubia Z50 Ultra
(NX712J), MyOS 13 / Android 13**, maintained as a separate GPL-3.0 work.

- Upstream: https://github.com/dotnetdreamer/open-android-dex
- Upstream base commit: `90707bc723516076cc072d3f851d100a6200220d` (v0.3.41, 2026-12-29)
- Fork branch: `z50u-myos13`
- License: **GNU GPL-3.0-or-later** (same as upstream `LICENSE` / `COPYRIGHT`)

## Modifications in this fork

Original upstream copyright (`Open Android DeX, Copyright (C) 2026 Idrees`) is
preserved in `COPYRIGHT`. Modifications below are Copyright (C) 2026 the Z50U
fork contributors and are licensed under GPL-3.0-or-later.

1. `openandroiddex-launcher/app/src/main/java/com/ccrstech/openandroiddex/launcher/Z50UCompat.java`
   (new): nubia/ZTE MyOS device detection, logcat profile line, self-repair of
   `Settings.Global.hidden_api_policy=1` when `WRITE_SECURE_SETTINGS` is granted,
   cached `ActivityOptions.setLaunchWindowingMode(5)` reflection with a
   one-time warning instead of silently dropping freeform mode, and
   `isMyOsSecondaryDisplay` to detect the secondary display where MyOS hides
   application overlays.
2. `openandroiddex-launcher/app/src/main/java/com/ccrstech/openandroiddex/launcher/LauncherActivity.java`
   (modified): calls `Z50UCompat.prepareStandalone(this)` in `onCreate`,
   delegates the freeform-mode reflection in `shapeForDesktop` to
   `Z50UCompat.applyFreeformWindowingMode`, keeps the taskbar inside the desktop
   Activity on a MyOS secondary display (MyOS composites every overlay —
   including `TYPE_ACCESSIBILITY_OVERLAY` — under the opaque desktop there, so
   the taskbar sent to CaptionService was invisible; freeform apps still reserve
   `bottomChrome()` and leave the in-activity strip visible), restores the desktop
   task to full display bounds via `wmd` (`ensureMyOsDesktopBounds`) after
   MyOS shrinks it when the first freeform window opens, and (v7) performs a
   wmd `FORCESTOP <pkg>` before a fresh freeform launch of a non-protected app
   so an existing phone-screen task cannot be migrated to the external display
   with a full-screen `TYPE_PRESENTATION` overlay that intercepts touches; (v8)
   the phone-side cast action forces a fresh desktop copy with launch bounds even
   when taskbar bookkeeping is stale, so dragging the phone's fullscreen task is
   avoided.
3. `z50u/magisk/z50u_openandroiddex/` (new): Magisk module
   `z50u_openandroiddex` that provides the PC-side glue OpenAndroidDeX normally
   needs over adb for standalone mode: sets `hidden_api_policy=1`, grants
   overlay / `WRITE_SECURE_SETTINGS` / notification listener / accessibility,
   starts `openandroiddex-wmd.dex` as shell uid 2000, watches for external
   displays to launch the desktop on display id > 0, and contains MyOS 13
   workarounds in `bin/oadctl.sh` (per-line display parsing, `seen` tracking,
   `/dev/null` stdin for `am`/`settings`/`pm`/`appops`, accessibility rebinding,
   and keeping the uid-2000 wmd dex/log in `/data/local/tmp/z50u_openandroiddex`
   because `/data/adb` is root-only).
4. `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/WindowChrome.java`
   (new, v7): Android 13 / MyOS 13 window decorations drawn by the shell-uid
   wmd daemon as panel overlays — a 44dp title bar (drag handle, minimize,
   maximize/restore, fullscreen, close, double-tap maximize), 20dp
   left/right/bottom resize edges with a visible thin border, top-edge resize
   zone, work-area clamping, caption-strip reservation via `setAppBounds`, a
   fullscreen mode that covers the whole display with a top-center exit pill and
   restores exact saved bounds, and `MIN <taskId>` events round-tripped to
   `CaptionService` so minimized windows stay pinned on the taskbar.
   `WmDaemon.java` runs a main Looper for the overlay views, moves the socket
   accept loop to a daemon thread and adds `CHROME <display>`, `CHROME OFF`,
   `CHROME_EVENTS`, `FORCESTOP <pkg>`; `WmClient.java` exposes those calls;
   `CaptionService.java` arms chrome on ZTE/MyOS API 33 displays, drains
   `CHROME_EVENTS` and calls `onMinimise()` from its existing minimised-task
   map. No text is drawn with `Canvas.drawText` because app_process aborts on
   Typeface there.
5. `z50u/` helper scripts and test logs (new).
6. v8 TV / mirror / audio / keyboard work (all under GPL-3.0-or-later):
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/DisplayMirror.java`
     (new): TV desktop vs external-display mirroring of the phone layer,
     external touch/key forwarding into the phone, logical TV size / DPI /
     video-fit overscan, pending-bounds restoration of the desktop task after
     size or density changes, and mirror-input touch mapping.
   - `WindowChrome.java` (modified): `refreshMetricsLocked()` recomputes the
     work area when the logical display size or density changes, keeps
     maximised windows and strips in sync, excludes the desktop shell from
     chrome, and forces the transparent `MirrorInputActivity` touch-capture
     window to cover the full logical display (MyOS otherwise places it in a
     small default freeform window that would only capture touches there).
   - `PhoneCastBar.java` (new): phone-side "正在投屏…" capsule and menu for
     TV/镜像 mode switching, TV resolution presets and custom width/height,
     DPI presets and custom DPI, video-fit toggle, casting the current phone
     app to the external display, and a focus keeper that restores external
     display focus after phone touches so a physical keyboard/mouse keeps
     going to the TV display.
   - `MirrorInputActivity.java` (new): transparent full-display touch-capture
     Activity used in mirror mode when MyOS rejects external accessibility
     overlays.
   - `WmDaemon.java`, `Audio.java`, `WmClient.java`, `CaptionService.java`,
     `Z50UCompat.java`, `AndroidManifest.xml`, `LauncherActivity.java`
     (modified): new socket commands (`CASTSTATE`, `CASTMODE`, `CASTAPP`,
     `TVFIT`, `TVSIZE`, `TVDPI`, `FOCUS`, `AUDIOOUT`, `CHROME`), audio output
     switching and stream volume control, external-display Toast for the cast
     confirmation, and standalone bridge setup.
7. v11 physical-mouse / display-rebuild / title-bar / EXIF work (all under
   GPL-3.0-or-later):
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/MouseRouter.java`
     (new): while focus is on the phone screen, starts the root helper
     `oad-mouse`, draws a SurfaceFlinger-top arrow on the phone display, turns
     relative mouse reports into touch hover/click/wheel on display 0 through
     `AppInput`, and tears the helper down when focus returns to the external
     display or the display goes away.
   - `z50u/mouse/oad-mouse.c` and its built dynamic-PIE binary `oad-mouse`
     (new): evdev capture of every relative mouse (EVIOCGRAB), forwarding
     `HID dx dy buttons wheel hwheel` lines to wmd over a local socket; exits
     and releases the grab when the socket closes.
   - `WmDaemon.java` (modified): starts/stops `MouseRouter` on `FOCUSANY`,
     handles `HID`, exposes `padInput` and reports `mouse=0|1` in `CASTSTATE`.
   - `DisplayMirror.java` (modified): rolling TV-app snapshot refreshed every
     tick, promoted to the recovery list on display removal / id change,
     re-applies pre-unplug freeform bounds, re-launches the desktop and mirror
     input activity on the rebuilt display.
   - `WindowChrome.java` (modified): sweeps overlays for entries and stripped
     ids union on vanished tasks, guards the async close with `closingUntil`,
     and drops a stale touch interaction after 12 s without events.
   - `PhoneCastBar.java` (modified): phone-panel text/Toast and `CastState`
     mouse-takeover flag.
   - `Wallpapers.java` (modified): applies EXIF orientation (all 8 variants)
     when decoding a custom wallpaper instead of rewriting the user's file.
   - `z50u/magisk/z50u_openandroiddex/bin/oadctl.sh` and `module.prop`
     (modified): copy `bin/oad-mouse` to the runtime directory on start;
     module v1.7 / versionCode 8.
8. v12–v16 regression fixes (all under GPL-3.0-or-later):
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/WindowChrome.java`
     (modified): v12 opaque caption background (`0xFF1A1F29`); v16 desktop-on-top
     ground-truth detection that suppresses app chrome while keeping each
     suppressed `Entry`'s fullscreen/maximized/bounds state, retryable
     `removeViews()` with orphan-entry retirement, partial-overlay cleanup in
     `ensureViews()`, guarded fullscreen transitions, and registration of an
     immediate task-stack wakeup observer.
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/Wm.java`
     (modified): v16 `registerTaskStackListener()` — an `ITaskStackListener`
     dynamic proxy whose `asBinder()` returns a Binder bridge, so
     `ActivityTaskManager` task-stack callbacks wake `WindowChrome` immediately
     (the 150 ms poll remains as fallback).
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/WmDaemon.java`
     (modified): v12 `PULLAPP` resets bounds/appBounds to the phone display
     (vertical `Rect(0,0-1116,2480)`) after pulling an app back; other v12–v15
     daemon changes are in the history of this file.
   - `openandroiddex-launcher/app/src/main/java/com/ccrstech/openandroiddex/launcher/PhoneCastBar.java`
     (modified): v12 cast-tab fail-hide after 3 failed wmd polls.
   - `openandroiddex-launcher/app/src/main/java/com/ccrstech/openandroiddex/launcher/CaptionService.java`
     and `LauncherActivity.java` (modified): v13/v14 drawer clear-old-desktop
     flow (`DESKTOP_CLEAR_FOR_DRAWER`) to avoid old-task ghost chrome, and v15
     standalone `ACTION_RUNNING` taskbar icon sync.
   - `openandroiddex-launcher/app/build.gradle` (modified): Z50U fork version
     `0.3.41-z50u.15` / versionCode 351 (APK v15; unchanged by v16).
   - `z50u/magisk/z50u_openandroiddex/` (modified): `module.prop` v1.9 /
     versionCode 10, `openandroiddex-wmd.dex` rebuilt from the v16 wmd sources
     (537892 bytes), module README updated. APK v15 remains the current APK.

9. v17 display-readiness state machine and temporary TV keep-alive (all under
   GPL-3.0-or-later; APK v15 unchanged, module v2.0 / versionCode 11):
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/DisplayMirror.java`
     (modified): `none/connected/waiting_ready/ready/error` display state
     machine, 950 ms geometry-stability ready criterion, `waitReady()` 3 s
     barrier, `noteStartResult()`, bounded 96-entry event ring (`DISPLAYSTATE`,
     `DISPLAYEVENTS`), `size()/dpi()/setFit()` readiness checks and
     `markLayoutPendingLocked()`, and tick-time display-removal/replacement
     cleanup (`WindowChrome.displayInvalidated`, `AppKeepAlive.releaseAll`).
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/AppKeepAlive.java`
     (new): per-app TV keep-alive leases (`am set-standby-bucket`,
     `am set-inactive`, `deviceidle tempwhitelist` 6 h refresh every 2 h,
     `netpolicy restrict-background-whitelist` add-only) with original-state
     restore, `/data/local/tmp/oad_keepalive.state` crash recovery, and
     `KEEPALIVE` protocol.
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/WindowChrome.java`
     (modified): `displayInvalidated()`, `displayReady()`,
     `resumeAfterReplug`, boolean `enableLocked()`, and re-arm after display
     id rebuild.
   - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/WmDaemon.java`
     (modified): `AppKeepAlive.init()` / watchdog release, `DISPLAYSTATE` /
     `DISPLAYEVENTS` / `KEEPALIVE` commands, ready barriers for launch/reclaim/
     move/cast/mode/TV geometry commands, and `noteStartResult()` checks.
   - `z50u/magisk/z50u_openandroiddex/` (modified): `module.prop` v2.0 /
     versionCode 11, `openandroiddex-wmd.dex` rebuilt from v17 sources
     (549924 bytes, SHA256 `4626285b04a6f8699994af8dfc2bf59eae211d971377c03884fcfd3d1a6b6931`),
     module README updated with v17 verification and limits.

10. v18 edge resize reliability + Douyin external-display Presentation guard
    (all under GPL-3.0-or-later; APK v15 unchanged, module v2.1 / versionCode 12):
    - `openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/WindowChrome.java`
      (modified): `EDGE_DP` 20→36, new `EDGE_INNER_DP=10` (outer-biased grip,
      screen-edge clamped), `TOP_EDGE_DP` 9→12, `CORNER_DP` 24→30; edge strip
      border line drawn at the real window boundary (`EdgeView.setLinePos`);
      `EdgeView.onResolvePointerIcon` and `TitleBarView.onResolvePointerIcon`
      add standard resize cursor icons; `edgeTouch` now refreshes
      `Interaction.lastTouchAt` on every event and initializes it on
      ACTION_DOWN, fixing the 150 ms watchdog dropping in-progress edge drags
      (`dropping stale interaction`).
    - `openandroiddex-wmd/openandroiddex-wmd.dex` rebuilt from v18 sources
      (556336 bytes, SHA256 `5a51097419635e67b19d53b0b9310b5e46eaacc3f25aaf3e23e84a82c542043f`).
    - `z50u/magisk/z50u_openandroiddex/` (modified): `module.prop` v2.1 /
      versionCode 12, updated README with v18 verification/limits, bundled v18
      dex; distributable zip `z50u_openandroiddex_v2.1.zip`.
    - `z50u/oad-guard/` (new): Vector/LSPosed companion module
      `com.ccrstech.oad.guard` v1.2 (versionCode 3), source, compile stubs,
      manifest, signing keystore and README. Hooks `Dialog.show` scoped to
      `com.ss.android.ugc.aweme`, adds `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCHABLE`
      to `android.app.Presentation` windows so Douyin's full-screen HDMI
      Presentation no longer steals focus/touch from its own Activity or from
      the OAD desktop.
    - Verified on NX712J MyOS 13 (`2026-12-31`): Presentation flags/focus
      neutralized; Douyin swipe/like/comment and outside desktop/taskbar clicks
      work; 红果 regression, edge/corner resize, minimize/restore pass.
## Distribution compliance

If you distribute an APK, module zip, or any modified build from this fork:

- keep `LICENSE` and `COPYRIGHT` intact and include this notice;
- state that the build is modified from upstream Open Android DeX and list the
  modified files (above);
- provide the **complete corresponding source** of the exact build under
  GPL-3.0-or-later (this repository, at the matching commit/tag, is that source);
- do not add GPL-prohibited restrictions, DRM, or closed-source subclasses.

The bundled `z50u/magisk/z50u_openandroiddex/openandroiddex-wmd.dex` is built
from `openandroiddex-wmd/src` in this same repository; the module scripts are
included in source under `z50u/magisk/z50u_openandroiddex/` and are themselves
GPL-3.0-or-later.

Third-party components listed in `COPYRIGHT` keep their own licenses; see the
upstream `COPYRIGHT` and `open-android-dex-tauri/src-tauri/resources/THIRD_PARTY_LICENSES.md`.

## v20.26 rotated-display touch remap + cast-bar audio output (2027-01-02)

Modified/new files licensed GPL-3.0-or-later: new
`openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/TouchRouter.java`
(maps normalized external direct-touchscreen slots through the active display
rotation into logical pixels and injects them with `INJECT_EVENTS` while the
external rotation is non-zero), new `z50u/touch/oad-touch.c` and compiled PIE
ARM64 binary `z50u/touch/oad-touch` (root helper that grabs external direct
MT touchscreens except goodix and streams `XTS` snapshots); modified
`openandroiddex-wmd/src/com/ccrstech/openandroiddex/wmd/WmDaemon.java`
(`XTS` command), `DisplayMirror.java` (TouchRouter update/stop, MirrorInputActivity
watchdog relaunch, CANCEL touch cancel), new launcher
`AudioOutputs.java` (audio-output list/apply via wmd `AUDIOOUT`/`AUDIOROUTE`),
modified launcher `PhoneCastBar.java` (audio section in cast center, mirror
accessibility overlay disabled in favor of MirrorInputActivity, skip auto
focusAny in mirror mode), `MirrorCastBar.java` (audio section in external
mirror panel), `MirrorInputActivity.java` (UP vs CANCEL forwarding),
`LauncherActivity.java` (desktop cast-center audio section), `SettingsActivity.java`
(build-stack line), and `openandroiddex-launcher/app/build.gradle` (versionCode
382 / `0.3.41-z50u.46`); module `z50u/magisk/z50u_openandroiddex/bin/oadctl.sh`
(deploy `bin/oad-touch`), `bin/oad-touch`, `module.prop` (v3.11 / versionCode
32), and bundled wmd v20.26 dex (639016 B, SHA256
`060b7dc7564dcfd9ab1ee91c9401472dbd248ee96a190829453f4d0dd79a826a`).
Corresponding complete source archive: `Source/OpenAndroidDeX-Z50U-source-v20.26.zip`.
