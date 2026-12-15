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
    private volatile Network cell;
    private LocationListener locL;
    private volatile Location lastLoc;
    private volatile boolean smsDone = false;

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
        if (prefs(this).getLong("queued_at", 0) > 0) net.submit(this::trySendQueued); // an SOS pressed before a restart
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String a = intent != null ? intent.getAction() : null;
        if ("audio_start".equals(a)) startAudio(intent.getLongExtra("sos_id", -1));
        else if ("audio_stop".equals(a)) stopAudio();
        else if ("stop".equals(a)) { stopAudio(); stopSelf(); }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        try { if (rx != null) unregisterReceiver(rx); } catch (Exception e) {}
        try { if (netCb != null) cm.unregisterNetworkCallback(netCb); } catch (Exception e) {}
        stopAudio();
        inst = null;
        super.onDestroy();
    }

    private boolean goForeground() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
                NotificationChannel ch = new NotificationChannel(CH, "Blackhalt protection", NotificationManager.IMPORTANCE_MIN);
                ch.setShowBadge(false); nm.createNotificationChannel(ch);
            }
            Intent open = new Intent(this, MainActivity.class).setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
            Notification n = b.setContentTitle("Blackhalt protection is on")
                .setContentText("Press the power button 3 times fast for a silent SOS")
                .setSmallIcon(R.drawable.ic_shortcut_sos).setOngoing(true).setContentIntent(pi).build();
            if (Build.VERSION.SDK_INT >= 34) {
                // Microphone when started from the open app; after a reboot only "special use" is allowed (SOS, SMS and location still work).
                try { startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE); }
                catch (Exception e) { startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE); }
            } else if (Build.VERSION.SDK_INT >= 30) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            else startForeground(NOTE_ID, n);
            return true;
        } catch (Exception e) { Log.w(TAG, "foreground failed", e); return false; }
    }

    /* ---------- power button x3 ---------- */
    /** Each power press flips the screen (off->on or on->off). Count presses that come at most 1.5 s apart, all within 5 s. */
    private void onScreen() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastEvent < 80) return;             // duplicate broadcast
        if (presses == 0 || now - lastEvent > 1500 || now - firstPress > 5000) { presses = 0; firstPress = now; }
        lastEvent = now; presses++;
        int need = Math.max(2, prefs(this).getInt("presses", 3));
        if (presses >= need) {
            presses = 0;
            if (now - lastFire < 30000) return;       // one SOS per 30 s
            if (!prefs(this).getBoolean("power_on", true)) return;
            lastFire = now; fire();
        }
    }

    private void fire() {
        // Full SOS for the circle, completely silent here: no vibration, no sound, nothing on screen.
        holdWake(true);
        smsDone = false;
        lastLoc = lastLocation();
        prefs(this).edit().putLong("queued_at", System.currentTimeMillis()).apply(); // survives a restart until sent
        requestCellular();
        startLocation();
        startAudio(-1);
        h.postDelayed(() -> { if (sosId <= 0) sendSms(); }, 12000);  // no internet after 12 s: text the circle
        net.submit(this::trySendQueued);
    }

    /** Sends the queued SOS if there is one. Called on trigger and whenever any network comes back. */
    private synchronized void trySendQueued() {
        long at = prefs(this).getLong("queued_at", 0);
        if (at == 0 || sosId > 0) return;
        if (!online()) { h.post(() -> { if (sosId <= 0) sendSms(); }); return; }
        long id = insertSos(at);
        if (id > 0) {
            prefs(this).edit().remove("queued_at").putLong("last_sos", id).apply();
            h.post(() -> setSosId(id));
            MainActivity.eval("try{window.KTnativeSOS&&window.KTnativeSOS(" + id + ")}catch(e){}", id);
        }
    }

    private boolean online() {
        try {
            if (cell != null) return true;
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
                @Override public void onAvailable(Network n) { cell = n; net.submit(SosGuardService.this::trySendQueued); flushPending(); }
                @Override public void onLost(Network n) { if (n.equals(cell)) cell = null; }
            };
            cm.requestNetwork(r, cellCb);
        } catch (Exception e) { Log.w(TAG, "cellular", e); }
    }

    private void releaseCellular() { try { if (cellCb != null) cm.unregisterNetworkCallback(cellCb); } catch (Exception e) {} cellCb = null; cell = null; }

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
    private void sendSms() {
        if (smsDone) return;
        String nums = prefs(this).getString("sms_numbers", "");
        if (nums.isEmpty() || checkSelfPermission(android.Manifest.permission.SEND_SMS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return;
        smsDone = true;
        Location l = lastLoc != null ? lastLoc : lastLocation();
        String who = prefs(this).getString("name", "A Blackhalt user");
        String txt = "SOS from " + who + ". I need help." + (l != null ? " Location: https://maps.google.com/?q=" + String.format(java.util.Locale.US, "%.5f,%.5f", l.getLatitude(), l.getLongitude()) : " Location unknown.") + " (Blackhalt Safety)";
        try {
            SmsManager sm = Build.VERSION.SDK_INT >= 31 ? getSystemService(SmsManager.class) : SmsManager.getDefault();
            for (String n : nums.split(",")) { n = n.trim(); if (n.length() < 7) continue; sm.sendMultipartTextMessage(n, null, sm.divideMessage(txt), null, null); }
        } catch (Exception e) { Log.w(TAG, "sms", e); }
    }

    /* ---------- recording ---------- */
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
        prefs(this).edit().remove("queued_at").apply();
        if (Looper.myLooper() == Looper.getMainLooper()) endChunk(); else h.post(this::endChunk);
    }

    /* ---------- Blackhalt sos-device function (device key, never expires) ---------- */
    private String[] session() {
        SharedPreferences p = prefs(this);
        String url = p.getString("url", null), key = p.getString("key", null), sec = p.getString("secret", null);
        if (url == null || key == null || sec == null) return null;
        return new String[] { url, key, sec };
    }

    private HttpURLConnection open(String[] s, String query, String type) throws Exception {
        URL u = new URL(s[0] + "/functions/v1/sos-device?" + query);
        Network n = cell;
        HttpURLConnection c = (HttpURLConnection) (n != null ? n.openConnection(u) : u.openConnection());
        c.setRequestMethod("POST"); c.setConnectTimeout(15000); c.setReadTimeout(30000);
        c.setRequestProperty("apikey", s[1]); c.setRequestProperty("Authorization", "Bearer " + s[1]);
        c.setRequestProperty("x-device-secret", s[2]); c.setRequestProperty("Content-Type", type); c.setDoOutput(true);
        return c;
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream();
        if (in == null) return "";
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(); byte[] b = new byte[4096]; int n;
        while ((n = in.read(b)) > 0) o.write(b, 0, n);
        return o.toString("UTF-8");
    }

    private String postJson(String query, JSONObject body) throws Exception {
        String[] s = session(); if (s == null) throw new Exception("no device key");
        HttpURLConnection c = open(s, query, "application/json");
        try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes("UTF-8")); }
        int code = c.getResponseCode(); String r = read(c);
        if (code >= 300) throw new Exception(code + " " + r);
        return r;
    }

    private long insertSos(long pressedAt) {
        try {
            JSONObject body = new JSONObject();
            body.put("reason", "Power button SOS"); body.put("pressed_at", pressedAt);
            Location l = lastLoc != null ? lastLoc : lastLocation();
            if (l != null) { body.put("lat", l.getLatitude()); body.put("lng", l.getLongitude()); body.put("acc", l.getAccuracy()); }
            return new JSONObject(postJson("action=start", body)).getLong("id");
        } catch (Exception e) { Log.w(TAG, "sos start", e); return -1; }
    }

    private void postLoc(long id, Location l) {
        try { postJson("action=loc", new JSONObject().put("sos_id", id).put("lat", l.getLatitude()).put("lng", l.getLongitude()).put("acc", l.getAccuracy())); }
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
                String[] ss = session(); if (ss == null) break;
                try {
                    HttpURLConnection c = open(ss, "action=chunk&sos_id=" + id + "&seq=" + s, "audio/mp4");
                    try (OutputStream o = c.getOutputStream(); FileInputStream in = new FileInputStream(f)) {
                        byte[] b = new byte[8192]; int n; while ((n = in.read(b)) > 0) o.write(b, 0, n);
                    }
                    int code = c.getResponseCode(); read(c);
                    if (code < 300) { f.delete(); return; }
                    Log.w(TAG, "upload " + code);
                } catch (Exception e) { Log.w(TAG, "upload", e); }
                try { Thread.sleep(5000L * (attempt + 1)); } catch (InterruptedException e) { return; }
            }
            synchronized (pending) { pending.add(new Object[] { f, s }); } // retried when the network comes back
        });
    }
}
