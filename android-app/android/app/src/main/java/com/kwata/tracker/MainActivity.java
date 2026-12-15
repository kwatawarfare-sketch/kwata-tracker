package com.kwata.tracker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.webkit.WebView;
import com.getcapacitor.Bridge;
import com.getcapacitor.BridgeActivity;
import com.getcapacitor.WebViewListener;

/**
 * Capacitor shell for Kwata Tracker.
 * The SOS home-screen widget and the long-press "SOS" shortcut launch this activity with
 * action {@link #ACTION_SOS} and data kwata://sos. The web app then opens its SOS countdown
 * through window.KT.sos() (same 5-second countdown and PIN-to-stop as the in-app button).
 */
public class MainActivity extends BridgeActivity {

    public static final String ACTION_SOS = "com.kwata.tracker.SOS";
    public static final String EXTRA_SOS = "kwata_sos";

    /** Calls KT.sos() as soon as the web app has defined it (retries for ~10 s). */
    private static final String SOS_JS =
        "(function k(n){try{if(window.KT&&window.KT.sos){window.KT.sos();return;}}catch(e){}" +
        "if(n<50)setTimeout(function(){k(n+1);},200);})(0);";

    private boolean created = false;
    private boolean pendingSos = false;
    private boolean pageLoaded = false;
    private String pendingJs = null;
    /** Hidden SOS: volume-down pressed 5 times within 3 s while Kwata is open. Volume still changes normally. */
    private final long[] volTimes = new long[5];
    private int volIdx = 0;

    /**
     * Power button x3: Android never lets apps read the power key, so we count screen off/on changes.
     * Three changes within 2.5 s (off, on, off) = three presses. Runs while the Kwata process is alive
     * (the "Sharing location" foreground service keeps it alive when the app is in the background).
     */
    private final long[] scrTimes = new long[3];
    private int scrIdx = 0;
    private BroadcastReceiver screenRx;
    static volatile MainActivity live;
    static volatile String queuedJs = null;

    /** Runs JS in the web app if it is loaded; otherwise keeps it until the app next opens. */
    static void eval(String js, long sosId) {
        MainActivity a = live;
        if (a != null && a.pageLoaded) a.runJs(js);
        else queuedJs = js;
    }
    private void watchPowerButton() {
        screenRx = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (SosGuardService.running()) return; // the protection service handles it (and records)
                long now = SystemClock.elapsedRealtime();
                scrTimes[scrIdx % 3] = now; scrIdx++;
                if (scrIdx >= 3 && now - scrTimes[scrIdx % 3] < 2500) {
                    scrIdx = 0; java.util.Arrays.fill(scrTimes, 0);
                    runJs("try{window.KTpowerSOS&&window.KTpowerSOS()}catch(e){}");
                }
            }
        };
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        getApplicationContext().registerReceiver(screenRx, f);
    }

    @Override
    public void onResume() {
        super.onResume();
        // Restart protection while we are on screen (Android 14 only allows starting a microphone service from the foreground).
        try {
            if (SosGuardService.prefs(this).getBoolean("enabled", false) && !SosGuardService.running()
                && androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                androidx.core.content.ContextCompat.startForegroundService(this, new Intent(this, SosGuardService.class));
        } catch (Exception e) {}
    }

    @Override
    public void onDestroy() {
        try { if (screenRx != null) getApplicationContext().unregisterReceiver(screenRx); } catch (Exception e) {}
        if (live == this) live = null;
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN && event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            long now = SystemClock.elapsedRealtime();
            volTimes[volIdx % 5] = now; volIdx++;
            if (volIdx >= 5 && now - volTimes[volIdx % 5] < 3000) {
                volIdx = 0; java.util.Arrays.fill(volTimes, 0);
                if (pageLoaded) runJs("try{window.KTsilentSOS&&window.KTsilentSOS()}catch(e){}");
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        registerPlugin(StepsPlugin.class);
        registerPlugin(WidgetBridgePlugin.class);
        registerPlugin(KwataNativePlugin.class);
        super.onCreate(savedInstanceState);
        // Cold start from the widget or shortcut: fire once the page has loaded.
        pendingSos = savedInstanceState == null && isSos(getIntent());
        pendingJs = savedInstanceState == null ? linkJs(getIntent()) : null;
        Bridge b = getBridge();
        if (b != null) {
            b.addWebViewListener(new WebViewListener() {
                @Override
                public void onPageLoaded(WebView webView) {
                    pageLoaded = true;
                    if (queuedJs != null) { final String q = queuedJs; queuedJs = null; runJs("setTimeout(function(){" + q + "},1500)"); }
                    if (pendingJs != null) { runJs(pendingJs); pendingJs = null; }
                    if (pendingSos) {
                        pendingSos = false;
                        runSos();
                    }
                }
            });
        }
        created = true;
        live = this;
        watchPowerButton();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        // BridgeActivity.load() also routes the launch intent through here during onCreate; that case is handled above.
        if (!created) return;
        String js = linkJs(intent);
        if (js != null) { setIntent(intent); if (pageLoaded) runJs(js); else pendingJs = js; return; }
        if (!isSos(intent)) return;
        setIntent(intent);
        if (pageLoaded) runSos();
        else pendingSos = true;
    }

    /** kwata://buzz and kwata://map from the circle widget. */
    private String linkJs(Intent intent) {
        if (intent == null || intent.getData() == null || !"kwata".equals(intent.getData().getScheme())) return null;
        String h = intent.getData().getHost();
        String fn = "buzz".equals(h) ? "KTbuzzAll" : "map".equals(h) ? "KTshowMap" : null;
        if (fn == null) return null;
        return "(function k(n){try{if(window." + fn + "){window." + fn + "();return;}}catch(e){}if(n<50)setTimeout(function(){k(n+1);},200);})(0);";
    }

    void runJs(final String js) {
        final Bridge b = getBridge();
        if (b == null || b.getWebView() == null || js == null) return;
        final WebView wv = b.getWebView();
        wv.post(() -> wv.evaluateJavascript(js, null));
    }

    private void runSos() {
        final Bridge b = getBridge();
        if (b == null || b.getWebView() == null) return;
        final WebView wv = b.getWebView();
        wv.post(() -> wv.evaluateJavascript(SOS_JS, null));
    }

    static boolean isSos(Intent intent) {
        if (intent == null) return false;
        if (ACTION_SOS.equals(intent.getAction())) return true;
        if (intent.getBooleanExtra(EXTRA_SOS, false)) return true;
        Uri d = intent.getData();
        return d != null && "kwata".equals(d.getScheme()) && "sos".equals(d.getHost());
    }
}
