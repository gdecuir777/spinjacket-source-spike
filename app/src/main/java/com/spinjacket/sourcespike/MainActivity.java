package com.spinjacket.sourcespike;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * Spinjacket for Fire TV. Opens, links to the owner's account, finds the Sonos and BluOS speakers by itself and shows
 * what they play. No PC and no setup screen.
 *
 * HOW: a tiny localhost web server (DisplayServer) serves the shared display page (made by the broker) at /localtv
 * and feeds it /localtv/state, the same contract the PC app uses. A WebView draws it. The broker composes the look and
 * picks the covers; this class reads the speakers, decides which room to follow, and owns the app shell:
 *   launch   -> link screen until the TV is linked or the owner picks the Free version -> display
 *   speakers -> remembered between launches, searched for at start and quietly again from time to time
 *   Back     -> closes the picker if it is open, otherwise exits. Menu button -> room picker (engine).
 *   RULE     -> this class reads, resolves and feeds. What the viewer sees belongs to the shared display engine.
 *   Play/Pause five times -> diagnostics.
 * Design notes: docs/DEV_NOTES.md in the spinjacket repo.
 */
public class MainActivity extends Activity {

    private FrameLayout root;          // the physical screen
    private FrameLayout stage;         // everything we draw; turned 90 degrees for a sideways-mounted TV
    private TextView diagView;         // hidden diagnostics
    private final java.util.ArrayDeque<String> logLines = new java.util.ArrayDeque<>();

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private ScheduledExecutorService poller;
    private ScheduledFuture<?> pollTask;
    private WifiManager.MulticastLock multicastLock;
    private ScheduledExecutorService finder;   // speaker search, its own thread so a scan never delays the music

    // BluOS discovers over mDNS/Bonjour (_musc._tcp), NOT the Sonos SSDP above.
    private NsdManager nsd;
    private NsdManager.DiscoveryListener bluosListener;
    private final java.util.ArrayDeque<NsdServiceInfo> resolveQueue = new java.util.ArrayDeque<>();
    private boolean resolving = false;
    private static final String BLUOS_SERVICE = "_musc._tcp.";

    private WebView web;
    private DisplayServer server;
    private volatile boolean displaying = false;   // the display is up (not the link screen)
    private volatile boolean started = false;      // on screen right now (between onStart and onStop)
    private volatile boolean ready = false;        // the local server is up
    private volatile boolean free = false;         // the owner chose the Free version (no account)
    private volatile int unlinked = 0;             // times in a row the broker said this TV is not linked

    private static final String BROKER = BuildConfig.BROKER;

    // Owner account binding (reuses the display pairing flow): token -> license ->
    // tier + the owner's R2 assets. Persisted so pairing happens once.
    private SharedPreferences prefs;
    private volatile String token = "";
    private volatile String deviceId = "";
    private volatile boolean pairing = false;

    private volatile String lastTrackKey = "";
    private volatile String lastPushedKey = "";   // last track actually DELIVERED to the display (self-heal)
    private volatile String lastTitle = "", lastArtist = "", lastAlbum = "", lastCover = "";   // for the live look-refresh
    // 2b/2c: album dominant color (for the broker gradient) + playback position/duration + the
    // device wall-clock at the position read (so the engine can interpolate synced lyrics).
    private volatile String lastDominant = "";
    private volatile int dominantTries = 0;       // > 0: the cover could not be read for its color yet, tries left
    private volatile String lastSettingsCode = "";   // per-screen settings code from the broker (QR control; Pro only)
    private volatile long lastPosMs = 0, lastDurMs = 0, lastPosWall = 0;
    // Playback position captured PER zone during the probe loop (ip -> {posMs,durMs,posWall}). probe()
    // sets the shared lastPos* as a side effect for whichever zone it just read, so with several zones
    // the last one probed (often idle, RelTime 0) would win and freeze synced lyrics at line 1. feed()
    // applies the ACTIVE zone's captured position so the stick always reports the followed zone's.
    private final Map<String, long[]> zonePos = new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService resolveExec = Executors.newSingleThreadExecutor();

    // AUTO source: follow whichever discovered zone is playing (like the PC app's auto_source).
    private volatile String autoActiveIp = null;                 // zone auto currently follows
    private final Map<String, String> protoByIp = new java.util.concurrent.ConcurrentHashMap<>(); // ip -> "sonos"/"bluos"
    // Auto source priority (from the broker-composed payload) + sticky-selection state (GDe 2026-12-23).
    // Mirrors the PC app's auto_source_order + sticky priority: keep the source we follow while it
    // plays, let only a HIGHER-priority source type preempt, and ride out a gap with a grace window.
    private volatile String[] autoSourceOrder = {"soundtrack", "sonos", "bluos", "roon", "spotify"};
    // now_playing_source (PC parity): "auto" (detect, sticky priority across types) or a specific
    // type ("sonos"/"bluos") to follow only that. Read from the broker-composed payload.
    private volatile String nowPlayingSource = "auto";
    private volatile long autoIdleSince = 0L;          // when the followed zone went quiet (grace timer)
    private static final long AUTO_GRACE_MS = 13000L;  // ride out a song gap before dropping (PC: 13s)
    private static final long HOLD_MS = 6000L;         // nothing playing anywhere: keep the cover this long (PC idle_seconds: 6)
    private static final long LOST_MS = 20000L;        // the speaker stopped answering (Wi-Fi hiccup): be more patient
    private final Map<String, Integer> fails = new java.util.concurrent.ConcurrentHashMap<>();      // reads missed in a row
    private final Map<String, Long> retryAt = new java.util.concurrent.ConcurrentHashMap<>();       // silent speaker: next time to try
    private final Map<String, Long> lastSeen = new java.util.concurrent.ConcurrentHashMap<>();
    // Sonos-style zone prompt: follow ONE zone; ASK (never auto-switch) when another room also plays.
    private volatile boolean zonePrompt = false;
    private volatile String zonePromptSig = "";        // sorted playing IPs when last raised/dismissed
    private volatile String lastZonesJson = "[]";      // zones snapshot (for the broker + local surfaces)
    // EVERY discovered zone (not just the ones playing) so a user can pick a specific speaker on
    // demand, PC-style. Each entry = {ip, playingFlag("1"/"0"), title, artist}. Rebuilt every tick.
    private volatile java.util.List<String[]> lastAllZones = new java.util.ArrayList<>();
    private volatile String pendingZoneTarget = null;  // a surface's answer: an ip to follow, or "__keep__"
    private volatile String userChosenIp = null;       // zone the owner explicitly chose: follow it, ignore priority
    private volatile boolean menuOpen = false;          // true while the engine's speaker picker/prompt is showing (JS bridge)
    private final Map<String, String> roomNames = new LinkedHashMap<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";

    // ================================================================= app shell
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("spinjacket", MODE_PRIVATE);
        token = nz(prefs.getString("sj_token", ""));
        free = token.isEmpty() && prefs.getBoolean("sj_free", false);

