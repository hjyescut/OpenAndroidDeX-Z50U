package com.ccrstech.openandroiddex.launcher;

import android.content.Intent;
import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * v20.27: the OAD entry in the phone's notification-shade quick tiles.
 *
 * <p>ACTIVE means the OAD guard is on: {@link OadGuardService} holds a foreground slot,
 * keeps the accessibility host of the phone 投屏条 enabled and makes wmd relaunch the OAD
 * desktop on the external display if it was killed. Tapping the tile turns the guard on
 * (if it was off) and opens {@link OadPhoneActivity} — the phone-side home with the one-tap
 * entry to the 投屏中心 cast-bar menu, guard switch, desktop relaunch and Wi-Fi-aware state.
 * The tile is added to the phone's quick-settings panel with {@code cmd statusbar add-tile}
 * (the Magisk bridge install step).
 */
public class OadTileService extends TileService {

    @Override
    public void onTileAdded() {
        super.onTileAdded();
        updateTile();
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        Runnable work = () -> {
            try {
                if (!OadGuard.isEnabled(this)) {
                    OadGuard.setEnabled(this, true);
                } else {
                    OadGuard.start(this);
                }
                updateTile();
                Intent i = new Intent(this, OadPhoneActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                // v20.28: MyOS's custom control center runs TileService.onClick (tile state
                // updates) but silently ignores startActivityAndCollapse(Intent), so the
                // phone home never appeared. Start it directly with an explicit phone-display
                // target — SYSTEM_ALERT_WINDOW (granted by the bridge) allows the background
                // start; fall back to startActivityAndCollapse where direct start is refused.
                try {
                    android.app.ActivityOptions opts = android.app.ActivityOptions.makeBasic();
                    opts.setLaunchDisplayId(android.view.Display.DEFAULT_DISPLAY);
                    startActivity(i, opts.toBundle());
                } catch (Throwable t) {
                    DexLog.warn("guard", "tile direct start failed — using collapse API", t);
                    try {
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(
                                    this, 0, i,
                                    android.app.PendingIntent.FLAG_UPDATE_CURRENT
                                            | android.app.PendingIntent.FLAG_IMMUTABLE);
                            startActivityAndCollapse(pi);
                        } else {
                            startActivityAndCollapse(i);
                        }
                    } catch (Throwable t2) {
                        DexLog.warn("guard", "tile startActivityAndCollapse failed", t2);
                    }
                }
            } catch (Throwable t) {
                DexLog.warn("guard", "tile click failed", t);
            }
        };
        try {
            if (isLocked()) unlockAndRun(work);
            else work.run();
        } catch (Throwable t) {
            work.run();
        }
    }

    private void updateTile() {
        try {
            Tile tile = getQsTile();
            if (tile == null) return;
            boolean on = OadGuard.isEnabled(this);
            tile.setLabel("OAD 投屏");
            tile.setSubtitle(on ? "守护中 · 点开控制中心" : "已停止 · 点开开启守护");
            tile.setState(on ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
            tile.setIcon(Icon.createWithResource(this, R.drawable.ic_oad_tile));
            tile.updateTile();
        } catch (Throwable t) {
            DexLog.warn("guard", "tile update failed", t);
        }
    }
}
