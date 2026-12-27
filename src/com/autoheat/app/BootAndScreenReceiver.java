package com.autoheat.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Reacts to head-unit boot (cold start) and to screen on/off, forwarding the
 * events to {@link AutoHeatService}.
 *
 * <p>Statically registered in {@code AndroidManifest.xml} for
 * {@code BOOT_COMPLETED} / {@code LOCKED_BOOT_COMPLETED} (directBootAware), so
 * the service starts right after a cold reboot of the head unit without any
 * manual launch. Dynamically registered from {@link AutoHeatService#onCreate()}
 * for {@code SCREEN_OFF} / {@code SCREEN_ON} so the monitor reacts instantly
 * when the display is turned off or on while the engine is running.
 */
public class BootAndScreenReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null) {
            return;
        }
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            // Cold start of the head unit: start the monitoring service.
            AutoHeatService.startWithAction(context, AutoHeatService.ACTION_START);
        } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
            AutoHeatService.startWithAction(context, AutoHeatService.ACTION_SCREEN_OFF);
        } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
            AutoHeatService.startWithAction(context, AutoHeatService.ACTION_SCREEN_ON);
        }
    }
}
