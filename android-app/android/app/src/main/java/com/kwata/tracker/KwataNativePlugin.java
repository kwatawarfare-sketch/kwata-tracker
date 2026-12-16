package com.kwata.tracker;

import android.Manifest;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;
import android.telephony.SmsManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import java.util.List;
import androidx.core.content.ContextCompat;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.util.ArrayList;

/**
 * Small native helpers for Kwata:
 *  - sendSms: texts the SOS straight from the phone (works with no mobile data).
 *  - status / requestBackground / ignoreBattery: keep background tracking alive.
 */
@CapacitorPlugin(
    name = "KwataNative",
    permissions = {
        @Permission(alias = "sms", strings = { Manifest.permission.SEND_SMS }),
        @Permission(alias = "bg", strings = { Manifest.permission.ACCESS_BACKGROUND_LOCATION }),
        @Permission(alias = "phone", strings = { Manifest.permission.READ_PHONE_STATE }),
        @Permission(alias = "mic", strings = { Manifest.permission.RECORD_AUDIO }),
        @Permission(alias = "loc", strings = { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }),
        @Permission(alias = "notif", strings = { "android.permission.POST_NOTIFICATIONS" })
    }
)
public class KwataNativePlugin extends Plugin {

    @PluginMethod
    public void sendSms(PluginCall call) {
        if (getPermissionState("sms") != PermissionState.GRANTED) {
            requestPermissionForAlias("sms", call, "smsPermCallback");
            return;
        }
        doSend(call);
    }

    @PermissionCallback
    private void smsPermCallback(PluginCall call) {
        if (getPermissionState("sms") == PermissionState.GRANTED) doSend(call);
        else call.reject("SMS permission denied", "DENIED");
    }

    private void doSend(PluginCall call) {
        JSArray nums = call.getArray("numbers");
        String text = call.getString("text", "");
        if (nums == null || nums.length() == 0 || text.isEmpty()) { call.reject("Nothing to send"); return; }
        try {
            SmsManager sm = Build.VERSION.SDK_INT >= 31
                ? getContext().getSystemService(SmsManager.class)
                : SmsManager.getDefault();
            ArrayList<String> parts = sm.divideMessage(text);
            int sent = 0;
            for (int i = 0; i < nums.length(); i++) {
                String n = nums.getString(i);
                if (n == null || n.trim().isEmpty()) continue;
                try { sm.sendMultipartTextMessage(n.trim(), null, parts, null, null); sent++; } catch (Exception ignored) {}
            }
            if (sent == 0) { call.reject("Could not send any SMS"); return; }
            JSObject r = new JSObject(); r.put("sent", sent); call.resolve(r);
        } catch (Exception e) {
            call.reject("SMS failed: " + e.getMessage());
        }
    }

    @PluginMethod
    public void status(PluginCall call) {
        Context c = getContext();
        boolean fine = ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean bg = Build.VERSION.SDK_INT < 29
            ? fine
            : ContextCompat.checkSelfPermission(c, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
        boolean bat = true;
        if (Build.VERSION.SDK_INT >= 23) {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            bat = pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName());
        }
        boolean sms = ContextCompat.checkSelfPermission(c, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED;
        JSObject r = new JSObject();
        r.put("fine", fine); r.put("background", bg); r.put("battery", bat); r.put("sms", sms);
        call.resolve(r);
    }

    /** Android 11+ only grants "all the time" from the app's settings page, so send the user there. */
    @PluginMethod
    public void requestBackground(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 30) { openAppSettings(); call.resolve(); return; }
        if (Build.VERSION.SDK_INT == 29 && getPermissionState("bg") != PermissionState.GRANTED) {
            requestPermissionForAlias("bg", call, "bgPermCallback"); return;
        }
        call.resolve();
    }

    @PermissionCallback
    private void bgPermCallback(PluginCall call) { call.resolve(); }

    @PluginMethod
    public void ignoreBattery(PluginCall call) {
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                i.setData(Uri.parse("package:" + getContext().getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                getContext().startActivity(i);
            }
            call.resolve();
        } catch (Exception e) {
            openAppSettings(); call.resolve();
        }
    }

    @PluginMethod
    public void openSettings(PluginCall call) { openAppSettings(); call.resolve(); }

