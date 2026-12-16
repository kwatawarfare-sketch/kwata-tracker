package com.kwata.tracker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationManager;
import android.media.MediaRecorder;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.LocationListener;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.PowerManager;
import android.telephony.SmsManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.Log;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Blackhalt protection service (foreground, type microphone).
 *  - Power button x3: Android never hands apps the power key, so we count screen off/on changes.
 *    Three changes within 2.5 s (off, on, off) = three presses. Debounced, and at most one SOS per 30 s.
 *  - On trigger it creates the SOS row itself (works with the screen locked and the app closed),
 *    then records sound in 20-second chunks and uploads each one to the private sos-audio bucket
 *    (path uid/sos{id}/NNN.m4a), linking the newest chunk on the sos_events row so the circle is pushed.
 *  - Recording stops when the SOS is stopped in the app (PIN) or after 15 minutes.
 * It must be started while the app is on screen (Android 14 blocks starting a microphone service from the background);
 * once running it may record with the phone locked.
 */
public class SosGuardService extends Service {
    static final String TAG = "BlackhaltGuard";
    static final String PREFS = "kt_guard";
    static final String CH = "kwata_guard";
    static final int NOTE_ID = 7311;
    static final long CHUNK_MS = 20000, MAX_MS = 15 * 60 * 1000;
    static volatile SosGuardService inst;

    private BroadcastReceiver rx;
    private int presses = 0;
    private long firstPress = 0, lastEvent = 0, lastFire = 0;
    private PowerManager.WakeLock wl;
    private ConnectivityManager cm;
    private ConnectivityManager.NetworkCallback netCb, cellCb;
    private LocationListener locL;
    private volatile Location lastLoc;
    private volatile boolean smsDone = false, sms2Done = false;
    private BroadcastReceiver smsRx;
    private SensorManager sens;
    private SensorEventListener shakeL;
    private final long[] shakes = new long[3]; private int shakeN = 0; private long shakeLast = 0;
    private boolean countdown = false;
    private final Runnable shakeFire = () -> { countdown = false; cancelNote(7313); fire("Shake SOS"); };

