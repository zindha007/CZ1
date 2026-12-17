package com.chargez.batteryguard;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

public class BootAndPowerReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (!BatteryGuardService.isGuardEnabled(context)) {
            BatteryGuardService.requestTileRefresh(context);
            return;
        }
        BatteryGuardService.startGuard(context);

        if (Intent.ACTION_POWER_CONNECTED.equals(intent.getAction())) {
            SharedPreferences sp = context.getSharedPreferences(BatteryGuardService.PREFS, Context.MODE_PRIVATE);
            if (sp.getBoolean("autoOpenOnPlug", true)) {
                try {
                    Intent launch = new Intent(context, MainActivity.class);
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
                    context.startActivity(launch);
                } catch (Exception ignored) {}
            }
        }
    }
}