        root = new FrameLayout(this);          // transparent, so the branded launch picture stays until the display has drawn
        stage = new FrameLayout(this);
        root.addView(stage, fill());
        setContentView(root);
        android.graphics.Point px = new android.graphics.Point();
        getWindowManager().getDefaultDisplay().getRealSize(px);
        screenW = px.x; screenH = px.y;
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (r - l > 0 && (r - l != screenW || b - t != screenH)) { screenW = r - l; screenH = b - t; ui.post(this::shapeStage); }
        });
        String look = nz(prefs.getString("sj_look", ""));
        sideways = look.contains("\"is_portrait\":true");
        shapeStage();
        hideSystemUi();

        loadSpeakers();
        makeWeb();
        startDisplayServer(look);
    }

    private static FrameLayout.LayoutParams fill() {
        return new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
    }

    private void makeWeb() {
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.setBackgroundColor(0);   // see-through until the page paints: the launch picture shows instead of black
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView v, String url, Bitmap icon) { menuOpen = false; }   // a fresh page has no picker open
            @Override public void onPageFinished(WebView v, String url) { if (url != null && url.startsWith("http://127.0.0.1")) v.setBackgroundColor(0xFF000000); }
            @Override public void onReceivedError(WebView v, int code, String why, String url) { ui.postDelayed(() -> { if (web == v) v.loadUrl(url); }, 2000); }
            // Low-memory sticks can kill the page's process. Without this the whole app dies with it.
            @Override public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail d) {
                log("display page was stopped by the system; starting it again");
                stage.removeView(v); v.destroy(); menuOpen = false; makeWeb(); showPage();
                return true;
            }
        });
        // Fire TV: the WebView must be focusable + hold focus, or D-pad key events never
        // reach the page (so the zone-prompt chooser can't be navigated with the remote).
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        // Bridge so the engine can tell us when its speaker picker/prompt is open. We forward
        // D-pad keys to the page in dispatchKeyEvent (below) because a Fire TV WebView does not
        // reliably take D-pad focus, so relying on the page's own key listener alone is not enough.
        web.addJavascriptInterface(new SJHost(), "SJHost");
        stage.addView(web, 0, fill());
    }

    /** Load the display engine from assets and start the localhost server that feeds it. */
    private void startDisplayServer(final String look) {
        io.execute(() -> {
            for (int attempt = 0; server == null && attempt < 20; attempt++) {
                try {
                    DisplayServer d = new DisplayServer(engine(), this::log);
                    d.setZoneAnswerListener(t -> pendingZoneTarget = t);
                    d.setBrokerAuth(BROKER, token);   // may be "" until linking completes
                    d.setFree(free);
                    if (!look.isEmpty() && (free || !token.isEmpty())) d.setComposed(look, "");   // last known look, so a start without internet still looks right
                    d.start();
                    server = d;
                } catch (Exception e) {
                    log("Display server failed to start: " + e);
                    try { Thread.sleep(1500); } catch (InterruptedException ie) { return; }
                }
            }
            ui.post(() -> { ready = true; showPage(); wake(); });
        });
    }

    // ---- the display page. It is made in ONE place (the broker) for every kind of screen. This app carries a starter copy and
    //      fetches the newer one by itself whenever the broker says there is one, so a display change never needs an app update.
    private java.io.File engineFile() { return new java.io.File(getFilesDir(), "display.html"); }
    private static boolean engineOk(String h) { return h.length() > 60000 && h.contains("__SJ_HOST='firetv'") && h.contains("__sjKey=") && h.contains("/localtv/state") && h.trim().endsWith("</html>"); }
    private String engine() throws Exception {
        if (prefs.getInt("sj_engine_app", 0) == BuildConfig.VERSION_CODE) try (InputStream is = new java.io.FileInputStream(engineFile())) {
            String h = new String(readAll(is), "UTF-8");
            if (engineOk(h)) return h;
        } catch (Exception e) { /* none saved: the starter copy */ }
        return asset("local_display.html");
    }
    private volatile String engineSkip = "";      // a version that did not work here, or that we already tried
    private void checkEngine(final String want) {
        final DisplayServer d = server;
        if (d == null || want == null || want.isEmpty() || want.equals(d.build()) || want.equals(engineSkip)) return;
        engineSkip = want;
        if (want.equals(prefs.getString("sj_engine_bad", ""))) return;
        Thread th = new Thread(() -> {
            try {
                String h = httpGet(BROKER + "/display/engine", 20000);
                if (!engineOk(h)) { log("display update: not usable, keeping the current one"); return; }
                d.setHtml(h);
                log("display updated to " + d.build());
                // Give it 25 seconds to open and ask for its content. If it never does, go back to the starter copy.
                for (int i = 0; i < 25; i++) { nap(1000); if (!started || server != d) return; if (d.asked() > 4) { saveEngine(h); return; } }
                log("display update did not start; going back");
                prefs.edit().putString("sj_engine_bad", want).apply();
                engineFile().delete();
                d.setHtml(asset("local_display.html"));
                ui.post(() -> { if (web != null) web.reload(); });
            } catch (Exception e) { log("display update: " + e); nap(60000); engineSkip = ""; }
        }, "sj-engine");
        th.setDaemon(true);
        th.start();
    }
    private void saveEngine(String h) throws Exception {
        java.io.File t = new java.io.File(getFilesDir(), "display.tmp");
        try (OutputStream os = new java.io.FileOutputStream(t)) { os.write(h.getBytes("UTF-8")); }
        if (t.renameTo(engineFile())) prefs.edit().putInt("sj_engine_app", BuildConfig.VERSION_CODE).apply();
    }

    private String asset(String name) throws Exception { return new String(assetBytes(name), "UTF-8"); }
    private byte[] assetBytes(String name) throws Exception { try (InputStream is = getAssets().open(name)) { return readAll(is); } }

    /** One page for everything: it shows the link screen, the music or the slideshow from the facts DisplayServer gives it. */
    private void showPage() {
        if (!ready || server == null || web == null) return;
        displaying = free || !token.isEmpty();
        server.setLinking(!displaying);
        if (web.getUrl() == null || !web.getUrl().startsWith("http://127.0.0.1")) { menuOpen = false; web.loadUrl("http://127.0.0.1:" + server.getPort() + "/localtv"); }
        web.requestFocus();
        hideSystemUi();
        if (displaying) ui.postDelayed(() -> {
            String names; synchronized (roomNames) { names = android.text.TextUtils.join(", ", roomNames.values()); }
            if (displaying && server != null && lastPushedKey.isEmpty() && server.notice().isEmpty())
                status(names.isEmpty() ? "Looking for your speakers..." : "Ready. Play some music on " + clip(names, 90) + ".", names.isEmpty() ? 0 : 12000);
        }, 3000);
    }

    /** Start everything that should only run while we are on screen. Safe to call twice. */
    private void wake() {
        if (!ready || !started) return;
        watchNetwork(true);
        startPolling();
        startFinder();
        primeLook();
        if (!displaying) startPairing();
    }

    // ---------------------------------------------------- linking to an account
    /** Ask the broker for a code, show it, and wait until the owner enters it. A code lasts 15 minutes, so a new one
     *  replaces it before that; with no internet it keeps trying. */
    private void startPairing() {
        if (pairing) return;
        pairing = true;
        final DisplayServer d = server;
        d.setLink("", "connecting");
        Thread th = new Thread(() -> {
            while (pairing) {
                String did = null;
                long until = 0;
                try {
                    String res = httpPostJson(BROKER + "/display/pair", "{}", 15000);
                    did = between(res, "\"device_id\":\"", "\"");
                    String code = between(res, "\"code\":\"", "\"");
                    if (did == null || code == null) throw new Exception("no code in the answer");
                    until = System.currentTimeMillis() + 14 * 60 * 1000L;
                    d.setLink(code, "ready");
                    log("Link code: " + code);
                } catch (Exception e) {
                    d.setLink("", "offline");
                    log("Link code: " + e);
                    nap(5000);
                    continue;
                }
                while (pairing && System.currentTimeMillis() < until) {
                    nap(3000);
                    try {
                        String st = httpGet(BROKER + "/display/pair-status?device_id=" + URLEncoder.encode(did, "UTF-8"), 10000);
                        String tok = st.contains("\"paired\":true") ? between(st, "\"token\":\"", "\"") : null;
                        if (tok != null && !tok.isEmpty() && pairing) { pairing = false; linked(tok); }
                    } catch (Exception e) { /* a missed check: ask again in 3 seconds */ }
                }
            }
        }, "sj-link");
        th.setDaemon(true);
        th.start();
    }

    private static void nap(long ms) { try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); } }

    private void linked(String tok) {
        token = tok; free = false; unlinked = 0;
        prefs.edit().putString("sj_token", tok).remove("sj_free").remove("sj_look").apply();
        keptLook = "";
        server.setBrokerAuth(BROKER, tok); server.setFree(false); server.clearLook();
        lastPushedKey = "";          // show the song that is playing right away
        log("Linked to an account.");
        primeLook();
        ui.post(() -> { if (menuOpen) pageKey(KeyEvent.KEYCODE_BACK); showPage(); });   // the picker with the link code has done its job
    }

    /** Free version, Menu button: the shared picker already has a "scan with your phone" spot, so hand it a link code. Once the
     *  owner has scanned it and signed in, this TV becomes theirs. Only watched for five minutes after the button. */
    private volatile long offerUntil = 0;
    private void offerLink() {
        if (menuOpen) { pageKey(KeyEvent.KEYCODE_MENU); return; }
        final boolean watching = System.currentTimeMillis() < offerUntil;
        offerUntil = System.currentTimeMillis() + 5 * 60 * 1000L;
        if (watching) { pageKey(KeyEvent.KEYCODE_MENU); return; }     // the code on offer is still good
        Thread th = new Thread(() -> {
            String did = null;
            try {
                String res = httpPostJson(BROKER + "/display/pair", "{}", 4000);
                did = between(res, "\"device_id\":\"", "\"");
                final String code = between(res, "\"code\":\"", "\"");
                if (did != null && code != null) server.setSettingsQr(BROKER + "/qr?pair=" + code, "connect.spinjacket.com/standalone   code " + code);
            } catch (Exception e) { log("Link code: " + e); }
            final String d = did;
            ui.post(() -> { if (web != null) web.evaluateJavascript("fetch('/localtv/state?since=x').then(function(r){return r.json();}).then(function(s){window.__sjQrUrl=s.settings_qr||'';window.__sjSetupUrl=s.settings_url||'';}).catch(function(){}).then(function(){window.__sjKey&&window.__sjKey(82);})", null); });
            while (d != null && free && started && System.currentTimeMillis() < offerUntil) {
                nap(3000);
                try {
                    String st = httpGet(BROKER + "/display/pair-status?device_id=" + URLEncoder.encode(d, "UTF-8"), 10000);
                    String tok = st.contains("\"paired\":true") ? between(st, "\"token\":\"", "\"") : null;
                    if (tok != null && !tok.isEmpty() && free) { linked(tok); return; }
                } catch (Exception e) { /* a missed check: ask again */ }
            }
            offerUntil = 0;
            if (free && server != null) server.setSettingsQr("", "");
        }, "sj-offer");
        th.setDaemon(true);
        th.start();
    }

    /** The owner picked the Free version: no account, Free features, Powered by Spinjacket. */
    private void useFree() {
        pairing = false; free = true;
        prefs.edit().putBoolean("sj_free", true).apply();
        server.setFree(true); server.clearLook(); lastPushedKey = ""; freeLookAt = 0;
        log("Using the Free version.");
        primeLook();
        showPage();
    }

    /** The owner removed this screen from the account (or asked to link from the Free version): back to the link screen. */
    private void wasUnlinked() {
        if (++unlinked < 2) return;      // one odd answer must not sign a venue's TV out
        log("This TV is no longer linked.");
        ui.post(this::toLinkScreen);
    }
    private void toLinkScreen() {
        token = ""; free = false; unlinked = 0; lastSettingsCode = ""; keptLook = "";
        prefs.edit().remove("sj_token").remove("sj_free").remove("sj_look").apply();
        server.setBrokerAuth(BROKER, ""); server.setFree(false); server.clearLook();
        sideways = false; shapeStage(); hideStatus();
        showPage();
        startPairing();
    }

    // ------------------------------------------------------------ the look we keep
    private volatile String keptLook = "";
    /** Remember the look (not the song) so a cold start without internet still shows the owner's design, and turn the
     *  picture when the owner switches between landscape and portrait. */
    private void keepLook(String payload) {
        int i = payload.indexOf("\"now_playing\":{"), e = (i < 0) ? -1 : payload.indexOf("}", i);
        String look = (e > i && i >= 0) ? payload.substring(0, i) + "\"now_playing\":{}" + payload.substring(e + 1) : payload;
        if (look.equals(keptLook)) return;
        keptLook = look;
        prefs.edit().putString("sj_look", look).apply();
        // The two switches that belong to the TV itself. They are set in the phone menu, like everything else.
        boolean auto = !look.contains("\"device\":{\"autostart\":false"), flip = look.contains("\"turn\":270");
        final boolean p = look.contains("\"is_portrait\":true"), turned = flip != prefs.getBoolean("sj_flip", false);
        prefs.edit().putBoolean("sj_autostart", auto).putBoolean("sj_flip", flip).apply();
        ui.post(() -> { if (p != sideways || turned) { sideways = p; shapeStage(); } });
    }

    private volatile int screenW = 1920, screenH = 1080;
    private volatile boolean sideways = false;
    /** A Fire TV always sends a wide picture, even to a TV mounted on its side. So for Portrait we draw a tall picture
     *  and turn it. A device that is really tall already needs no turning. */
    private void shapeStage() {
        boolean turn = sideways && screenW > screenH;
        FrameLayout.LayoutParams lp = turn ? new FrameLayout.LayoutParams(screenH, screenW, Gravity.CENTER) : fill();
        stage.setLayoutParams(lp);
        stage.setRotation(turn ? (prefs.getBoolean("sj_flip", false) ? 270 : 90) : 0);
    }

    /** A short message for the viewer. The display page draws it; it goes away by itself after ms (0 = stays until the next one). */
    private void status(String msg, long ms) { DisplayServer d = server; if (d != null) d.setNotice(msg, ms); }
    private void hideStatus() { status("", 0); }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    /** JS bridge: the engine calls SJHost.onMenuState(open) when its speaker picker/prompt shows or hides. */
    private class SJHost {
        @JavascriptInterface
        public void onMenuState(boolean open) { menuOpen = open; }
    }

    /**
     * Fire TV remote. A Fire TV WebView does not reliably hold D-pad focus, so the page's own
     * keydown listener often never fires. We intercept the remote here and forward the raw Android
     * keycode into the engine (window.__sjKey), which opens / navigates / selects the speaker picker.
     * While the picker is open we consume nav keys so the remote drives the list; BACK closes it.
     * With nothing open BACK exits to the Fire TV home, no question asked. On the link screen OK chooses the Free version.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int kc = event.getKeyCode();
        if (event.getAction() != KeyEvent.ACTION_DOWN) return (kc == KeyEvent.KEYCODE_BACK) || super.dispatchKeyEvent(event);
        if (kc == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE && event.getRepeatCount() == 0) {   // five times within 4 seconds: diagnostics
            long n = System.currentTimeMillis();
            if (n - ppFirst > 4000) { ppFirst = n; ppCount = 0; }
            if (++ppCount >= 5) { ppCount = 0; showDiag(diagView == null); }
        }
        if (kc == KeyEvent.KEYCODE_BACK) {
            if (event.getRepeatCount() > 0) return true;
            if (diagView != null) showDiag(false);
            else if (menuOpen) pageKey(kc);        // close the picker first
            else finish();                         // nothing open: Back leaves the app at once (GDe 2026-11-29 and 2027-01-02; Amazon requires it on Vega)
            return true;
        }
        boolean ok = kc == KeyEvent.KEYCODE_DPAD_CENTER || kc == KeyEvent.KEYCODE_ENTER || kc == KeyEvent.KEYCODE_BUTTON_A;
        if (!displaying) { if (ok && ready && event.getRepeatCount() == 0) { useFree(); return true; } return super.dispatchKeyEvent(event); }
        switch (kc) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_BUTTON_A: {
                // Always forward (harmless when the picker is closed), but consume only while it is open.
                pageKey(kc);
                return menuOpen;
            }
            case KeyEvent.KEYCODE_MENU:
                // MENU opens the on-demand speaker picker (pick any speaker, even idle ones).
                if (free) offerLink(); else pageKey(kc);
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }
    private long ppFirst = 0;
    private int ppCount = 0;

    private void pageKey(final int code) {
        ui.post(() -> { if (web != null) web.evaluateJavascript("window.__sjKey&&window.__sjKey(" + code + ")", null); });
    }

    private void hideSystemUi() {
        try {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                  | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                  | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                  | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        } catch (Exception ignored) {}
    }

    /** On screen: read the speakers and talk to the broker. Off screen: stop, so nothing runs behind other apps. */
    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        if (web != null) { web.onResume(); web.resumeTimers(); }
        hideSystemUi();
        wake();
    }

    private android.net.ConnectivityManager.NetworkCallback netWatch;
    /** After a power cut the TV is up before the Wi-Fi is. The moment the network is there, forget every "not answering". */
    private void watchNetwork(boolean on) {
        final android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        try {
            if (!on) { if (netWatch != null) cm.unregisterNetworkCallback(netWatch); netWatch = null; return; }
            if (netWatch != null) return;
            netWatch = new android.net.ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(android.net.Network n) {
                    fails.clear(); retryAt.clear(); coverRetryAt = 1;
                    ui.post(() -> { if (started && ready) { log("Network is up."); startPolling(); startFinder(); } });
                }
            };
            cm.registerNetworkCallback(new android.net.NetworkRequest.Builder().build(), netWatch);
        } catch (RuntimeException e) { netWatch = null; }
    }

    @Override
    protected void onStop() {
        started = false; pairing = false;
        watchNetwork(false);
        stopPolling();
        stopFinder();
        if (web != null) web.onPause();
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean on) { super.onWindowFocusChanged(on); if (on) hideSystemUi(); }

    @Override
    protected void onDestroy() {
        pairing = false;
        stopPolling();
        stopFinder();
        if (server != null) { server.stop(); server = null; }
        io.shutdownNow();
        resolveExec.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        if (web != null) { stage.removeView(web); web.destroy(); web = null; }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- diagnostics
    private void log(final String msg) {
        final String line = "[" + clock.format(new Date()) + "] " + msg;
        android.util.Log.i("Spinjacket", msg);
        synchronized (logLines) { logLines.add(line); while (logLines.size() > 200) logLines.poll(); }
        ui.post(() -> { if (diagView != null) fillDiag(); });
    }
    private void fillDiag() {
        StringBuilder b = new StringBuilder("Spinjacket " + BuildConfig.VERSION_NAME + "   screen " + screenW + "x" + screenH + "   " + (free ? "Free" : token.isEmpty() ? "not linked" : "linked")
                + "   following " + (autoActiveIp == null ? "nothing" : roomFor(autoActiveIp)) + "\n");
        synchronized (roomNames) { for (Map.Entry<String, String> e : roomNames.entrySet()) b.append("  ").append(e.getValue()).append("  ").append(e.getKey()).append("  ").append(nz(protoByIp.get(e.getKey()))).append(fails.containsKey(e.getKey()) ? "  (not answering)" : "").append('\n'); }
        synchronized (logLines) { int skip = Math.max(0, logLines.size() - 22), i = 0; for (String s : logLines) if (i++ >= skip) b.append(clip(s, 150)).append('\n'); }
        diagView.setText(b);
    }
    private void showDiag(boolean on) {
        if (!on) { if (diagView != null) { stage.removeView(diagView); diagView = null; } return; }
        diagView = new TextView(this);
        diagView.setBackgroundColor(0xE6000000); diagView.setTextColor(0xFFB8E6F5); diagView.setTextSize(12); diagView.setTypeface(android.graphics.Typeface.MONOSPACE);
        diagView.setPadding(dp(40), dp(28), dp(40), dp(28));
        stage.addView(diagView, fill());
        fillDiag();
    }

    // ------------------------------------------------------------- discovery
    /** Look for speakers now, and quietly again later: often while there are none, rarely once there are. Speakers that are
     *  already known are never dropped by a search, so the music on screen is not disturbed. */
    private synchronized void startFinder() {
        stopFinder();
        final ScheduledExecutorService f = Executors.newSingleThreadScheduledExecutor();
        finder = f;
        f.execute(() -> search(f));
    }
    private synchronized void stopFinder() {
        if (finder != null) { finder.shutdownNow(); finder = null; }
        stopBluosDiscovery();
        releaseMulticast();
    }
    private synchronized void searchNow() { log("Looking for speakers (asked from the phone)."); if (started) startFinder(); }

    private void search(ScheduledExecutorService me) {
        int before;
        synchronized (roomNames) { before = roomNames.size(); }
        if (before == 0) status("Looking for your speakers...", 0);
        acquireMulticast();                 // held for the whole window (SSDP + mDNS)
        try {
            startBluosDiscovery();          // BluOS via mDNS (_musc._tcp), async
            discoverSonosScan();            // Sonos via SSDP, blocks ~3s
            try { Thread.sleep(8000); } catch (InterruptedException ie) { return; }   // mDNS answers take a few seconds more
        } finally {
            stopBluosDiscovery();
            releaseMulticast();
        }
        forgetLostSpeakers();
        int now;
        String names;
        synchronized (roomNames) { now = roomNames.size(); names = android.text.TextUtils.join(", ", roomNames.values()); }
        if (now == 0) status("No Sonos or BluOS speakers found yet. Check that this TV and your speakers are on the same Wi-Fi. Still looking...", 0);
        else if (before == 0 && autoActiveIp == null) status("Found " + clip(names, 90) + ". Play some music.", 12000);
        try { me.schedule(() -> search(me), now == 0 ? 5 : 120, TimeUnit.SECONDS); } catch (RuntimeException closed) { }
    }

    /** Add a discovered speaker, or note that a known one is still there (SSDP and mDNS answer on different threads). */
    private void addSpeaker(String ip, String name, String kind) {
        String pr = kind.toLowerCase(Locale.US).contains("blu") ? "bluos" : "sonos";
        lastSeen.put(ip, System.currentTimeMillis());
        retryAt.remove(ip);
        synchronized (roomNames) {
            if (name.equals(roomNames.get(ip)) && pr.equals(protoByIp.get(ip))) return;
            // The router gave a speaker a new address: same name, same kind, and the old address has gone quiet.
            java.util.Iterator<Map.Entry<String, String>> it = roomNames.entrySet().iterator();
            while (it.hasNext()) { Map.Entry<String, String> e = it.next(); if (!e.getKey().equals(ip) && e.getValue().equals(name) && pr.equals(protoByIp.get(e.getKey())) && fails.containsKey(e.getKey())) { it.remove(); protoByIp.remove(e.getKey()); } }
            protoByIp.put(ip, pr);
            roomNames.put(ip, name);
        }
        log("Found " + name + " (" + kind + ", " + ip + ")");
        saveSpeakers();
    }

    private void noteOk(String ip) { fails.remove(ip); retryAt.remove(ip); lastSeen.put(ip, System.currentTimeMillis()); }
    /** A speaker that is switched off costs seconds every time we wait for it, so after three misses try it only twice a minute. */
    private void noteFail(String ip) {
        Long again = retryAt.get(ip);
        if (again != null && System.currentTimeMillis() < again) return;
        Integer n = fails.get(ip);
        fails.put(ip, n == null ? 1 : n + 1);
        if (n != null && n >= 2) retryAt.put(ip, System.currentTimeMillis() + 30000L);
    }
    /** Gone for a day and not answering: stop listing it. */
    private void forgetLostSpeakers() {
        boolean cut = false;
        synchronized (roomNames) {
            java.util.Iterator<String> it = roomNames.keySet().iterator();
            while (it.hasNext()) { String ip = it.next(); Long t = lastSeen.get(ip); if (fails.containsKey(ip) && t != null && System.currentTimeMillis() - t > 86400000L) { it.remove(); protoByIp.remove(ip); fails.remove(ip); cut = true; } }
        }
        if (cut) saveSpeakers();
    }

    /** Speakers are remembered so music shows seconds after a power cut, before the first search is done. */
    private void saveSpeakers() {
        StringBuilder b = new StringBuilder();
        synchronized (roomNames) { for (Map.Entry<String, String> e : roomNames.entrySet()) b.append(e.getKey()).append('\t').append(nz(protoByIp.get(e.getKey()))).append('\t').append(e.getValue().replace('\t', ' ').replace('\n', ' ')).append('\n'); }
        prefs.edit().putString("sj_speakers", b.toString()).apply();
    }
    private void loadSpeakers() {
        for (String l : nz(prefs.getString("sj_speakers", "")).split("\n")) {
            String[] p = l.split("\t", 3);
            if (p.length == 3 && !p[0].isEmpty()) { roomNames.put(p[0], p[2]); protoByIp.put(p[0], p[1]); lastSeen.put(p[0], System.currentTimeMillis()); }
        }
    }

    private void discoverSonosScan() {
        java.util.Set<String> seen = new java.util.HashSet<>();
        try {
            DatagramSocket sock = new DatagramSocket();
            sock.setReuseAddress(true);
            sock.setSoTimeout(800);
            sock.setBroadcast(true);
            InetAddress group = InetAddress.getByName(BuildConfig.SSDP_HOST);
            String search =
                    "M-SEARCH * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\n" +
                    "MX: 1\r\n" +
                    "ST: urn:schemas-upnp-org:device:ZonePlayer:1\r\n\r\n";
            byte[] out = search.getBytes("UTF-8");
            for (int i = 0; i < 3; i++) sock.send(new DatagramPacket(out, out.length, group, 1900));

            long end = System.currentTimeMillis() + 3000;
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < end) {
                try {
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    sock.receive(resp);
                    String reply = new String(resp.getData(), 0, resp.getLength(), "UTF-8");
                    if (reply.contains("Sonos") || reply.toLowerCase(Locale.US).contains("zoneplayer")) {
                        String ip = resp.getAddress().getHostAddress();
                        if (!seen.add(ip)) continue;           // each speaker answers every copy of the question
                        String room = sonosRoomName(ip);
                        if (room != null) addSpeaker(ip, room, "Sonos");
                    }
                } catch (java.net.SocketTimeoutException ste) { /* keep waiting */ }
            }
            sock.close();
        } catch (Exception e) {
            log("Sonos SSDP error: " + e);
        }
    }

    // ---------------------------------------------------- BluOS mDNS discovery
    private void startBluosDiscovery() {
        try {
            if (nsd == null) nsd = (NsdManager) getSystemService(NSD_SERVICE);
            stopBluosDiscovery();
            bluosListener = new NsdManager.DiscoveryListener() {
                public void onDiscoveryStarted(String t) {  }
                public void onServiceFound(NsdServiceInfo info) { queueResolve(info); }
                public void onServiceLost(NsdServiceInfo info) {}
                public void onDiscoveryStopped(String t) {}
                public void onStartDiscoveryFailed(String t, int err) { log("BluOS mDNS start failed (" + err + ")"); }
                public void onStopDiscoveryFailed(String t, int err) {}
            };
            nsd.discoverServices(BLUOS_SERVICE, NsdManager.PROTOCOL_DNS_SD, bluosListener);
        } catch (Exception e) {
            log("BluOS discovery error: " + e);
        }
    }

    private synchronized void queueResolve(NsdServiceInfo info) {
        resolveQueue.add(info);
        pumpResolve();
    }

    // Resolve ONE service at a time: concurrent NsdManager.resolveService calls fail on
    // older Android (FAILURE_ALREADY_ACTIVE), so serialize them.
    private synchronized void pumpResolve() {
        if (resolving || resolveQueue.isEmpty() || nsd == null) return;
        resolving = true;
        NsdServiceInfo next = resolveQueue.poll();
        try {
            nsd.resolveService(next, new NsdManager.ResolveListener() {
                public void onServiceResolved(NsdServiceInfo s) {
                    try {
                        String ip = (s.getHost() != null) ? s.getHost().getHostAddress() : null;
                        String name = s.getServiceName();
                        if (ip != null) addSpeaker(ip, (name != null && !name.isEmpty()) ? name : ip, "BluOS");
                    } catch (Exception e) { log("  BluOS resolve read error: " + e); }
                    synchronized (MainActivity.this) { resolving = false; pumpResolve(); }
                }
                public void onResolveFailed(NsdServiceInfo s, int err) {
                    synchronized (MainActivity.this) { resolving = false; pumpResolve(); }
                }
            });
        } catch (Exception e) {
            log("  BluOS resolve error: " + e);
            resolving = false;
        }
    }

    private void stopBluosDiscovery() {
        try { if (nsd != null && bluosListener != null) nsd.stopServiceDiscovery(bluosListener); } catch (Exception ignored) {}
        bluosListener = null;
    }

    private String sonosRoomName(String ip) {
        try {
            String xml = httpGet("http://" + ip + ":1400/xml/device_description.xml", 3000);
            String name = between(xml, "<roomName>", "</roomName>");
            return name != null ? unescapeXml(name) : ip;
        } catch (Exception e) {
            return null;   // did not answer: the next search tries again
        }
    }

    // --------------------------------------------------------------- polling
    private void tick() {
        try { autoTick(); } catch (Throwable t) { log("tick error: " + t); }   // a thrown error would silently end the schedule
    }

    /** AUTO: keep following the committed zone while it plays; when it idles, re-scan all
     *  discovered zones and follow the first one that's playing (like the PC app's auto_source). */
    private void autoTick() {
        // 0. Honor a pending answer from a control surface (phone remote / portal / TV).
        String ans = pendingZoneTarget;
        if (ans != null) {
            pendingZoneTarget = null;
            if (!"__keep__".equals(ans) && roomNames.containsKey(ans)) {
                autoActiveIp = ans; lastTrackKey = ""; lastPushedKey = ""; autoIdleSince = 0;
                userChosenIp = ans;   // lock to the owner's explicit choice (switch only via the prompt, like the PC)
                log("Zone: switched to " + roomFor(ans) + " by request");
            } else {
                userChosenIp = autoActiveIp;   // "keep current" also locks the current zone
                log("Zone: keeping " + (autoActiveIp == null ? "current" : roomFor(autoActiveIp)));
            }
            zonePrompt = false;   // answered; don't re-raise until the playing set changes
        }

        // 1. Probe every discovered zone; collect the ones actually playing. Entry = {ip,title,artist,album,proto}.
        java.util.List<String> ips;
        synchronized (roomNames) { ips = new java.util.ArrayList<>(roomNames.keySet()); }
        java.util.List<String[]> playing = new java.util.ArrayList<>();
        String[] curP = null;
        String nps = nowPlayingSource;
        // Only lock to sources the stick can actually read over the LAN. "auto" and any
        // not-yet-built source (mic/roon/soundtrack/spotify) fall through to full auto-detect,
        // so a stray selection can never blank the screen.
        boolean locked = "sonos".equals(nps) || "bluos".equals(nps);
        // allZones = EVERY discovered zone with its current now-playing state, so the picker can
        // list every speaker (PC sonos_scan_zones parity), while `playing` drives the auto-follow.
        java.util.List<String[]> allZones = new java.util.ArrayList<>();
        for (String ip : ips) {
            Long again = retryAt.get(ip);
            String[] p = (again != null && System.currentTimeMillis() < again) ? null : probe(ip);
            if (p == null) noteFail(ip); else noteOk(ip);
            if (p == null) { String pr0 = protoByIp.get(ip); allZones.add(new String[]{ip, "0", "", "", pr0 == null ? "" : pr0}); continue; }
            zonePos.put(ip, new long[]{lastPosMs, lastDurMs, lastPosWall});   // probe() just set these for THIS ip
            boolean isPl = isPlaying(p[0], p[1]) && !(p[2].isEmpty() && p[3].isEmpty());
            allZones.add(new String[]{ip, isPl ? "1" : "0", p[2], p[3], p[0]});   // p[0] = proto ("sonos"/"bluos")
            if (locked && !nps.equals(p[0])) continue;   // source locked to a specific type (PC parity)
            if (isPl) {
                playing.add(new String[]{ip, p[2], p[3], p[4], p[0], p.length > 5 ? p[5] : ""});
                if (ip.equals(autoActiveIp)) curP = p;
            }
        }
        lastAllZones = allZones;

        // 2. Nothing playing anywhere. Between two songs a speaker reports "stopped" or "transitioning" for a moment, so
        //    keep the cover for the PC's idle time before the slideshow takes over. A pause ends up here too.
        if (playing.isEmpty()) {
            if (autoActiveIp != null) {
                long nowI = System.currentTimeMillis();
                if (autoIdleSince == 0) autoIdleSince = nowI;
                Integer miss = fails.get(autoActiveIp);
                if (nowI - autoIdleSince < ((miss != null && miss > 0) ? LOST_MS : HOLD_MS)) { publishZones(playing); return; }
                autoActiveIp = null; log("Nothing playing.");
            }
            autoIdleSince = 0; zonePrompt = false; zonePromptSig = "";
            publishZones(playing);
            if (!lastPushedKey.isEmpty() || !lastTrackKey.isEmpty()) {
                // Forget the song: a cover still being looked up must not come back over the slideshow.
                lastTrackKey = ""; lastPushedKey = ""; lastTitle = ""; lastArtist = ""; lastAlbum = ""; lastCover = ""; lastDominant = "";
                if (server != null) server.update("", "", "", "");
            }
            return;
        }
        hideStatus();

        // 2b. Explicit user choice (prompt answer): follow that zone regardless of priority, so a
        //     higher-priority room can't override what the owner picked. Released only when the chosen
        //     zone stops (after grace) or the owner answers the prompt again. (PC _auto_sonos_ip)
        if (userChosenIp != null) {
            String[] ucp = null;
            for (String[] e : playing) if (e[0].equals(userChosenIp)) { ucp = e; break; }
            if (ucp != null) {
                if (!userChosenIp.equals(autoActiveIp)) { autoActiveIp = userChosenIp; lastTrackKey = ""; lastPushedKey = ""; }
                autoIdleSince = 0;
                feed(userChosenIp, new String[]{ucp[4], "PLAYING", ucp[1], ucp[2], ucp[3], ucp[5]});
                maybePrompt(playing);
                return;
            }
            long nowU = System.currentTimeMillis();
            if (autoIdleSince == 0) autoIdleSince = nowU;
            if ((nowU - autoIdleSince) < AUTO_GRACE_MS) { maybePrompt(playing); return; }
            userChosenIp = null;   // chosen zone is really gone -> release back to auto selection
        }

        // 3. Highest-priority playing zone (lowest source-type rank; ties keep discovery order).
        String bestIp = playing.get(0)[0]; int bestRank = zoneRank(bestIp);
        for (String[] e : playing) { int r = zoneRank(e[0]); if (r < bestRank) { bestRank = r; bestIp = e[0]; } }
        int curRank = (autoActiveIp != null) ? zoneRank(autoActiveIp) : Integer.MAX_VALUE;

        // 4. No current source, or a strictly HIGHER-priority source type is live -> take it (PC preempts
        //    higher priority immediately). Following the highest-priority zone; the prompt still lets the
        //    owner pick a different room.
        if (autoActiveIp == null || bestRank < curRank) {
            commitZone(bestIp, playing);
            maybePrompt(playing);
            return;
        }

        // 5. Current source is the highest-or-tied priority and still playing -> keep it (sticky). Only
        //    ASK (never auto-switch) when another room is also playing. THIS is the anti-steal fix.
        if (curP != null) {
            autoIdleSince = 0;
            maybePrompt(playing);
            feed(autoActiveIp, curP);
            return;
        }

        // 6. Current zone went quiet. Ride out a grace window (a song gap) before dropping to another zone.
        long now = System.currentTimeMillis();
        if (autoIdleSince == 0) autoIdleSince = now;
        if ((now - autoIdleSince) < AUTO_GRACE_MS) { maybePrompt(playing); return; }

        // 7. Grace expired: the current source is really gone -> drop to the best playing zone.
        commitZone(bestIp, playing);
        maybePrompt(playing);
    }

    /** Rank a zone by its source TYPE's position in auto_source_order (lower = higher priority). */
    private int zoneRank(String ip) {
        String type = protoByIp.get(ip);
        if (type == null) return Integer.MAX_VALUE;
        String[] ord = autoSourceOrder;
        for (int i = 0; i < ord.length; i++) if (ord[i].equals(type)) return i;
        return Integer.MAX_VALUE;
    }

    /** Commit to a zone (log + reset dedup on a real change) and feed its current track. */
    private void commitZone(String ip, java.util.List<String[]> playing) {
        if (!ip.equals(autoActiveIp)) {
            autoActiveIp = ip; lastTrackKey = ""; lastPushedKey = "";
            log("Auto: now following " + roomFor(ip));
        }
        autoIdleSince = 0;
        for (String[] e : playing) {
            if (e[0].equals(ip)) { feed(ip, new String[]{e[4], "PLAYING", e[1], e[2], e[3], e[5]}); break; }
        }
    }

    /** Raise/clear the "another room is playing - switch?" prompt and publish the zone list. */
    private void maybePrompt(java.util.List<String[]> playing) {
        String sig = sigOf(playing);
        if (playing.size() >= 2 && autoActiveIp != null) {
            if (!zonePrompt && !sig.equals(zonePromptSig)) {
                zonePrompt = true; zonePromptSig = sig;
                log("Zone: 2+ rooms playing -> asking which to follow");
            }
        } else if (zonePrompt) {
            zonePrompt = false;
        }
        publishZones(playing);
    }

    private static String sigOf(java.util.List<String[]> playing) {
        java.util.List<String> ips = new java.util.ArrayList<>();
        for (String[] e : playing) ips.add(e[0]);
        java.util.Collections.sort(ips);
        StringBuilder sb = new StringBuilder();
        for (String s : ips) sb.append(s).append(',');
        return sb.toString();
    }

    /** Build the zones snapshot and hand it to the local display server (TV prompt) + stash for the broker. */
    private void publishZones(java.util.List<String[]> playing) {
        // Publish EVERY discovered zone (from lastAllZones), each flagged playing/idle with its
        // current track, so the picker surfaces (TV, phone, portal) can show every speaker and what
        // it is playing. `playing` is unused here now; auto-follow already consumed it.
        java.util.List<String[]> all = lastAllZones;
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < all.size(); i++) {
            String[] e = all.get(i);   // {ip, "1"/"0", title, artist, proto}
            if (i > 0) sb.append(',');
            sb.append("{\"ip\":\"").append(jsonEsc(e[0])).append("\",")
              .append("\"name\":\"").append(jsonEsc(roomFor(e[0]))).append("\",")
              .append("\"playing\":").append("1".equals(e[1]) ? "true" : "false").append(',')
              .append("\"title\":\"").append(jsonEsc(e[2])).append("\",")
              .append("\"artist\":\"").append(jsonEsc(e[3])).append("\",")
              .append("\"proto\":\"").append(jsonEsc(e.length > 4 ? e[4] : "")).append("\"}");
        }
        sb.append(']');
        lastZonesJson = sb.toString();
        if (server != null) server.setZones(lastZonesJson, zonePrompt, autoActiveIp == null ? "" : autoActiveIp);
    }

    /** Probe a zone for play-state + track. Returns {proto, state, title, artist, album} or null. */
    private String[] probe(String ip) {
        String kp = protoByIp.get(ip);
        boolean tryS = !"bluos".equals(kp), tryB = !"sonos".equals(kp);
        if (tryS) {
            try {
                String state = sonosTransportState(ip);
                String[] np = sonosNowPlaying(ip);
                return new String[]{"sonos", state, np[0], np[1], np[2], np[4]};
            } catch (Exception se) { if (!tryB) return null; }
        }
        try {
            String xml = httpGet("http://" + ip + ":11000/Status", 2500);
            String state = orEmpty(between(xml, "<state>", "</state>")).trim();
            String title = orEmpty(between(xml, "<name>", "</name>"));
            if (title.isEmpty()) title = orEmpty(between(xml, "<title1>", "</title1>"));
            String artist = orEmpty(between(xml, "<artist>", "</artist>"));
            if (artist.isEmpty()) artist = orEmpty(between(xml, "<title2>", "</title2>"));
            String album = orEmpty(between(xml, "<album>", "</album>"));
            if (album.isEmpty()) album = orEmpty(between(xml, "<title3>", "</title3>"));
            String bart = unescapeXml(orEmpty(between(xml, "<image>", "</image>")).trim());
            if (!bart.isEmpty() && bart.startsWith("/")) bart = "http://" + ip + ":11000" + bart + (bart.contains("?") ? "&" : "?") + "followRedirects=1";
            String _pt = unescapeXml(title).trim(), _pa = unescapeXml(artist).trim(), _pal = unescapeXml(album).trim();
            String[] _sx = parseSiriusXm(_pt);   // SiriusXM blob at the source (GDe 2027-01-01)
            if (_sx != null) { _pt = _sx[0]; if (!_sx[1].isEmpty()) _pa = _sx[1]; if (!_sx[2].isEmpty()) _pal = _sx[2]; }
            return new String[]{"bluos", state, _pt, _pa, _pal, bart};
        } catch (Exception be) { return null; }
    }

    private boolean isPlaying(String proto, String state) {
        if (state == null) return false;
        if ("sonos".equals(proto)) return state.equals("PLAYING");
        String s = state.toLowerCase(Locale.US);   // BluOS: play / stream = playing
        return s.equals("play") || s.equals("stream");
    }

    /** Push a probed zone's track to the display (dedup + resolve via onTrack). p = {proto,state,title,artist,album}. */
    private void feed(String ip, String[] p) {
        // Report the FOLLOWED zone's playback position (for synced lyrics), not whatever zone probe()
        // happened to read last this tick.
        long[] pz = zonePos.get(ip);
        if (pz != null) { lastPosMs = pz[0]; lastDurMs = pz[1]; lastPosWall = pz[2]; }
        String title = p[2], artist = p[3], album = p[4]; String speakerArt = (p.length > 5) ? p[5] : "";
        if (title.isEmpty() && artist.isEmpty()) return;
        String key = title + "\u0001" + artist;
        if (!key.equals(lastTrackKey)) {
            lastTrackKey = key;
            log("[" + roomFor(ip) + "] NOW PLAYING: " + title + "  -  " + artist
                    + (album.isEmpty() ? "" : "  [" + album + "]"));
        }
        onTrack(title, artist, album, key, speakerArt);
    }

    private synchronized void startPolling() {
        stopPolling();
        poller = Executors.newSingleThreadScheduledExecutor();
        pollTask = poller.scheduleWithFixedDelay(this::tick, 0, 4, TimeUnit.SECONDS);
        // Settings/zone-cmd sync with the broker. Was 8s, which made owner changes on the phone take
        // 8s+ (the delay runs AFTER each round-trip completes); 3s makes them apply in a few seconds.
        // The POST itself is dispatched off-thread (resolveExec) so this stays cheap. (GDe 2026-12-23)
        poller.scheduleWithFixedDelay(this::lookTick, 3, 3, TimeUnit.SECONDS);
    }

    /** Re-pull the broker-composed look so settings changes apply live (no song change
     *  needed). Runs off the poller thread so a slow POST never stalls the reader. */
    private void lookTick() {
        if ((token.isEmpty() && !free) || server == null) return;
        // Free has no settings to follow, so it only asks until it has a look, then now and then.
        if (token.isEmpty()) { long n = System.currentTimeMillis(); if (server.hasLook() && n - freeLookAt < 600000L) return; freeLookAt = n; }
        if (!lookBusy.compareAndSet(false, true)) return;   // one at a time: a slow answer must not build a queue in front of the next cover
        final String t = lastTitle, a = lastArtist, al = lastAlbum, cv = lastCover;
        try { resolveExec.execute(() -> { try {
            if (dominantTries > 0 && cv.equals(lastCover)) { dominantTries--; String d = extractDominantHex(cv); if (d != null) { lastDominant = d; dominantTries = 0; } }
            refreshLook(t, a, al, cv); } finally { lookBusy.set(false); } }); } catch (RuntimeException closed) { lookBusy.set(false); }
    }
    private volatile long freeLookAt = 0;
    private final java.util.concurrent.atomic.AtomicBoolean lookBusy = new java.util.concurrent.atomic.AtomicBoolean(false);

    private synchronized void stopPolling() {
        if (pollTask != null) { pollTask.cancel(true); pollTask = null; }
        if (poller != null) { poller.shutdownNow(); poller = null; }
    }

    private String roomFor(String ip) {
        String r = roomNames.get(ip);
        return r != null ? r : ip;
    }

    /** "H:MM:SS" / "MM:SS" / "SS" -> milliseconds (Sonos RelTime/TrackDuration). 0 on failure. */
    private static long hmsToMs(String t) {
        if (t == null) return 0;
        t = t.trim();
        if (t.isEmpty()) return 0;
        try {
            long s = 0;
            for (String part : t.split(":")) s = s * 60 + Long.parseLong(part.trim());
            return s * 1000L;
        } catch (Exception e) { return 0; }
    }

    /** Album dominant VIBRANT color for the broker gradient (Bucket 2b). Faithful port of the PC
     *  _extract_dominant_vibrant + get_gradient_colors fallback: downscale the cover, vote each
     *  colorful pixel's vibrancy into one of 12 half-rotated hue buckets, take the winning bucket's
     *  vibrancy-weighted mean, reject dark/monochrome. Returns "#rrggbb", "" = this cover has no color (the broker
     *  then uses the PC's teal), or null = the picture could not be read, so lookTick tries again. */
    private String extractDominantHex(String coverUrl) {
        try {
            if (coverUrl == null || !coverUrl.startsWith("http")) return "";
            byte[] bytes = httpGetBytes(coverUrl, 10000);
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            int big = Math.max(o.outWidth, o.outHeight);
            o.inJustDecodeBounds = false; o.inSampleSize = 1;
            while (big / (o.inSampleSize * 2) >= 300) o.inSampleSize *= 2;   // a huge cover must not run a small stick out of memory
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            if (bmp == null) return null;
            int W = bmp.getWidth(), H = bmp.getHeight();
            if (W <= 0 || H <= 0) return "";
            int S = 100;
            int sw = (W >= H) ? S : Math.max(1, W * S / H);
            int sh = (H >= W) ? S : Math.max(1, H * S / W);
            Bitmap small = Bitmap.createScaledBitmap(bmp, Math.max(1, sw), Math.max(1, sh), true);
            int w = small.getWidth(), h = small.getHeight(), n = w * h;
            int[] px = new int[n];
            small.getPixels(px, 0, w, 0, 0, w, h);
            int step = Math.max(1, n / 500);
            final int NB = 12;
            double[] vib = new double[NB], wr = new double[NB], wg = new double[NB], wb = new double[NB];
            for (int i = 0; i < n; i += step) {
                int c = px[i];
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
                int sat = mx - mn;
                double bright = (r + g + b) / 3.0;
                if (sat < 30 || bright < 40) continue;   // grey / near-black pixels don't vote
                double d = mx - mn, hue;
                if (mx == r)      hue = (((g - b) / d) % 6.0) / 6.0;
                else if (mx == g) hue = (((b - r) / d) + 2.0) / 6.0;
                else              hue = (((r - g) / d) + 4.0) / 6.0;
                if (hue < 0) hue += 1.0;
                int idx = (int) (((hue + 1.0 / (2 * NB)) % 1.0) * NB);
                if (idx < 0) idx = 0; if (idx >= NB) idx = NB - 1;
                double v = sat * 0.7 + Math.min(bright, 200) * 0.3;
                vib[idx] += v; wr[idx] += v * r; wg[idx] += v * g; wb[idx] += v * b;
            }
            int best = -1; double bestv = 0;
            for (int i = 0; i < NB; i++) if (vib[i] > bestv) { bestv = vib[i]; best = i; }
            if (best < 0 || bestv <= 0) return "";
            int r = (int) (wr[best] / vib[best]), g = (int) (wg[best] / vib[best]), b = (int) (wb[best] / vib[best]);
            double avgB = (r + g + b) / 3.0;
            int sat2 = Math.max(r, Math.max(g, b)) - Math.min(r, Math.min(g, b));
            if (avgB < 60 || sat2 < 30) return "";   // get_gradient_colors fallback: too dark/monochrome
            return String.format("#%02x%02x%02x", r & 255, g & 255, b & 255);
        } catch (Throwable e) { return null; }
    }

    /** Ensure the display has the current track: push title/artist now, resolve the cover
     *  on the broker, then push the cover. SELF-HEALING: keyed by lastPushedKey (what the
     *  display actually received), NOT lastTrackKey (what we've logged). If the server
     *  wasn't ready when the track first appeared, the next read re-pushes it - this is the
     *  fix for "stuck on the logo until I restart the app." */
    private void onTrack(final String title, final String artist, final String album, final String key, final String speakerArt) {
        if (server == null) return;               // not ready yet; retried next read (lastPushedKey unchanged)
        if (key.equals(lastPushedKey)) {          // already delivered to the display
            if (coverMissed && System.currentTimeMillis() >= coverRetryAt) { coverMissed = false; findCover(title, artist, album, key, speakerArt, false); }
            return;
        }
        lastPushedKey = key;
        artistRetries = 0;   // new track: allow artist-image re-checks again
        server.update(title, artist, album, "");  // show text immediately
        log("  -> sent to display: " + title + " - " + artist);
        coverMissed = false;
        findCover(title, artist, album, key, speakerArt, true);
    }
    private volatile boolean coverMissed = false;     // the last lookup failed because nothing answered (not because there is no cover)
    private volatile long coverRetryAt = 0;

    private void findCover(final String title, final String artist, final String album, final String key, final String speakerArt, final boolean first) {
        resolveExec.execute(() -> {
            resolveFailed = false;
            String cover = resolveCover(title, artist, album);
            if (cover == null && first) {   // cold broker / transient miss: one quick retry
                try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                cover = resolveCover(title, artist, album);
            }
            // PC parity: when the CDN/broker lookup finds nothing (e.g. SiriusXM's blob title),
            // use the Sonos speaker's own art, like the PC's resolve_source_art fallback.
            if (cover == null && resolveFailed && key.equals(lastPushedKey)) { coverRetryAt = System.currentTimeMillis() + 10000L; coverMissed = true; if (!first) return; }
            final boolean hide = HIDDEN.equals(cover);   // the jacket filter: no cover of any kind, the slideshow plays for this song
            if (hide) cover = null;
            if (!hide && cover == null && speakerArt != null && !speakerArt.isEmpty()) cover = speakerArt;
            if (server != null && key.equals(lastPushedKey)) {   // ignore a stale resolve if the track moved on
                server.update(title, artist, album, cover == null ? "" : cover);
                server.setHidden(hide);
                lastTitle = title; lastArtist = artist; lastAlbum = album; lastCover = (cover == null ? "" : cover);
                String dom = extractDominantHex(cover == null ? "" : cover);   // 2b: album dominant for the broker gradient
                lastDominant = dom == null ? "" : dom; dominantTries = dom == null ? 5 : 0;
                // Pull the owner's composed look from the broker (tier-gated + assets) and
                // merge it over the live now-playing. Only when bound to an account.
                if (!token.isEmpty() || free) refreshLook(title, artist, album, cover == null ? "" : cover);
            }
            log(hide ? "  cover hidden by the jacket filter." : cover != null ? "  cover found." : "  no cover found.");
        });
    }

    private static final String HIDDEN = "(hidden)";
    private volatile boolean resolveFailed = false;
    /** POST title/artist/album to the broker /resolve endpoint; return the cover URL or null. */
    private String resolveCover(String title, String artist, String album) {
        try {
            // HYBRID: fetch iTunes on THIS device's network (fast - ~0.5s on residential
            // internet, vs 5-30s when the broker's Cloudflare server tries to reach the
            // music APIs). Hand the raw results to the broker, which honors owner pins first
            // then runs its verified Apple selection on them. ~1s end to end.
            String apple = fetchItunesResultsJson(title, artist);
            String body;
            if (apple != null) {
                body = "{\"title\":\"" + jsonEsc(title) + "\",\"artist\":\"" + jsonEsc(artist)
                        + "\",\"album\":\"" + jsonEsc(album) + "\",\"filter\":true,\"appleResults\":" + apple + "}";
            } else {
                // iTunes unreachable/empty: let the broker fall back to its own chain.
                body = "{\"title\":\"" + jsonEsc(title) + "\",\"artist\":\"" + jsonEsc(artist)
                        + "\",\"album\":\"" + jsonEsc(album) + "\",\"filter\":true}";
            }
            String json = httpPostJson(BROKER + "/resolve", body, 25000);
            if (json.contains("\"hidden\":true")) return HIDDEN;
            String cover = between(json, "\"cover\":\"", "\"");
            if (cover == null) return null;              // {"cover":null} or absent
            return cover.replace("\\/", "/");
        } catch (Exception e) {
            log("  resolve error: " + e);
            resolveFailed = true;
            return null;
        }
    }

    /** Fetch iTunes Search on the device's own network and return the raw `results` JSON
     *  array (to pass to the broker as appleResults), or null if unreachable/empty. */
    private String fetchItunesResultsJson(String title, String artist) {
        try {
            String term = URLEncoder.encode((artist + " " + title).trim(), "UTF-8");
            String json = httpGet("https://itunes.apple.com/search?term=" + term
                    + "&entity=song&limit=25&country=us", 8000);
            int i = json.indexOf("\"results\":");
            if (i < 0) return null;
            int start = json.indexOf('[', i);
            int end = json.lastIndexOf(']');
            if (start < 0 || end < start) return null;
            String arr = json.substring(start, end + 1);
            if (arr.length() < 3) return null;           // "[]" -> no results, use the broker chain
            return arr;
        } catch (Exception e) {
            return null;
        }
    }

    // ----------------------------------------------------------- Sonos read
    private String sonosTransportState(String ip) throws Exception {
        String r = soap(ip, "GetTransportInfo", "<InstanceID>0</InstanceID>");
        String s = between(r, "<CurrentTransportState>", "</CurrentTransportState>");
        return s != null ? s : "?";
    }

    /** {title, artist, album, diag}. Throws if the Sonos SOAP call itself fails. */
    private String[] sonosNowPlaying(String ip) throws Exception {
        String resp = soap(ip, "GetPositionInfo", "<InstanceID>0</InstanceID>");
        String meta = between(resp, "<TrackMetaData>", "</TrackMetaData>");
        String metaU = (meta == null) ? "" : unescapeXml(meta);
        String title = "", artist = "", album = "", stream = "";
        if (!metaU.isEmpty()) {
            title = orEmpty(between(metaU, "<dc:title>", "</dc:title>")).trim();
            artist = orEmpty(between(metaU, "<dc:creator>", "</dc:creator>")).trim();
            if (artist.isEmpty()) artist = orEmpty(between(metaU, "<upnp:artist>", "</upnp:artist>")).trim();
            album = orEmpty(between(metaU, "<upnp:album>", "</upnp:album>")).trim();
            stream = orEmpty(between(metaU, "<r:streamContent>", "</r:streamContent>")).trim();
        }
        if (title.isEmpty() && !stream.isEmpty()) {   // radio / line-in: "Artist - Title"
            int dash = stream.indexOf(" - ");
            if (dash > 0) { artist = stream.substring(0, dash).trim(); title = stream.substring(dash + 3).trim(); }
            else title = stream;
        }
        String diag = "posInfo: metaPresent=" + (meta != null) + " stream='" + clip(stream, 48) + "'";
        if (title.isEmpty() && artist.isEmpty()) {     // fallback: GetMediaInfo
            try {
                String m = soap(ip, "GetMediaInfo", "<InstanceID>0</InstanceID>");
                String curi = orEmpty(between(m, "<CurrentURI>", "</CurrentURI>"));
                String cmeta = between(m, "<CurrentURIMetaData>", "</CurrentURIMetaData>");
                if (cmeta != null) {
                    String t = orEmpty(between(unescapeXml(cmeta), "<dc:title>", "</dc:title>")).trim();
                    if (!t.isEmpty()) title = t;
                }
                diag += " | mediaInfo: curURI='" + clip(curi, 60) + "'";
            } catch (Exception ignore) { /* keep the posInfo diag */ }
        }
        // Sonos DIDL metadata is DOUBLE XML-escaped: the SOAP body escapes the whole
        // DIDL once (undone by the unescapeXml(meta) above -> real tags), but the text
        // INSIDE <dc:title> etc. is still entity-escaped (e.g. Stayin&apos; Alive). A
        // second decode turns those into real characters, which fixes BOTH the on-screen
        // text AND the /resolve query (a garbled title never matches a cover).
        title = unescapeXml(title);
        artist = unescapeXml(artist);
        album = unescapeXml(album);
        // Normalize SiriusXM's blob AT THE SOURCE so the fast device-iTunes cover lookup and the
        // broker artist-image lookup both get the real title/artist (not "TYPE=SNG|..."). (GDe 2027-01-01)
        String[] _sx = parseSiriusXm(title);
        if (_sx != null) { title = _sx[0]; if (!_sx[1].isEmpty()) artist = _sx[1]; if (!_sx[2].isEmpty()) album = _sx[2]; }
        // PC parity: the Sonos speaker serves its OWN cover (SiriusXM / radio / line-in
        // included) via upnp:albumArtURI. Read + absolutize it so onTrack can fall back to
        // it when the broker title lookup misses -- exactly what the PC's resolve_source_art
        // does (CDN by title first, the speaker's own art when that finds nothing).
        String artUri = "";
        if (!metaU.isEmpty()) {
            artUri = unescapeXml(orEmpty(between(metaU, "<upnp:albumArtURI>", "</upnp:albumArtURI>")).trim());
            if (!artUri.isEmpty() && artUri.startsWith("/")) artUri = "http://" + ip + ":1400" + artUri;
        }
        // 2c: playback position/duration come from the SAME GetPositionInfo response.
        lastPosMs = hmsToMs(between(resp, "<RelTime>", "</RelTime>"));
        lastDurMs = hmsToMs(between(resp, "<TrackDuration>", "</TrackDuration>"));
        lastPosWall = System.currentTimeMillis();
        return new String[]{title, artist, album, diag, artUri};
    }

    private String soap(String ip, String action, String innerArgs) throws Exception {
        String body =
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:" + action + " xmlns:u=\"" + AVT + "\">" + innerArgs +
                "</u:" + action + "></s:Body></s:Envelope>";
        return httpPost("http://" + ip + ":1400/MediaRenderer/AVTransport/Control",
                body, AVT + "#" + action, 2500);
    }

    // ------------------------------------------------------------- HTTP util
    /** Prime the composed look once we're bound, so the idle fallback slideshow is available
     *  BEFORE the first song plays (PC parity: the PC always has a composed payload). Runs on
     *  resolveExec after the display server + token exist; refreshLook("" ,...) carries empty
     *  now-playing, and the broker fills slideshow/branding from the owner's tier + defaults. */
    private void primeLook() {
        if ((token.isEmpty() && !free) || server == null) return;
        try { resolveExec.execute(() -> refreshLook("", "", "", "")); } catch (RuntimeException closed) { }
    }

    /** Ask the broker to COMPOSE the full render look for this now-playing (tier-gated,
     *  owner assets), then hand it to the display server. Per-song, but cheap (the broker
     *  composer makes no external calls). Failure leaves the last look (or minimal) in place. */
    private int artistRetries = 0;
    /** True when this song is no longer the one on screen. An empty lastPushedKey means "nothing
     *  pushed yet", which must still allow settings changes to apply. */
    private boolean isStaleTrack(String title, String artist) {
        if (title.isEmpty() && artist.isEmpty()) return false;
        String cur = lastPushedKey;
        return !cur.isEmpty() && !(title + "\u0001" + artist).equals(cur);
    }
    private void refreshLook(String title, String artist, String album, String cover) {
        try {
            // No wrong artist: if the track moved on since this (possibly re-scheduled) call was
            // queued, drop it so a slow artist-image lookup can't paint the previous song's art. (GDe 2027-01-01)
            if (isStaleTrack(title, artist)) return;
            String payload = postLocalState(title, artist, album, cover);
            if (isStaleTrack(title, artist)) return;   // the song changed while the broker was answering
            if (payload != null) {
                if (server != null) server.setComposed(payload, artist);
                if (server != null && !free) { String c = lastSettingsCode; server.setSettingsQr(c.isEmpty() ? "" : (BROKER + "/qr?s=" + c), c.isEmpty() ? "" : (BROKER + "/standalone/settings?s=" + c)); }
                updateAutoOrder(payload);
                keepLook(payload);
                // Artist-image cold miss: an artist mode is selected but Fanart/MusicBrainz was
                // still warming server-side, so no images came back this pass. Re-check shortly
                // (bounded) so the image lands in ~a second once the broker cache warms, instead
                // of waiting out the cold lookup across look ticks. Reset on success / new track.
                try {
                    boolean artMode = payload.contains("\"art_mode\":\"artist\"") || payload.contains("\"art_mode\":\"rotate\"") || payload.contains("\"art_mode\":\"spotlight\"");
                    boolean hasImgs = payload.contains("\"artist_image_urls\":[\"");
                    boolean pending = payload.contains("\"artist_images_pending\":true");   // broker still looking up Fanart
                    if (artMode && !hasImgs && pending) {
                        // Still in flight: re-check so the image lands ~a second after the cache warms,
                        // instead of waiting out the cold lookup across look ticks.
                        if (artistRetries < 4 && poller != null && !poller.isShutdown()) {
                            artistRetries++;
                            final String ft=title, fa=artist, fal=album, fcv=cover;
                            poller.schedule(() -> resolveExec.execute(() -> refreshLook(ft, fa, fal, fcv)), 1500, TimeUnit.MILLISECONDS);
                        }
                    } else {
                        // Have images, or the artist is CONFIRMED to have none -> stop re-checking
                        // (the engine shows the jacket for a confirmed-none artist).
                        artistRetries = 0;
                    }
                } catch (Exception _are) {}
            }
        } catch (Exception e) {
            if (e instanceof HttpErr && ((HttpErr) e).code == 401 && e.getMessage().contains("unpaired")) { wasUnlinked(); return; }
            log("  look compose error: " + e);
        }
    }

    /** Update the auto source-priority order from the broker-composed payload's top-level
     *  "auto_source_order":["soundtrack","sonos",...] array. Leaves the current order on any parse miss. */
    private void updateAutoOrder(String payload) {
        try {
            int k = payload.indexOf("\"auto_source_order\"");
            if (k < 0) return;
            int a = payload.indexOf('[', k); int b = (a < 0) ? -1 : payload.indexOf(']', a);
            if (a < 0 || b < 0) return;
            java.util.List<String> out = new java.util.ArrayList<>();
            for (String tok : payload.substring(a + 1, b).split(",")) {
                String s = tok.trim();
                if (s.length() >= 2 && s.charAt(0) == '"' && s.charAt(s.length() - 1) == '"') s = s.substring(1, s.length() - 1);
                s = s.trim();
                if (!s.isEmpty()) out.add(s);
            }
            if (!out.isEmpty()) autoSourceOrder = out.toArray(new String[0]);
        } catch (Exception e) { /* keep current order */ }
        // now_playing_source: "auto" | "sonos" | "bluos" (PC parity source lock).
        try {
            int k = payload.indexOf("\"now_playing_source\"");
            if (k >= 0) {
                int colon = payload.indexOf(':', k);
                int q1 = (colon < 0) ? -1 : payload.indexOf('"', colon + 1);
                int q2 = (q1 < 0) ? -1 : payload.indexOf('"', q1 + 1);
                if (q1 >= 0 && q2 > q1) { String v = payload.substring(q1 + 1, q2).trim(); if (!v.isEmpty()) nowPlayingSource = v; }
            }
        } catch (Exception e) { /* keep current */ }
    }

    /** POST now-playing to the broker /display/local-state; return the composed payload
     *  object (JSON) or null. */
    private String postLocalState(String title, String artist, String album, String cover) throws Exception {
        String who = token.isEmpty() ? "\"free\":true" : "\"token\":\"" + jsonEsc(token) + "\"";
        String body = "{" + who + ",\"screen\":{\"w\":" + screenW + ",\"h\":" + screenH + "},\"now_playing\":{"
                + "\"title\":\"" + jsonEsc(title) + "\","
                + "\"artist\":\"" + jsonEsc(artist) + "\","
                + "\"album\":\"" + jsonEsc(album) + "\","
                + "\"art_url\":\"" + jsonEsc(cover) + "\","
                + "\"dominant\":\"" + jsonEsc(lastDominant) + "\","
                + "\"position_ms\":" + lastPosMs + ",\"duration_ms\":" + lastDurMs + ",\"pos_wall_ms\":" + lastPosWall + ","
                + "\"source\":\"standalone\",\"is_spotify\":false}"
                + ",\"sonos_zones\":" + lastZonesJson
                + ",\"sonos_zone_prompt\":" + zonePrompt
                + ",\"sonos_current\":\"" + jsonEsc(autoActiveIp == null ? "" : autoActiveIp) + "\"}";
        String res = httpPostJson(BROKER + "/display/local-state", body, 12000);
        // A control surface (phone remote / portal) may have answered the zone prompt; the broker
        // returns the choice here. autoTick applies it on its next pass.
        String cmd = between(res, "\"zone_cmd\":\"", "\"");
        if ("__rescan__".equals(cmd)) searchNow();
        else if (cmd != null && !cmd.isEmpty()) pendingZoneTarget = cmd;
        unlinked = 0;
        checkEngine(between(res, "\"engine\":\"", "\""));
        String scode = between(res, "\"settings_code\":\"", "\"");
        lastSettingsCode = (scode == null ? "" : scode);   // empty for non-Pro -> no QR shown
        return extractJsonObject(res, "\"payload\":");
    }

    /** Extract the brace-balanced JSON object following `afterKey` in `s` (quote/escape
     *  aware), e.g. the payload object in {"ok":true,"payload":{...}}. Null if absent. */
    private static String extractJsonObject(String s, String afterKey) {
        if (s == null) return null;
        int k = s.indexOf(afterKey);
        if (k < 0) return null;
        int i = s.indexOf('{', k + afterKey.length());
        if (i < 0) return null;
        int depth = 0; boolean inStr = false, esc = false;
        for (int j = i; j < s.length(); j++) {
            char ch = s.charAt(j);
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
            } else {
                if (ch == '"') inStr = true;
                else if (ch == '{') depth++;
                else if (ch == '}') { depth--; if (depth == 0) return s.substring(i, j + 1); }
            }
        }
        return null;
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static class HttpErr extends java.io.IOException { final int code; HttpErr(int c, String why) { super(c + " " + why); code = c; } }

    private String httpPostJson(String url, String jsonBody, int timeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = c.getOutputStream()) {
            os.write(jsonBody.getBytes("UTF-8"));
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            String why = "";
            try (InputStream er = c.getErrorStream()) { if (er != null) why = clip(new String(readAll(er), "UTF-8"), 200); } catch (Exception ignored) { }
            c.disconnect();
            throw new HttpErr(code, why);
        }
        try (InputStream in = c.getInputStream()) {
            return new String(readAll(in), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private static String jsonEsc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (ch < 0x20) b.append(String.format("\\u%04x", (int) ch));
                    else b.append(ch);
            }
        }
        return b.toString();
    }

    private String httpGet(String url, int timeout) throws Exception {
        return new String(httpGetBytes(url, timeout), "UTF-8");
    }

    private byte[] httpGetBytes(String url, int timeout) throws Exception {
        for (int hop = 0; ; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(Math.min(timeout, 5000));
            c.setReadTimeout(timeout);
            c.setRequestMethod("GET");
            try {
                int code = c.getResponseCode();   // Android does not follow a redirect between https and http by itself; some cover sites use one
                String to = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && to != null && hop < 5) { url = new URL(new URL(url), to).toString(); continue; }
                try (InputStream in = c.getInputStream()) { return readAll(in); }
            } finally {
                c.disconnect();
            }
        }
    }

    private String httpPost(String url, String body, String soapAction, int timeout) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        c.setRequestProperty("SOAPACTION", "\"" + soapAction + "\"");
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.getBytes("UTF-8"));
        }
        try (InputStream in = c.getInputStream()) {
            return new String(readAll(in), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

    // ------------------------------------------------------------ text util
    private static String between(String s, String a, String b) {
        if (s == null) return null;
        int i = s.indexOf(a);
        if (i < 0) return null;
        i += a.length();
        int j = s.indexOf(b, i);
        if (j < 0) return null;
        return s.substring(i, j);
    }

    private static String orEmpty(String s) { return s == null ? "" : s; }

    /** SiriusXM over Sonos/BluOS crams its whole now-playing into ONE field, e.g.
     *  "BR P|TYPE=SNG|TITLE Think I'm In Love|ARTIST Eddie Money|ALBUM No Control".
     *  Parse the real fields out AT THE SOURCE so the fast device-iTunes cover lookup AND the
     *  broker artist-image lookup both get the clean title/artist, not the blob. Mirrors
     *  _sjParseSiriusXm in the display engine. Returns {title,artist,album} or null. (GDe 2027-01-01) */
    private static String[] parseSiriusXm(String raw) {
        if (raw == null || raw.indexOf("TYPE=") < 0 || raw.indexOf('|') < 0) return null;
        String t = "", a = "", al = ""; boolean found = false;
        for (String seg : raw.split("\\|")) {
            String s = seg.trim();
            if (s.equals("TITLE") || s.startsWith("TITLE ")) { t = s.length() > 5 ? s.substring(5).trim() : ""; found = true; }
            else if (s.equals("ARTIST") || s.startsWith("ARTIST ")) { a = s.length() > 6 ? s.substring(6).trim() : ""; found = true; }
            else if (s.equals("ALBUM") || s.startsWith("ALBUM ")) { al = s.length() > 5 ? s.substring(5).trim() : ""; found = true; }
        }
        return found ? new String[]{t, a, al} : null;
    }

    private static String clip(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "..." : s;
    }

    private static String unescapeXml(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&#39;", "'").replace("&#x27;", "'").replace("&#X27;", "'")
                .replace("&#34;", "\"").replace("&#x22;", "\"")
                .replace("&amp;", "&");   // &amp; LAST so &amp;apos; -> &apos; (then a 2nd pass decodes it)
    }

    // -------------------------------------------------------- multicast lock
    private void acquireMulticast() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            if (wifi != null && multicastLock == null) {
                multicastLock = wifi.createMulticastLock("sj-ssdp");
                multicastLock.setReferenceCounted(false);
            }
            if (multicastLock != null) multicastLock.acquire();
        } catch (Exception e) {
            log("Multicast lock failed: " + e);
        }
    }

    private void releaseMulticast() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {}
    }
}
