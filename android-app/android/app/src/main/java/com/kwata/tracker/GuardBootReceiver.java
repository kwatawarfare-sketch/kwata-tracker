package com.kwata.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import androidx.core.content.ContextCompat;

/** Restarts Blackhalt protection after the phone restarts, so power button SOS works without opening the app. */
public class GuardBootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String a = i != null ? i.getAction() : null;
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a) && !"android.intent.action.QUICKBOOT_POWERON".equals(a)) return;
        if (!SosGuardService.prefs(c).getBoolean("enabled", false)) return;
        try { ContextCompat.startForegroundService(c, new Intent(c, SosGuardService.class)); } catch (Exception e) {}
    }
}