    private Handler h;
    private final ExecutorService net = Executors.newSingleThreadExecutor();
    private MediaRecorder rec;
    private File cur;
    private int seq = 0;
    private volatile long sosId = -1;
    private long recStart = 0;
    private final List<Object[]> pending = new ArrayList<>(); // {File, seq} waiting for an sos id
    private final Runnable rotate = this::rotateChunk;

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, MODE_PRIVATE); }
    static boolean running() { return inst != null; }
    static boolean recording() { return inst != null && inst.rec != null; }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        h = new Handler(Looper.getMainLooper());
        if (!goForeground()) { stopSelf(); return; }
        inst = this;
        rx = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) { onScreen(); } };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF); f.addAction(Intent.ACTION_SCREEN_ON);
        registerReceiver(rx, f);
        cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        try {
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { net.submit(SosGuardService.this::trySendQueued); flushPending(); }
            };
            cm.registerDefaultNetworkCallback(netCb);
        } catch (Exception e) {}
        smsRx = new BroadcastReceiver() { @Override public void onReceive(Context c, Intent i) {
            prefs(c).edit().putString("sms_status", (getResultCode() == android.app.Activity.RESULT_OK ? "sent " : "failed ") + System.currentTimeMillis()).apply(); } };
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(smsRx, new IntentFilter(SMS_SENT), Context.RECEIVER_NOT_EXPORTED); else registerReceiver(smsRx, new IntentFilter(SMS_SENT));
        sens = (SensorManager) getSystemService(SENSOR_SERVICE);
        updateShake();
        if (prefs(this).getString("queued_cid", null) != null) { net.submit(this::trySendQueued); SosSendWorker.enqueue(this); } // an SOS pressed before a restart
    }

    static final String SMS_SENT = "com.kwata.tracker.SMS_SENT";

    /* ---------- shake to SOS (armed mode only) ---------- */
    void updateShake() {
        boolean on = prefs(this).getBoolean("armed", false);
        if (on && shakeL == null && sens != null) {
            Sensor acc = sens.getDefaultSensor(Sensor.TYPE_ACCELEROMETER); if (acc == null) return;
            shakeL = new SensorEventListener() {
                boolean above = false;
                @Override public void onSensorChanged(SensorEvent e) {
                    float x = e.values[0], y = e.values[1], z = e.values[2];
                    double g = Math.sqrt(x * x + y * y + z * z), lin = Math.abs(g - SensorManager.GRAVITY_EARTH);
                    long now = SystemClock.elapsedRealtime();
                    if (lin > 15 && !above && now - shakeLast > 250) { above = true; shakeLast = now; onShake(now); }
                    else if (lin < 6) above = false;
                }
                @Override public void onAccuracyChanged(Sensor s, int a) {}
            };
            sens.registerListener(shakeL, acc, SensorManager.SENSOR_DELAY_GAME);
        } else if (!on && shakeL != null) { sens.unregisterListener(shakeL); shakeL = null; }
    }

    private void onShake(long now) {
        if (countdown || sosId > 0 || prefs(this).getString("queued_cid", null) != null) return;
        shakes[shakeN % 3] = now; shakeN++;
        if (shakeN >= 3 && now - shakes[shakeN % 3] < 3000) {
            shakeN = 0; countdown = true;
            showNote(7313, "SOS in 5 seconds", "Shake detected. Tap Cancel if you are safe.", "Cancel", "cancel_shake", true);
            try { android.os.Vibrator v = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE); if (Build.VERSION.SDK_INT >= 26) v.vibrate(android.os.VibrationEffect.createOneShot(250, 180)); } catch (Exception e) {}
            h.postDelayed(shakeFire, 5000);
        }
    }

    static Notification simpleNote(Context c, String text) {
        ensureChannels(c);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(c, CH) : new Notification.Builder(c);
        return b.setContentTitle("Blackhalt Safety").setContentText(text).setSmallIcon(R.drawable.ic_shortcut_sos).build();
    }

    static void ensureChannels(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CH) == null) { NotificationChannel ch = new NotificationChannel(CH, "Blackhalt protection", NotificationManager.IMPORTANCE_LOW); ch.setShowBadge(false); ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC); nm.createNotificationChannel(ch); }
        if (nm.getNotificationChannel(CH_ALERT) == null) { NotificationChannel ch = new NotificationChannel(CH_ALERT, "SOS countdown", NotificationManager.IMPORTANCE_HIGH); ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC); nm.createNotificationChannel(ch); }
    }
    static final String CH_ALERT = "kwata_guard_alert";

    private void showNote(int id, String title, String text, String act, String action, boolean alert) {
        try {
            ensureChannels(this);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, alert ? CH_ALERT : CH) : new Notification.Builder(this);
            PendingIntent pi = PendingIntent.getService(this, id, new Intent(this, SosGuardService.class).setAction(action), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            b.setContentTitle(title).setContentText(text).setSmallIcon(R.drawable.ic_shortcut_sos).setVisibility(Notification.VISIBILITY_PUBLIC).setAutoCancel(true)
                .addAction(new Notification.Action.Builder(null, act, pi).build());
            if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(id, b.build());
        } catch (Exception e) {}
    }
    private void cancelNote(int id) { try { ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).cancel(id); } catch (Exception e) {} }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent != null ? intent.getAction() : null;
        if ("fire".equals(a)) fire(srcReason(intent.getStringExtra("source")));
        else if ("cancel_shake".equals(a)) { h.removeCallbacks(shakeFire); countdown = false; cancelNote(7313); }
        else if ("armed".equals(a)) updateShake();
        else if ("audio_start".equals(a)) startAudio(intent.getLongExtra("sos_id", -1));
        else if ("audio_stop".equals(a)) stopAudio();
        else if ("stop".equals(a)) { stopAudio(); stopSelf(); }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        try { if (rx != null) unregisterReceiver(rx); } catch (Exception e) {}
        try { if (netCb != null) cm.unregisterNetworkCallback(netCb); } catch (Exception e) {}
        try { if (smsRx != null) unregisterReceiver(smsRx); } catch (Exception e) {}
        try { if (shakeL != null) sens.unregisterListener(shakeL); } catch (Exception e) {}
        stopAudio();
        inst = null;
        super.onDestroy();
    }

    private static String srcReason(String src) {
        if ("tile".equals(src)) return "Quick Settings SOS";
        if ("notification".equals(src)) return "Notification SOS";
        if ("widget".equals(src)) return "Widget SOS";
        return "SOS";
    }

    private boolean goForeground() {
        try {
            ensureChannels(this);
            Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
            PendingIntent sos = PendingIntent.getActivity(this, 7104, new Intent(this, SosTriggerActivity.class).putExtra("source", "notification").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
            Notification n = b.setContentTitle("Blackhalt is protecting you")
                .setContentText("Press power 3 times fast, or tap SOS")
                .setSmallIcon(R.drawable.ic_shortcut_sos).setOngoing(true).setContentIntent(pi).setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(null, "SOS", sos).build()).build();
            if (Build.VERSION.SDK_INT >= 34) {
                int MIC = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, LOC = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, SP = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
                // Android only allows mic/location types when those permissions are usable right now (e.g. not straight after a reboot), so step down.
                int[] tries = { MIC | LOC | SP, LOC | SP, MIC | SP, SP };
                boolean ok = false;
                for (int t : tries) { try { startForeground(NOTE_ID, n, t); ok = true; break; } catch (Exception e) {} }
                if (!ok) return false;
            } else if (Build.VERSION.SDK_INT >= 30) {
                try { startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION); }
                catch (Exception e) { startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION); }
            } else startForeground(NOTE_ID, n);
            return true;
        } catch (Exception e) { Log.w(TAG, "foreground", e); return false; }
    }

    /** Each power press flips the screen (off->on or on->off). Count presses that come at most 1.5 s apart, all within 5 s. */
    private void onScreen() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastEvent < 80) return;             // duplicate broadcast
        if (presses == 0 || now - lastEvent > 1500 || now - firstPress > 3000) { presses = 0; firstPress = now; }
        lastEvent = now; presses++;
        int need = Math.max(2, prefs(this).getInt("presses", 3));
        if (presses >= need) {
            presses = 0;
            if (now - lastFire < 30000) return;       // one SOS per 30 s
            if (!prefs(this).getBoolean("power_on", true)) return;
            lastFire = now; fire("Power button SOS");
        }
    }

    /** The native SOS engine. Every trigger lands here. Silent on this phone; full alert for the circle. */
    void fire(String reason) {
        long nowMs = System.currentTimeMillis();
        SharedPreferences p = prefs(this);
        if (p.getString("queued_cid", null) != null || sosId > 0) return;    // one SOS at a time
        holdWake(true);
        smsDone = false; sms2Done = false;
        lastLoc = lastLocation();
        SharedPreferences.Editor e = p.edit()                                  // 1. saved on the phone first, with its own id
            .putString("queued_cid", java.util.UUID.randomUUID().toString()).putLong("queued_at", nowMs).putString("queued_reason", reason);
        if (lastLoc != null) e.putLong("queued_lat", Double.doubleToRawLongBits(lastLoc.getLatitude())).putLong("queued_lng", Double.doubleToRawLongBits(lastLoc.getLongitude()));
        else e.remove("queued_lat").remove("queued_lng");
        e.commit();
        sendSms();                                                            // 2. SMS at once: needs no data
        freshFix();                                                           // 3. fresh GPS, then a second SMS
        requestCellular();
        startLocation();
        startAudio(-1);                                                       // 4. sound, best effort
        net.submit(this::trySendQueued);                                      // 5. server now, and WorkManager as backup
        SosSendWorker.enqueue(this);
    }

    private void freshFix() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            final boolean[] done = { false };
            java.util.function.Consumer<Location> got = l -> {
                if (done[0] || l == null) return; done[0] = true; lastLoc = l;
                prefs(this).edit().putLong("queued_lat", Double.doubleToRawLongBits(l.getLatitude())).putLong("queued_lng", Double.doubleToRawLongBits(l.getLongitude())).apply();
                if (sosId > 0) { final long id = sosId; net.submit(() -> postLoc(id, l)); }
                sendSms2(l);
            };
            String prov = lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ? LocationManager.GPS_PROVIDER : LocationManager.NETWORK_PROVIDER;
            if (Build.VERSION.SDK_INT >= 30) {
                android.os.CancellationSignal cs = new android.os.CancellationSignal();
                lm.getCurrentLocation(prov, cs, getMainExecutor(), got::accept);
                h.postDelayed(() -> { if (!done[0]) { cs.cancel(); if (lastLoc != null && !done[0]) got.accept(lastLoc); } }, 15000);
            } else {
                lm.requestSingleUpdate(prov, new LocationListener() {
                    @Override public void onLocationChanged(Location l) { got.accept(l); }
                    @Override public void onProviderEnabled(String x) {} @Override public void onProviderDisabled(String x) {}
                    @Override public void onStatusChanged(String x, int y, android.os.Bundle z) {}
                }, Looper.getMainLooper());
            }
        } catch (Exception ex) { Log.w(TAG, "fix", ex); }
    }

    void onSent(long id) {
        h.post(() -> { if (sosId > 0) return; setSosId(id);
            MainActivity.eval("try{window.KTnativeSOS&&window.KTnativeSOS(" + id + ")}catch(e){}", id); });
    }

    /** Sends the queued SOS if there is one. Called on trigger and whenever any network comes back. */
    private void trySendQueued() {
        if (prefs(this).getString("queued_cid", null) == null || sosId > 0) return;
        long id = SosNet.sendQueued(this);
        if (id > 0) onSent(id);
    }

    private boolean online() {
        try {
            if (SosNet.cell != null) return true;
            Network n = cm.getActiveNetwork(); if (n == null) return false;
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) { return true; }
    }

    /** Apps can't switch mobile data on, but if it is on and Wi-Fi has no internet, ask Android for the mobile network directly. */
    private void requestCellular() {
        try {
            if (cellCb != null) return;
            NetworkRequest r = new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
            cellCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { SosNet.cell = n; net.submit(SosGuardService.this::trySendQueued); flushPending(); }
                @Override public void onLost(Network n) { if (n.equals(SosNet.cell)) SosNet.cell = null; }
            };
            cm.requestNetwork(r, cellCb);
        } catch (Exception e) { Log.w(TAG, "cellular", e); }
    }

    private void releaseCellular() { try { if (cellCb != null) cm.unregisterNetworkCallback(cellCb); } catch (Exception e) {} cellCb = null; SosNet.cell = null; }

    private void holdWake(boolean on) {
        try {
            if (on) { if (wl == null) { wl = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "blackhalt:sos"); wl.setReferenceCounted(false); } wl.acquire(MAX_MS + 60000); }
            else if (wl != null && wl.isHeld()) wl.release();
        } catch (Exception e) {}
    }

    /* ---------- live location during the SOS ---------- */
    private void startLocation() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (locL != null) return;
            locL = new LocationListener() {
                long sent = 0;
                @Override public void onLocationChanged(Location l) {
                    lastLoc = l; long now = SystemClock.elapsedRealtime();
                    if (sosId > 0 && now - sent > 15000) { sent = now; final long id = sosId; net.submit(() -> postLoc(id, l)); }
                }
                @Override public void onProviderEnabled(String p) {}
                @Override public void onProviderDisabled(String p) {}
                @Override public void onStatusChanged(String p, int s, android.os.Bundle b) {}
            };
            for (String p : new String[] { LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER })
                if (lm.isProviderEnabled(p)) lm.requestLocationUpdates(p, 10000, 5, locL, Looper.getMainLooper());
        } catch (Exception e) { Log.w(TAG, "location", e); }
    }

    private void stopLocation() {
        try { if (locL != null) ((LocationManager) getSystemService(LOCATION_SERVICE)).removeUpdates(locL); } catch (Exception e) {}
        locL = null;
    }

    /* ---------- SMS when there is no internet ---------- */
    private String smsText(Location l, boolean update) {
        String who = prefs(this).getString("name", "A Blackhalt user");
        String loc = l != null ? "https://maps.google.com/?q=" + String.format(java.util.Locale.US, "%.5f,%.5f", l.getLatitude(), l.getLongitude()) + (l.hasAccuracy() ? " (±" + Math.round(l.getAccuracy()) + " m)" : "") : null;
        if (update) return "SOS update from " + who + ": exact location " + loc + " (Blackhalt Safety)";
        return "SOS from " + who + ". I need help." + (loc != null ? " Location: " + loc : " Location coming.") + " (Blackhalt Safety)";
    }

    private void smsAll(String txt) {
        String nums = prefs(this).getString("sms_numbers", "");
        if (nums.isEmpty() || checkSelfPermission(android.Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        try {
            SmsManager sm = Build.VERSION.SDK_INT >= 31 ? getSystemService(SmsManager.class) : SmsManager.getDefault();
            ArrayList<String> parts = sm.divideMessage(txt);
            int k = 0;
            for (String n : nums.split(",")) {
                n = n.trim(); if (n.length() < 7) continue;
                ArrayList<PendingIntent> sent = new ArrayList<>();
                for (int i = 0; i < parts.size(); i++) sent.add(PendingIntent.getBroadcast(this, 9000 + (k++), new Intent(SMS_SENT).setPackage(getPackageName()), PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
                sm.sendMultipartTextMessage(n, null, parts, sent, null);
            }
        } catch (Exception e) { Log.w(TAG, "sms", e); }
    }

    private void sendSms() {
        if (smsDone) return; smsDone = true;
        Location l = lastLoc;
        boolean fresh = l != null && System.currentTimeMillis() - l.getTime() < 120000;
        smsAll(smsText(l, false));
        if (fresh) sms2Done = true; // already exact, no need for a second text
    }

    private void sendSms2(Location l) { if (sms2Done || l == null) return; sms2Done = true; smsAll(smsText(l, true)); }

    void setSosId(long id) {
        if (id <= 0) return;
        sosId = id;
        List<Object[]> todo; synchronized (pending) { todo = new ArrayList<>(pending); pending.clear(); }
        for (Object[] p : todo) upload((File) p[0], (Integer) p[1], id);
    }

    private void flushPending() {
        if (sosId <= 0) return;
        List<Object[]> todo; synchronized (pending) { todo = new ArrayList<>(pending); pending.clear(); }
        for (Object[] p : todo) upload((File) p[0], (Integer) p[1], sosId);
    }

    void startAudio(long id) {
        h.post(() -> {
            if (rec != null) { if (id > 0 && sosId <= 0) setSosId(id); return; }
            sosId = id; seq = 0; recStart = SystemClock.elapsedRealtime();
            if (!beginChunk()) return;
            h.postDelayed(rotate, CHUNK_MS);
        });
    }

    private boolean beginChunk() {
        try {
            cur = new File(getCacheDir(), "sos_" + System.currentTimeMillis() + ".m4a");
            MediaRecorder r = Build.VERSION.SDK_INT >= 31 ? new MediaRecorder(this) : new MediaRecorder();
            r.setAudioSource(MediaRecorder.AudioSource.MIC);
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            r.setAudioEncodingBitRate(32000); r.setAudioSamplingRate(22050); r.setAudioChannels(1);
            r.setOutputFile(cur.getAbsolutePath());
            r.prepare(); r.start(); rec = r;
            return true;
        } catch (Exception e) { Log.w(TAG, "record failed", e); rec = null; return false; }
    }

    private void endChunk() {
        if (rec == null) return;
        MediaRecorder r = rec; rec = null; File f = cur; int s = seq++;
        try { r.stop(); } catch (Exception e) { f = null; }
        try { r.release(); } catch (Exception e) {}
        if (f == null || !f.exists() || f.length() < 512) return;
        if (sosId > 0) upload(f, s, sosId);
        else synchronized (pending) { pending.add(new Object[] { f, s }); }
    }

    private void rotateChunk() {
        if (rec == null) return;
        endChunk();
        if (SystemClock.elapsedRealtime() - recStart >= MAX_MS) return;
        if (beginChunk()) h.postDelayed(rotate, CHUNK_MS);
    }

    void stopAudio() {
        h.removeCallbacks(rotate);
        stopLocation(); releaseCellular(); holdWake(false);
        prefs(this).edit().remove("queued_cid").remove("queued_at").apply(); sosId = -1;
        if (Looper.myLooper() == Looper.getMainLooper()) endChunk(); else h.post(this::endChunk);
    }

    private void postLoc(long id, Location l) {
        try { SosNet.postJson(this, "action=loc", new JSONObject().put("sos_id", id).put("lat", l.getLatitude()).put("lng", l.getLongitude()).put("acc", l.getAccuracy())); }
        catch (Exception e) { Log.w(TAG, "loc", e); }
    }

    private Location lastLocation() {
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            Location best = null;
            for (String p : lm.getProviders(true)) {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            }
            return best;
        } catch (SecurityException e) { return null; }
    }

    private void upload(File f, int s, long id) {
        net.submit(() -> {
            for (int attempt = 0; attempt < 3; attempt++) {
                String[] ss = SosNet.session(this); if (ss == null) break;
                try {
                    HttpURLConnection c = SosNet.open(ss, "action=chunk&sos_id=" + id + "&seq=" + s, "audio/mp4");
                    try (OutputStream o = c.getOutputStream(); FileInputStream in = new FileInputStream(f)) {
                        byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n);
                    }
                    int code = c.getResponseCode(); SosNet.read(c);
                    if (code < 300) { f.delete(); return; }
                    Log.w(TAG, "upload " + code);
                } catch (Exception e) { Log.w(TAG, "upload", e); }
                try { Thread.sleep(5000L * (attempt + 1)); } catch (InterruptedException e) { return; }
            }
            synchronized (pending) { pending.add(new Object[] { f, s }); } // retried when the network comes back
        });
    }
}