    private void openAppSettings() {
        Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getContext().getPackageName(), null));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        getContext().startActivity(i);
    }

    /**
     * SIM fingerprint for SIM-change alerts. Without READ_PHONE_STATE we only see the SIM's network;
     * with it we also get subscription ids, which change whenever a different SIM card goes in.
     */
    @PluginMethod
    public void simInfo(PluginCall call) {
        JSObject r = new JSObject();
        try {
            TelephonyManager tm = (TelephonyManager) getContext().getSystemService(Context.TELEPHONY_SERVICE);
            if (tm == null) { r.put("state", "NONE"); call.resolve(r); return; }
            int st = tm.getSimState();
            String state = st == TelephonyManager.SIM_STATE_READY ? "READY" : st == TelephonyManager.SIM_STATE_ABSENT ? "ABSENT"
                : st == TelephonyManager.SIM_STATE_NOT_READY ? "NOT_READY" : st == TelephonyManager.SIM_STATE_UNKNOWN ? "UNKNOWN" : "LOCKED";
            r.put("state", state);
            r.put("operator", tm.getSimOperator());
            r.put("operatorName", tm.getSimOperatorName());
            r.put("country", tm.getSimCountryIso());
            if (Build.VERSION.SDK_INT >= 22 && getPermissionState("phone") == PermissionState.GRANTED) {
                SubscriptionManager sm = (SubscriptionManager) getContext().getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
                List<SubscriptionInfo> l = sm != null ? sm.getActiveSubscriptionInfoList() : null;
                JSArray subs = new JSArray();
                if (l != null) for (SubscriptionInfo si : l) subs.put(si.getSubscriptionId() + ":" + si.getSimSlotIndex());
                r.put("subs", subs);
            }
        } catch (Exception e) { r.put("error", e.getMessage()); }
        call.resolve(r);
    }

    @PluginMethod
    public void requestPhone(PluginCall call) {
        if (getPermissionState("phone") == PermissionState.GRANTED) { call.resolve(); return; }
        requestPermissionForAlias("phone", call, "phonePermCallback");
    }

    @PermissionCallback
    private void phonePermCallback(PluginCall call) {
        if (getPermissionState("phone") == PermissionState.GRANTED) call.resolve();
        else call.reject("denied");
    }

    /* ---------- Blackhalt protection service (power x3 SOS + recording) ---------- */
    @PluginMethod
    public void guardSession(PluginCall call) {
        android.content.SharedPreferences.Editor e = SosGuardService.prefs(getContext()).edit();
        for (String k : new String[] { "url", "key", "uid", "secret", "name", "sms_numbers" }) { String v = call.getString(k); if (v != null) e.putString(k, v); }
        if (call.hasOption("presses")) e.putInt("presses", call.getInt("presses", 3));
        if (call.hasOption("powerOn")) e.putBoolean("power_on", Boolean.TRUE.equals(call.getBoolean("powerOn")));
        boolean armedChanged = false;
        if (call.hasOption("armed")) { boolean a = Boolean.TRUE.equals(call.getBoolean("armed")); armedChanged = a != SosGuardService.prefs(getContext()).getBoolean("armed", false); e.putBoolean("armed", a); }
        e.apply();
        if (armedChanged && SosGuardService.running()) try { getContext().startService(new Intent(getContext(), SosGuardService.class).setAction("armed")); } catch (Exception ex) {}
        call.resolve();
    }

    @PluginMethod
    public void guardStart(PluginCall call) {
        if (getPermissionState("mic") != PermissionState.GRANTED) { requestPermissionForAlias("mic", call, "micPermCallback"); return; }
        doGuardStart(call);
    }

    @PermissionCallback
    private void micPermCallback(PluginCall call) {
        if (getPermissionState("mic") == PermissionState.GRANTED) doGuardStart(call);
        else { JSObject r = new JSObject(); r.put("running", false); r.put("mic", false); call.resolve(r); }
    }

    private void doGuardStart(PluginCall call) {
        SosGuardService.prefs(getContext()).edit().putBoolean("enabled", true).putBoolean("power_on", true).apply();
        try { ContextCompat.startForegroundService(getContext(), new Intent(getContext(), SosGuardService.class)); } catch (Exception e) {}
        JSObject r = new JSObject(); r.put("running", true); r.put("mic", true); call.resolve(r);
    }

    @PluginMethod
    public void requestSmsPerm(PluginCall call) {
        if (getPermissionState("sms") == PermissionState.GRANTED) { call.resolve(); return; }
        requestPermissionForAlias("sms", call, "smsOnlyCallback");
    }

    @PermissionCallback
    private void smsOnlyCallback(PluginCall call) { call.resolve(); }

    @PluginMethod
    public void guardStop(PluginCall call) {
        SosGuardService.prefs(getContext()).edit().putBoolean("enabled", false).putBoolean("power_on", false).apply();
        try { getContext().startService(new Intent(getContext(), SosGuardService.class).setAction("stop")); } catch (Exception e) {}
        call.resolve();
    }

    @PluginMethod
    public void guardStatus(PluginCall call) {
        JSObject r = new JSObject(); r.put("running", SosGuardService.running()); r.put("recording", SosGuardService.recording());
        r.put("mic", getPermissionState("mic") == PermissionState.GRANTED);
        android.content.SharedPreferences p = SosGuardService.prefs(getContext());
        r.put("hasKeyFor", p.getString("secret", null) != null ? p.getString("uid", "") : "");
        PowerManager pm = (PowerManager) getContext().getSystemService(Context.POWER_SERVICE);
        r.put("batteryFree", Build.VERSION.SDK_INT < 23 || pm.isIgnoringBatteryOptimizations(getContext().getPackageName()));
        call.resolve(r);
    }

    @PluginMethod
    public void startSosAudio(PluginCall call) {
        long id = call.getLong("sosId", -1L);
        if (!SosGuardService.running()) { JSObject r = new JSObject(); r.put("native", false); call.resolve(r); return; }
        try { getContext().startService(new Intent(getContext(), SosGuardService.class).setAction("audio_start").putExtra("sos_id", id)); } catch (Exception e) {}
        JSObject r = new JSObject(); r.put("native", true); call.resolve(r);
    }

    @PluginMethod
    public void stopSosAudio(PluginCall call) {
        if (SosGuardService.running()) try { getContext().startService(new Intent(getContext(), SosGuardService.class).setAction("audio_stop")); } catch (Exception e) {}
        call.resolve();
    }

    /* ---------- 1.9.0: native SOS bridge + first-run setup ---------- */
    @PluginMethod
    public void guardArm(PluginCall call) {
        SosGuardService.prefs(getContext()).edit().putBoolean("armed", Boolean.TRUE.equals(call.getBoolean("armed", false))).apply();
        if (SosGuardService.running()) try { getContext().startService(new Intent(getContext(), SosGuardService.class).setAction("armed")); } catch (Exception e) {}
        call.resolve();
    }

    /** Fires the native SOS engine (SMS first, then server) exactly like the power button would. */
    @PluginMethod
    public void guardFire(PluginCall call) {
        try { ContextCompat.startForegroundService(getContext(), new Intent(getContext(), SosGuardService.class).setAction("fire").putExtra("source", call.getString("source", "app"))); call.resolve(); }
        catch (Exception e) { call.reject("could not start SOS: " + e.getMessage()); }
    }

    @PluginMethod
    public void setupStatus(PluginCall call) {
        Context c = getContext();
        JSObject r = new JSObject();
        r.put("sms", granted(Manifest.permission.SEND_SMS));
        r.put("fine", granted(Manifest.permission.ACCESS_FINE_LOCATION));
        r.put("background", Build.VERSION.SDK_INT < 29 ? granted(Manifest.permission.ACCESS_FINE_LOCATION) : granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION));
        r.put("mic", granted(Manifest.permission.RECORD_AUDIO));
        r.put("notif", Build.VERSION.SDK_INT < 33 || granted("android.permission.POST_NOTIFICATIONS"));
        PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
        r.put("battery", Build.VERSION.SDK_INT < 23 || (pm != null && pm.isIgnoringBatteryOptimizations(c.getPackageName())));
        r.put("running", SosGuardService.running());
        r.put("armed", SosGuardService.prefs(c).getBoolean("armed", false));
        r.put("samsung", "samsung".equalsIgnoreCase(Build.MANUFACTURER));
        call.resolve(r);
    }

    private boolean granted(String perm) { return ContextCompat.checkSelfPermission(getContext(), perm) == PackageManager.PERMISSION_GRANTED; }

    @PluginMethod
    public void setupRequest(PluginCall call) {
        String w = call.getString("what", "");
        if ("perms".equals(w)) {
            java.util.List<String> need = new java.util.ArrayList<>();
            for (String a : new String[] { "sms", "loc", "mic", "notif" }) if (getPermissionState(a) != PermissionState.GRANTED) need.add(a);
            if (need.isEmpty()) { call.resolve(); return; }
            requestPermissionForAliases(need.toArray(new String[0]), call, "setupPermsCallback");
            return;
        }
        try {
            Intent i;
            if ("battery".equals(w)) i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getContext().getPackageName(), null));
            else if ("sleep".equals(w)) { i = new Intent("android.settings.BATTERY_SAVER_SETTINGS"); if (i.resolveActivity(getContext().getPackageManager()) == null) i = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS); }
            else i = new Intent(Settings.ACTION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
        } catch (Exception e) { try { Intent i = new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); getContext().startActivity(i); } catch (Exception ignored) {} }
        call.resolve();
    }

    @PermissionCallback
    private void setupPermsCallback(PluginCall call) { call.resolve(); }
}
