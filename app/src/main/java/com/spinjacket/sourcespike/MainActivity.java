package com.spinjacket.sourcespike;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
 * SpinJacket standalone source spike -> standalone DISPLAY (tasks #231 + #232).
 *
 * Proves a Fire OS / Android device can, with NO PC, find a Sonos/BluOS player on
 * the LAN, read what is playing, resolve the cover on the BROKER (/resolve), and
 * render the real SpinJacket jacket full-screen.
 *
 * HOW: the device embeds a tiny localhost HTTP server (DisplayServer) that serves
 * the real /tv display engine (local_display.html, unchanged) at /localtv and feeds
 * it now-playing state at /localtv/state - exactly the contract the PC app's Flask
 * server uses. A WebView loads http://127.0.0.1:<port>/localtv; the LAN read loop
 * pushes title/artist + the broker-resolved cover into the server; the web engine
 * draws it. No PC anywhere.
 *
 * Read loop: once a speaker answers, its protocol (Sonos / BluOS) is remembered,
 * so a momentary timeout is treated as a RETRYABLE hiccup (keep the last track on
 * screen) rather than "not a speaker". Only a genuinely unreachable IP, or a long
 * run of failures, is reported. Press Back to return to the speaker list.
 */
public class MainActivity extends Activity {

    private FrameLayout root;
    private TextView logView;
    private ScrollView rootScroll;
    private ImageView coverView;
    private EditText ipField;
    private LinearLayout speakerList;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private ScheduledExecutorService poller;
    private ScheduledFuture<?> pollTask;
    private WifiManager.MulticastLock multicastLock;

    // BluOS discovers over mDNS/Bonjour (_musc._tcp), NOT the Sonos SSDP above.
    private NsdManager nsd;
    private NsdManager.DiscoveryListener bluosListener;
    private final java.util.ArrayDeque<NsdServiceInfo> resolveQueue = new java.util.ArrayDeque<>();
    private boolean resolving = false;
    private static final String BLUOS_SERVICE = "_musc._tcp.";

    private WebView web;
    private DisplayServer server;
    private volatile boolean displaying = false;

    // The broker that resolves cover art (same endpoint the standalone stick uses).
    private static final String BROKER = "https://connect.spinjacket.com";

    // Owner account binding (reuses the display pairing flow): token -> license ->
    // tier + the owner's R2 assets. Persisted so pairing happens once.
    private SharedPreferences prefs;
    private volatile String token = "";
    private volatile String deviceId = "";
    private View pairView;                        // on-screen pairing-code overlay
    private volatile boolean pairing = false;
    private static final int PAIR_CODE_ID = 0x5C0DE;   // programmatic view id for the code label

    private volatile String currentIp = null;
    private volatile String proto = null;     // "sonos" | "bluos" | null (unknown yet)
    private volatile String lastTrackKey = "";
    private volatile String lastPushedKey = "";   // last track actually DELIVERED to the display (self-heal)
    private volatile String lastTitle = "", lastArtist = "", lastAlbum = "", lastCover = "";   // for the live look-refresh
    // 2b/2c: album dominant color (for the broker gradient) + playback position/duration + the
    // device wall-clock at the position read (so the engine can interpolate synced lyrics).
    private volatile String lastDominant = "";
    private volatile String lastSettingsCode = "";   // per-screen settings code from the broker (QR control; Pro only)
    private volatile long lastPosMs = 0, lastDurMs = 0, lastPosWall = 0;
    // Playback position captured PER zone during the probe loop (ip -> {posMs,durMs,posWall}). probe()
    // sets the shared lastPos* as a side effect for whichever zone it just read, so with several zones
    // the last one probed (often idle, RelTime 0) would win and freeze synced lyrics at line 1. feed()
    // applies the ACTIVE zone's captured position so the stick always reports the followed zone's.
    private final Map<String, long[]> zonePos = new java.util.concurrent.ConcurrentHashMap<>();
    private final ExecutorService resolveExec = Executors.newSingleThreadExecutor();

    // AUTO source: follow whichever discovered zone is playing (like the PC app's auto_source).
    private volatile boolean autoMode = false;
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
    private int consecFail = 0;
    private final Map<String, String> roomNames = new LinkedHashMap<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        root = findViewById(R.id.root);
        logView = findViewById(R.id.log);
        rootScroll = findViewById(R.id.rootScroll);
        coverView = findViewById(R.id.cover);
        ipField = findViewById(R.id.ipField);
        speakerList = findViewById(R.id.speakerList);
        logView.setMovementMethod(new ScrollingMovementMethod());

        Button btnDiscover = findViewById(R.id.btnDiscover);
        Button btnStop = findViewById(R.id.btnStop);
        Button btnCopy = findViewById(R.id.btnCopy);
        Button btnReadIp = findViewById(R.id.btnReadIp);

        btnDiscover.setOnClickListener(v -> io.execute(this::discoverAll));
        btnStop.setOnClickListener(v -> { stopPolling(); log("Stopped."); });
        btnCopy.setOnClickListener(v -> copyLog());
        btnReadIp.setOnClickListener(v -> {
            String ip = ipField.getText().toString().trim();
            if (ip.isEmpty()) { log("Type a speaker IP first."); return; }
            readSpeaker(ip, roomNames.containsKey(ip) ? roomNames.get(ip) : ip);
        });

        prefs = getSharedPreferences("spinjacket", MODE_PRIVATE);
        token = nz(prefs.getString("sj_token", ""));
        deviceId = nz(prefs.getString("sj_device_id", ""));

        btnDiscover.requestFocus();
        log("Ready. Put this device on the SAME Wi-Fi as the speaker.");
        log("Tap 'Discover' (finds Sonos via SSDP + BluOS via mDNS), then tap the speaker that's playing.");

        startDisplayServer();

        if (token.isEmpty()) {
            startPairing();                 // bind this display to the owner's account
        } else {
            log("Account linked (this display is claimed).");
        }
    }

    /** Load the /tv engine from assets and start the localhost server that feeds it. */
    private void startDisplayServer() {
        io.execute(() -> {
            try {
                String html;
                try (InputStream is = getAssets().open("local_display.html")) {
                    html = new String(readAll(is), "UTF-8");
                }
                server = new DisplayServer(html, this::log);
                server.setZoneAnswerListener(t -> pendingZoneTarget = t);
                server.start();
                server.setBrokerAuth(BROKER, token);   // may be "" until pairing completes
                primeLook();   // PC parity: fetch the composed look now so the idle fallback slideshow shows before the first song
            } catch (Exception e) {
                log("Display server failed to start: " + e);
            }
        });
    }

    // ---------------------------------------------------- owner account binding
    /** Reuse the display pairing flow: ask the broker for a code, show it, and poll
     *  until the owner claims it in the portal. On success persist the token and wire
     *  it into the display server (tier + the owner's R2 assets then apply). */
    private void startPairing() {
        if (pairing) return;
        pairing = true;
        io.execute(() -> {
            try {
                String res = httpPostJson(BROKER + "/display/pair", "{}", 15000);
                String did = between(res, "\"device_id\":\"", "\"");
                String code = between(res, "\"code\":\"", "\"");
                if (did == null || code == null) { log("Pairing: broker did not return a code."); pairing = false; return; }
                deviceId = did;
                prefs.edit().putString("sj_device_id", deviceId).apply();
                log("Pairing code: " + code + "  (claim it in your Spinjacket portal)");
                final String fcode = code;
                ui.post(() -> showPairView(fcode));
                long deadline = System.currentTimeMillis() + 15 * 60 * 1000L;   // broker code TTL
                while (pairing && System.currentTimeMillis() < deadline) {
                    try { Thread.sleep(3000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                    String st = httpGet(BROKER + "/display/pair-status?device_id=" + URLEncoder.encode(deviceId, "UTF-8"), 10000);
                    if (st != null && st.contains("\"paired\":true")) {
                        String tok = between(st, "\"token\":\"", "\"");
                        if (tok != null && !tok.isEmpty()) {
                            token = tok;
                            prefs.edit().putString("sj_token", token).apply();
                            if (server != null) server.setBrokerAuth(BROKER, token);
                            primeLook();   // PC parity: prime the composed look so idle fallback shows before the first song
                            log("Account linked. This display is now claimed.");
                            ui.post(this::hidePairView);
                            break;
                        }
                    }
                }
            } catch (Exception e) {
                log("Pairing error: " + e);
            } finally {
                pairing = false;
            }
        });
    }

    /** Full-screen overlay showing the pairing code + how to claim it. 'Skip' proceeds
     *  unbound (basic display: no owner branding/tier, minimal look). */
    private void showPairView(String code) {
        if (pairView == null) {
            LinearLayout v = new LinearLayout(this);
            v.setOrientation(LinearLayout.VERTICAL);
            v.setGravity(Gravity.CENTER);
            v.setBackgroundColor(0xFF0b0b12);
            v.setPadding(48, 48, 48, 48);

            TextView t1 = new TextView(this);
            t1.setText("Link this display to your Spinjacket account");
            t1.setTextColor(0xFFFFFFFF);
            t1.setTextSize(22);
            t1.setGravity(Gravity.CENTER);

            TextView tCode = new TextView(this);
            tCode.setId(PAIR_CODE_ID);
            tCode.setText(code);
            tCode.setTextColor(0xFF00E5FF);
            tCode.setTextSize(64);
            tCode.setGravity(Gravity.CENTER);
            tCode.setPadding(0, 32, 0, 32);

            TextView t2 = new TextView(this);
            t2.setText("In your Spinjacket owner portal, open Displays, choose Add a screen, and enter this code.");
            t2.setTextColor(0xFFBBBBBB);
            t2.setTextSize(16);
            t2.setGravity(Gravity.CENTER);

            Button skip = new Button(this);
            skip.setText("Skip for now (basic display)");
            skip.setOnClickListener(x -> { pairing = false; hidePairView(); log("Skipped account link (basic display)."); });

            v.addView(t1);
            v.addView(tCode);
            v.addView(t2);
            v.addView(skip);
            pairView = v;
            root.addView(pairView, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        } else {
            TextView tCode = pairView.findViewById(PAIR_CODE_ID);
            if (tCode != null) tCode.setText(code);
            pairView.setVisibility(View.VISIBLE);
        }
        pairView.bringToFront();
    }

    private void hidePairView() {
        if (pairView != null) pairView.setVisibility(View.GONE);
    }

    /** Layer the full-screen web display OVER the picker. No Activity recreate, so the
     *  display server AND the on-screen log survive switching speakers. */
    private void showDisplay() {
        if (server == null || server.getPort() < 0) {
            log("Display server not ready yet; try again in a second.");
            return;
        }
        ui.post(() -> {
            if (web == null) {
                web = new WebView(this);
                WebSettings s = web.getSettings();
                s.setJavaScriptEnabled(true);
                s.setDomStorageEnabled(true);
                s.setMediaPlaybackRequiresUserGesture(false);
                web.setWebViewClient(new WebViewClient());
                web.setBackgroundColor(0xFF000000);
                // Fire TV: the WebView must be focusable + hold focus, or D-pad key events never
                // reach the page (so the zone-prompt chooser can't be navigated with the remote).
                web.setFocusable(true);
                web.setFocusableInTouchMode(true);
                // Bridge so the engine can tell us when its speaker picker/prompt is open. We forward
                // D-pad keys to the page in dispatchKeyEvent (below) because a Fire TV WebView does not
                // reliably take D-pad focus, so relying on the page's own key listener alone is not enough.
                web.addJavascriptInterface(new SJHost(), "SJHost");
                root.addView(web, new FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            }
            rootScroll.setVisibility(View.GONE);
            web.setVisibility(View.VISIBLE);
            web.bringToFront();
            web.requestFocus();   // give the Fire TV remote's D-pad to the page
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            hideSystemUi();
            displaying = true;
            web.loadUrl("http://127.0.0.1:" + server.getPort() + "/localtv");
            log("Showing full-screen display. Press Back to return to the speaker list.");
        });
    }

    /** JS bridge: the engine calls SJHost.onMenuState(open) when its speaker picker/prompt shows or hides. */
    private class SJHost {
        @JavascriptInterface
        public void onMenuState(boolean open) { menuOpen = open; }
    }

    /**
     * Fire TV remote support. A Fire TV WebView does not reliably hold D-pad focus, so the page's own
     * keydown listener often never fires. We intercept the remote here and forward the raw Android
     * keycode into the engine (window.__sjKey), which opens / navigates / selects the speaker picker.
     * SELECT on the idle display opens the picker; while it is open we consume nav keys so the remote
     * drives the list; BACK closes the picker when open and otherwise falls through to the normal exit.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (web != null && displaying && event.getAction() == KeyEvent.ACTION_DOWN) {
            int kc = event.getKeyCode();
            switch (kc) {
                case KeyEvent.KEYCODE_DPAD_UP:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                case KeyEvent.KEYCODE_DPAD_LEFT:
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_BUTTON_A: {
                    final int code = kc;
                    ui.post(() -> { if (web != null) web.evaluateJavascript(
                            "window.__sjKey&&window.__sjKey(" + code + ")", null); });
                    // Always forward (harmless when the picker is closed), but consume only while it is
                    // open, so SELECT/arrows keep their normal behavior on the idle display and the exit
                    // dialog is not hijacked.
                    return menuOpen;
                }
                case KeyEvent.KEYCODE_MENU: {
                    // MENU opens the on-demand speaker picker (pick any speaker, even idle ones).
                    ui.post(() -> { if (web != null) web.evaluateJavascript(
                            "window.__sjKey&&window.__sjKey(" + KeyEvent.KEYCODE_MENU + ")", null); });
                    return true;
                }
                case KeyEvent.KEYCODE_BACK:
                    if (menuOpen) {
                        ui.post(() -> { if (web != null) web.evaluateJavascript(
                                "window.__sjKey&&window.__sjKey(" + KeyEvent.KEYCODE_BACK + ")", null); });
                        return true;   // close the picker; don't exit the display
                    }
                    break;             // nothing open -> normal Back (return to speaker list)
            }
        }
        return super.dispatchKeyEvent(event);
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

    @Override
    public void onBackPressed() {
        if (displaying) {
            displaying = false;
            stopPolling();
            ui.post(() -> {
                if (web != null) web.setVisibility(View.GONE);
                rootScroll.setVisibility(View.VISIBLE);
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
            log("Stopped reading. Back to the speaker list.");
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        stopBluosDiscovery();
        if (server != null) { server.stop(); server = null; }
        io.shutdownNow();
        resolveExec.shutdownNow();
        releaseMulticast();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- logging
    private void log(final String msg) {
        final String line = "[" + clock.format(new Date()) + "] " + msg + "\n";
        ui.post(() -> {
            logView.append(line);
            rootScroll.post(() -> rootScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    private void copyLog() {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("spike-log", logView.getText().toString()));
            Toast.makeText(this, "Log copied to clipboard", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            log("Copy failed: " + e);
        }
    }

    // ------------------------------------------------------------- discovery
    /** Kick BOTH discovery paths: BluOS over mDNS (async) + Sonos over SSDP (blocking ~3s). */
    private void discoverAll() {
        synchronized (roomNames) { roomNames.clear(); }
        protoByIp.clear();
        ui.post(() -> speakerList.removeAllViews());
        acquireMulticast();                 // held for the whole window (SSDP + mDNS)
        startBluosDiscovery();              // BluOS via mDNS (_musc._tcp), async
        discoverSonosScan();                // Sonos via SSDP, blocks ~3s
        startAuto();                        // auto-follow whichever zone is playing (manual tap locks to one)
        ui.postDelayed(() -> {
            stopBluosDiscovery();
            releaseMulticast();
            synchronized (roomNames) {
                if (roomNames.isEmpty())
                    log("No players found. Type the speaker IP + 'Read IP' to test a known device.");
            }
        }, 12000);                          // keep mDNS listening a few more seconds, then close the window
    }

    /** Add a discovered speaker once (thread-safe: SSDP runs on one thread, mDNS callbacks on another). */
    private void addSpeaker(String ip, String name, String kind) {
        synchronized (roomNames) {
            if (roomNames.containsKey(ip)) return;
            roomNames.put(ip, name);
        }
        protoByIp.put(ip, kind.toLowerCase(Locale.US).contains("blu") ? "bluos" : "sonos");
        log("  found (" + kind + "): " + name + "  (" + ip + ")");
        addSpeakerButton(ip, name);
    }

    private void discoverSonosScan() {
        log("Sonos: SSDP scan (3s) ...");
        try {
            DatagramSocket sock = new DatagramSocket();
            sock.setReuseAddress(true);
            sock.setSoTimeout(800);
            sock.setBroadcast(true);
            InetAddress group = InetAddress.getByName("239.255.255.250");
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
                        if (!roomNames.containsKey(ip)) {
                            String room = sonosRoomName(ip);
                            addSpeaker(ip, room, "Sonos");
                        }
                    }
                } catch (java.net.SocketTimeoutException ste) { /* keep waiting */ }
            }
            sock.close();
        } catch (Exception e) {
            log("Sonos SSDP error: " + e);
        }
        log("Sonos scan done. TAP the speaker that's playing. (BluOS still listening a few more seconds.)");
    }

    // ---------------------------------------------------- BluOS mDNS discovery
    private void startBluosDiscovery() {
        try {
            if (nsd == null) nsd = (NsdManager) getSystemService(NSD_SERVICE);
            stopBluosDiscovery();
            bluosListener = new NsdManager.DiscoveryListener() {
                public void onDiscoveryStarted(String t) { log("BluOS: mDNS scan (_musc._tcp) ..."); }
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

    private void addSpeakerButton(final String ip, final String room) {
        ui.post(() -> {
            Button b = new Button(this);
            b.setText("\u25B6  " + room + "   (" + ip + ")");
            b.setAllCaps(false);
            b.setOnClickListener(v -> readSpeaker(ip, room));
            speakerList.addView(b, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        });
    }

    private String sonosRoomName(String ip) {
        try {
            String xml = httpGet("http://" + ip + ":1400/xml/device_description.xml", 3000);
            String name = between(xml, "<roomName>", "</roomName>");
            return name != null ? name : "(unknown)";
        } catch (Exception e) {
            return "(unknown)";
        }
    }

    // --------------------------------------------------------------- polling
    private void readSpeaker(String ip, String room) {
        autoMode = false;   // manual pick LOCKS to this one zone (overrides auto-follow)
        currentIp = ip;
        proto = null;
        consecFail = 0;
        lastTrackKey = "";
        lastPushedKey = "";
        if (server != null) server.update("", "", "", "");   // clear to the logo until the new speaker's song loads
        log("Reading " + room + " (" + ip + ") every 4s ...");
        startPolling();
        showDisplay();   // layer the full-screen jacket over the picker; the read loop feeds it
    }

    /** Begin auto-follow: show the display and let the poller track whichever zone is playing. */
    private void startAuto() {
        autoMode = true;
        autoActiveIp = null;
        currentIp = null;
        lastTrackKey = "";
        lastPushedKey = "";
        if (server != null) server.update("", "", "", "");
        log("Auto mode: following whichever Sonos/BluOS zone is playing. Tap a speaker to lock to one.");
        startPolling();
        showDisplay();
    }

    /** One poll tick: auto-follow the active zone, or (after a manual pick) read the locked one. */
    private void tick() {
        if (autoMode) autoTick();
        else readNowPlaying();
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
            String[] p = probe(ip);
            if (p == null) { String pr0 = protoByIp.get(ip); allZones.add(new String[]{ip, "0", "", "", pr0 == null ? "" : pr0}); continue; }
            zonePos.put(ip, new long[]{lastPosMs, lastDurMs, lastPosWall});   // probe() just set these for THIS ip
            boolean isPl = isPlaying(p[0], p[1]) && !(p[2].isEmpty() && p[3].isEmpty());
            allZones.add(new String[]{ip, isPl ? "1" : "0", p[2], p[3], p[0]});   // p[0] = proto ("sonos"/"bluos")
            if (locked && !nps.equals(p[0])) continue;   // source locked to a specific type (PC parity)
            if (isPl) {
                playing.add(new String[]{ip, p[2], p[3], p[4], p[0]});
                if (ip.equals(autoActiveIp)) curP = p;
            }
        }
        lastAllZones = allZones;

        // 2. Nothing playing anywhere -> idle.
        if (playing.isEmpty()) {
            if (autoActiveIp != null) { autoActiveIp = null; autoIdleSince = 0; log("Auto: nothing playing; waiting..."); }
            zonePrompt = false; zonePromptSig = "";
            publishZones(playing);
            if (server != null) server.update("", "", "", "");
            return;
        }

        // 2b. Explicit user choice (prompt answer): follow that zone regardless of priority, so a
        //     higher-priority room can't override what the owner picked. Released only when the chosen
        //     zone stops (after grace) or the owner answers the prompt again. (PC _auto_sonos_ip)
        if (userChosenIp != null) {
            String[] ucp = null;
            for (String[] e : playing) if (e[0].equals(userChosenIp)) { ucp = e; break; }
            if (ucp != null) {
                if (!userChosenIp.equals(autoActiveIp)) { autoActiveIp = userChosenIp; lastTrackKey = ""; lastPushedKey = ""; }
                autoIdleSince = 0;
                feed(userChosenIp, new String[]{ucp[4], "PLAYING", ucp[1], ucp[2], ucp[3]});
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
            if (e[0].equals(ip)) { feed(ip, new String[]{e[4], "PLAYING", e[1], e[2], e[3]}); break; }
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
            String xml = httpGet("http://" + ip + ":11000/Status", 3500);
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

    private void startPolling() {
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
        if (token.isEmpty() || server == null) return;
        final String t = lastTitle, a = lastArtist, al = lastAlbum, cv = lastCover;
        resolveExec.execute(() -> refreshLook(t, a, al, cv));
    }

    private void stopPolling() {
        if (pollTask != null) { pollTask.cancel(true); pollTask = null; }
        if (poller != null) { poller.shutdownNow(); poller = null; }
    }

    private String roomFor(String ip) {
        String r = roomNames.get(ip);
        return r != null ? r : ip;
    }

    private void readNowPlaying() {
        String ip = currentIp;
        if (ip == null) return;

        String[] np = null;
        String state = "?";

        // Sonos path (either unknown-and-trying, or already confirmed Sonos).
        if (proto == null || proto.equals("sonos")) {
            try {
                state = sonosTransportState(ip);
                np = sonosNowPlaying(ip);
                proto = "sonos";
            } catch (Exception se) {
                if ("sonos".equals(proto)) { transientFail(ip, se); return; }
                // else: unknown -> fall through and try BluOS
            }
        }

        // BluOS path (either unknown-and-trying, or already confirmed BluOS).
        if (np == null && (proto == null || proto.equals("bluos"))) {
            try {
                String[] b = bluosNowPlaying(ip);
                np = new String[]{b[0], b[1], b[2], "(bluos)", (b.length > 3) ? b[3] : ""};
                state = "(bluos)";
                proto = "bluos";
            } catch (Exception be) {
                if ("bluos".equals(proto)) { transientFail(ip, be); return; }
                log("Could not reach " + roomFor(ip) + " on :1400 (Sonos) or :11000 (BluOS). Retrying...");
                return;
            }
        }

        if (np == null) return;
        consecFail = 0;

        String title = np[0], artist = np[1], album = np[2], diag = np[3]; String speakerArt = (np.length > 4) ? np[4] : "";
        if (title.isEmpty() && artist.isEmpty()) {
            log("[" + roomFor(ip) + "] state=" + state + " -> nothing parsed. " + diag);
            return;
        }
        String key = title + "\u0001" + artist;
        if (!key.equals(lastTrackKey)) {
            lastTrackKey = key;
            log("[" + roomFor(ip) + "] NOW PLAYING: " + title + "  -  " + artist
                    + (album.isEmpty() ? "" : "  [" + album + "]") + "   (state=" + state + ")");
        }
        // ALWAYS make sure the display has the current track. onTrack self-heals: if an
        // earlier push was lost (the display server wasn't ready yet), it re-pushes on the
        // next read until it lands, so the screen can't stay stuck on the fallback logo
        // while a song is playing.
        onTrack(title, artist, album, key, speakerArt);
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
     *  vibrancy-weighted mean, reject dark/monochrome. Returns "#rrggbb", or "" (broker keeps neutral). */
    private String extractDominantHex(String coverUrl) {
        try {
            if (coverUrl == null || !coverUrl.startsWith("http")) return "";
            byte[] bytes = httpGetBytes(coverUrl, 6000);
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp == null) return "";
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
        } catch (Throwable e) { return ""; }
    }

    /** Ensure the display has the current track: push title/artist now, resolve the cover
     *  on the broker, then push the cover. SELF-HEALING: keyed by lastPushedKey (what the
     *  display actually received), NOT lastTrackKey (what we've logged). If the server
     *  wasn't ready when the track first appeared, the next read re-pushes it - this is the
     *  fix for "stuck on the logo until I restart the app." */
    private void onTrack(final String title, final String artist, final String album, final String key, final String speakerArt) {
        if (server == null) return;               // not ready yet; retried next read (lastPushedKey unchanged)
        if (key.equals(lastPushedKey)) return;    // already delivered to the display
        lastPushedKey = key;
        artistRetries = 0;   // new track: allow artist-image re-checks again
        server.update(title, artist, album, "");  // show text immediately
        log("  -> sent to display: " + title + " - " + artist);
        resolveExec.execute(() -> {
            String cover = resolveCover(title, artist, album);
            if (cover == null) {   // cold broker / transient miss: one quick retry
                try { Thread.sleep(2000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                cover = resolveCover(title, artist, album);
            }
            // PC parity: when the CDN/broker lookup finds nothing (e.g. SiriusXM's blob title),
            // use the Sonos speaker's own art, like the PC's resolve_source_art fallback.
            if (cover == null && speakerArt != null && !speakerArt.isEmpty()) cover = speakerArt;
            if (server != null && key.equals(lastPushedKey)) {   // ignore a stale resolve if the track moved on
                server.update(title, artist, album, cover == null ? "" : cover);
                lastTitle = title; lastArtist = artist; lastAlbum = album; lastCover = (cover == null ? "" : cover);
                lastDominant = extractDominantHex(cover == null ? "" : cover);   // 2b: album dominant for the broker gradient
                // Pull the owner's composed look from the broker (tier-gated + assets) and
                // merge it over the live now-playing. Only when bound to an account.
                if (!token.isEmpty()) refreshLook(title, artist, album, cover == null ? "" : cover);
            }
            log(cover != null ? "  cover resolved via broker." : "  (broker returned no cover, after retry)");
        });
    }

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
                        + "\",\"album\":\"" + jsonEsc(album) + "\",\"appleResults\":" + apple + "}";
            } else {
                // iTunes unreachable/empty: let the broker fall back to its own chain.
                body = "{\"title\":\"" + jsonEsc(title) + "\",\"artist\":\"" + jsonEsc(artist)
                        + "\",\"album\":\"" + jsonEsc(album) + "\"}";
            }
            String json = httpPostJson(BROKER + "/resolve", body, 25000);
            String cover = between(json, "\"cover\":\"", "\"");
            if (cover == null) return null;              // {"cover":null} or absent
            return cover.replace("\\/", "/");
        } catch (Exception e) {
            log("  resolve error: " + e);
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

    /** A confirmed speaker that failed THIS poll - a hiccup, not a lost speaker. */
    private void transientFail(String ip, Exception e) {
        consecFail++;
        if (consecFail <= 3) {
            log("[" + roomFor(ip) + "] read hiccup, retrying (" + consecFail + ")");
        } else if (consecFail == 4) {
            log("[" + roomFor(ip) + "] still retrying; keeping the last track on screen.");
        }
        // Beyond that, stay quiet so a long outage does not spam the log.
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
                body, AVT + "#" + action, 4000);
    }

    // ----------------------------------------------------------- BluOS read
    /** Throws if :11000/Status is unreachable (i.e. not a BluOS). */
    private String[] bluosNowPlaying(String ip) throws Exception {
        String xml = httpGet("http://" + ip + ":11000/Status", 4000);
        String title = orEmpty(between(xml, "<name>", "</name>"));
        if (title.isEmpty()) title = orEmpty(between(xml, "<title1>", "</title1>"));
        String artist = orEmpty(between(xml, "<artist>", "</artist>"));
        if (artist.isEmpty()) artist = orEmpty(between(xml, "<title2>", "</title2>"));
        String album = orEmpty(between(xml, "<album>", "</album>"));
        if (album.isEmpty()) album = orEmpty(between(xml, "<title3>", "</title3>"));
        // 2c: BluOS reports position <secs> and duration <totlen> in seconds.
        long bp = 0, bd = 0;
        try { bp = (long) (Double.parseDouble(orEmpty(between(xml, "<secs>", "</secs>")).trim()) * 1000.0); } catch (Exception e) {}
        try { bd = (long) (Double.parseDouble(orEmpty(between(xml, "<totlen>", "</totlen>")).trim()) * 1000.0); } catch (Exception e) {}
        lastPosMs = bp; lastDurMs = bd; lastPosWall = System.currentTimeMillis();
        // PC parity: BluOS serves its own cover via <image>; absolutize it exactly like the PC's
        // bluos_get_now_playing so onTrack can fall back to it when the broker lookup misses.
        String art = unescapeXml(orEmpty(between(xml, "<image>", "</image>")).trim());
        if (!art.isEmpty() && art.startsWith("/")) art = "http://" + ip + ":11000" + art + (art.contains("?") ? "&" : "?") + "followRedirects=1";
        String _bt = unescapeXml(title).trim(), _ba = unescapeXml(artist).trim(), _bal = unescapeXml(album).trim();
        String[] _sx = parseSiriusXm(_bt);   // SiriusXM blob at the source (GDe 2027-01-01)
        if (_sx != null) { _bt = _sx[0]; if (!_sx[1].isEmpty()) _ba = _sx[1]; if (!_sx[2].isEmpty()) _bal = _sx[2]; }
        return new String[]{_bt, _ba, _bal, art};
    }

    // ------------------------------------------------------------- HTTP util
    /** Prime the composed look once we're bound, so the idle fallback slideshow is available
     *  BEFORE the first song plays (PC parity: the PC always has a composed payload). Runs on
     *  resolveExec after the display server + token exist; refreshLook("" ,...) carries empty
     *  now-playing, and the broker fills slideshow/branding from the owner's tier + defaults. */
    private void primeLook() {
        if (token.isEmpty() || server == null) return;
        resolveExec.execute(() -> refreshLook("", "", "", ""));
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
                if (server != null) { String c = lastSettingsCode; server.setSettingsQr(c.isEmpty() ? "" : (BROKER + "/qr?s=" + c), c.isEmpty() ? "" : (BROKER + "/standalone/settings?s=" + c)); }
                updateAutoOrder(payload);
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
        String body = "{\"token\":\"" + jsonEsc(token) + "\",\"now_playing\":{"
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
        if (cmd != null && !cmd.isEmpty()) pendingZoneTarget = cmd;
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
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setRequestMethod("GET");
        try (InputStream in = c.getInputStream()) {
            return readAll(in);
        } finally {
            c.disconnect();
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
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("sj-ssdp");
                multicastLock.setReferenceCounted(true);
                multicastLock.acquire();
            }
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
