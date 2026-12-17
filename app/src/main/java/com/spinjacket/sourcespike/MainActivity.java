package com.spinjacket.sourcespike;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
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
 * SpinJacket standalone source spike.
 *
 * Proves a Fire OS / Android device can, with NO PC, find a Sonos/BluOS player
 * on the LAN, read what is playing, and turn it into on-screen art. Cover art
 * here is a throwaway iTunes lookup standing in for the real broker resolver.
 *
 * Read loop: once a speaker answers, its protocol (Sonos / BluOS) is remembered,
 * so a momentary timeout is treated as a RETRYABLE hiccup (keep the last track
 * on screen) rather than "not a speaker". Only a genuinely unreachable IP, or a
 * long run of failures, is reported.
 */
public class MainActivity extends Activity {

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

    private volatile String currentIp = null;
    private volatile String proto = null;     // "sonos" | "bluos" | null (unknown yet)
    private volatile String lastTrackKey = "";
    private int consecFail = 0;
    private final Map<String, String> roomNames = new LinkedHashMap<>();
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.US);

    private static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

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

        btnDiscover.setOnClickListener(v -> io.execute(this::discoverSonos));
        btnStop.setOnClickListener(v -> { stopPolling(); log("Stopped."); });
        btnCopy.setOnClickListener(v -> copyLog());
        btnReadIp.setOnClickListener(v -> {
            String ip = ipField.getText().toString().trim();
            if (ip.isEmpty()) { log("Type a speaker IP first."); return; }
            readSpeaker(ip, roomNames.containsKey(ip) ? roomNames.get(ip) : ip);
        });

        btnDiscover.requestFocus();
        log("Ready. Put this device on the SAME Wi-Fi as the speaker.");
        log("Tap 'Discover Sonos', then tap the speaker that's playing.");
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        io.shutdownNow();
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
    private void discoverSonos() {
        log("Discovering Sonos via SSDP (3s) ...");
        roomNames.clear();
        ui.post(() -> speakerList.removeAllViews());
        acquireMulticast();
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
                            roomNames.put(ip, room);
                            log("  found: " + room + " (" + ip + ")");
                            addSpeakerButton(ip, room);
                        }
                    }
                } catch (java.net.SocketTimeoutException ste) { /* keep waiting */ }
            }
            sock.close();
        } catch (Exception e) {
            log("Discovery error: " + e);
        } finally {
            releaseMulticast();
        }

        if (roomNames.isEmpty()) {
            log("No Sonos found by multicast. Type the speaker IP and tap 'Read IP' to test the read alone.");
        } else {
            log("Found " + roomNames.size() + ". TAP the speaker that is playing (e.g. Office).");
        }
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
        currentIp = ip;
        proto = null;
        consecFail = 0;
        lastTrackKey = "";
        log("Reading " + room + " (" + ip + ") every 4s ...");
        startPolling();
    }

    private void startPolling() {
        stopPolling();
        poller = Executors.newSingleThreadScheduledExecutor();
        pollTask = poller.scheduleWithFixedDelay(this::readNowPlaying, 0, 4, TimeUnit.SECONDS);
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
                np = new String[]{b[0], b[1], b[2], "(bluos)"};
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

        String title = np[0], artist = np[1], album = np[2], diag = np[3];
        if (title.isEmpty() && artist.isEmpty()) {
            log("[" + roomFor(ip) + "] state=" + state + " -> nothing parsed. " + diag);
            return;
        }
        String key = title + "\u0001" + artist;
        if (key.equals(lastTrackKey)) return;
        lastTrackKey = key;

        log("[" + roomFor(ip) + "] NOW PLAYING: " + title + "  -  " + artist
                + (album.isEmpty() ? "" : "  [" + album + "]") + "   (state=" + state + ")");
        fetchCover(artist, title);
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
        return new String[]{title, artist, album, diag};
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
        return new String[]{unescapeXml(title).trim(), unescapeXml(artist).trim(), unescapeXml(album).trim()};
    }

    // ------------------------------------------------- cover (PLACEHOLDER)
    private void fetchCover(String artist, String title) {
        try {
            String term = URLEncoder.encode((artist + " " + title).trim(), "UTF-8");
            String json = httpGet("https://itunes.apple.com/search?term=" + term
                    + "&entity=song&limit=1", 5000);
            String art = between(json, "\"artworkUrl100\":\"", "\"");
            if (art == null) { log("  (no placeholder cover found)"); return; }
            art = art.replace("\\/", "/").replace("100x100bb", "600x600bb");
            byte[] img = httpGetBytes(art, 6000);
            final Bitmap bmp = BitmapFactory.decodeByteArray(img, 0, img.length);
            if (bmp != null) {
                ui.post(() -> coverView.setImageBitmap(bmp));
                log("  cover loaded (placeholder iTunes art).");
            }
        } catch (Exception e) {
            log("  cover lookup error: " + e);
        }
    }

    // ------------------------------------------------------------- HTTP util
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

    private static String clip(String s, int n) {
        if (s == null) return "";
        return s.length() > n ? s.substring(0, n) + "..." : s;
    }

    private static String unescapeXml(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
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
