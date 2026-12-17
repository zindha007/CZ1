package com.chargez.batteryguard;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public class ChargeZTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        boolean enabled = BatteryGuardService.isGuardEnabled(this);
        boolean active = BatteryGuardService.isRunning || BatteryGuardService.startRequested;
        if (enabled && !active) {
            active = BatteryGuardService.startGuard(this);
        } else if (!enabled && active) {
            BatteryGuardService.stopGuard(this);
            active = false;
        }
        refreshTileExplicit(enabled, active);
    }

    @Override
    public void onTileAdded() {
        super.onTileAdded();
        boolean enabled = BatteryGuardService.isGuardEnabled(this);
        boolean active = BatteryGuardService.isRunning || BatteryGuardService.startRequested;
        refreshTileExplicit(enabled, active);
    }

    @Override
    public void onClick() {
        super.onClick();
        boolean currentlyOn = BatteryGuardService.isGuardEnabled(this)
            && (BatteryGuardService.isRunning || BatteryGuardService.startRequested);
        boolean nextState = !currentlyOn;
        boolean active = false;

        if (nextState) {
            BatteryGuardService.setGuardEnabled(this, true);
            active = BatteryGuardService.startGuard(this);
            if (!active) {
                launchGuardTrampoline();
                active = true;
            }
        } else {
            BatteryGuardService.setGuardEnabled(this, false);
            BatteryGuardService.stopGuard(this);
        }
        refreshTileExplicit(nextState, active);
    }

    @SuppressWarnings("deprecation")
    private void launchGuardTrampoline() {
        Runnable launch = () -> {
            try {
                Intent i = new Intent(this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                i.putExtra("tile_start_guard", true);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    PendingIntent pi = PendingIntent.getActivity(
                        this,
                        501,
                        i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                    );
                    startActivityAndCollapse(pi);
                } else {
                    startActivityAndCollapse(i);
                }
            } catch (Exception ignored) {}
        };
        if (isLocked()) {
            unlockAndRun(launch);
        } else {
            launch.run();
        }
    }

    private void refreshTileExplicit(boolean enabled, boolean active) {
        Tile tile = getQsTile();
        if (tile == null) return;
        SharedPreferences sp = getSharedPreferences(BatteryGuardService.PREFS, MODE_PRIVATE);
        int targetPct = sp.getInt("targetPct", 80);

        tile.setState((enabled && active) ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel("ChargeZ");
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (!enabled) {
                tile.setSubtitle("OFF");
            } else if (active) {
                tile.setSubtitle("ON \u00b7 " + targetPct + "%");
            } else {
                tile.setSubtitle("Paused \u00b7 Tap to start");
            }
        }
        tile.updateTile();
    }
}
