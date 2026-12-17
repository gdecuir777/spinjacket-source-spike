package com.spinjacket.sourcespike;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * SpinJacket standalone source spike.
 *
 * Goal: prove a Fire OS / Android device can, with NO PC, (1) find a Sonos or
 * BluOS player on the local network, (2) read what is playing, and (3) turn
 * that into on-screen art. The art lookup here is a THROWAWAY iTunes call that
 * stands in for the real resolver (which will live on the broker). Everything
 * is logged on screen because reading logcat on a Fire TV is painful.
 *
 * Risk split: "Discover Sonos" tests multicast discovery; "Read IP" tests the
 * now-playing read alone. If discovery fails but a typed IP reads fine, the
 * problem is discovery, not reading.
 */
public class MainActivity extends Activity {

    private TextView logView;
    private ScrollView logScroll;
    private ImageView coverView;
    private EditText ipField;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private ScheduledExecutorService poller;
    private ScheduledFuture<?> pollTask;
    private WifiManager.MulticastLock multicastLock;

    private volatile String currentIp = null;
    private volatile String lastTrackKey = "";
    private final SimpleDateFormat clock = new SimpleDateFormat("HH:mm:ss", Locale.US);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        logView = findViewById(R.id.log);
        logScroll = findViewById(R.id.logScroll);
        coverView = findViewById(R.id.cover);
        ipField = findViewById(R.id.ipField);
        logView.setMovementMethod(new ScrollingMovementMethod());

        Button btnDiscover = findViewById(R.id.btnDiscover);
        Button btnStop = findViewById(R.id.btnStop);
        Button btnReadIp = findViewById(R.id.btnReadIp);

        btnDiscover.setOnClickListener(v -> io.execute(this::discoverSonos));
        btnStop.setOnClickListener(v -> stopPolling());
        btnReadIp.setOnClickListener(v -> {
            String ip = ipField.getText().toString().trim();
            if (ip.isEmpty()) { log("Type a speaker IP first."); return; }
            currentIp = ip;
            log("Manual IP set: " + ip);
            startPolling();
        });

        btnDiscover.requestFocus();
        log("Ready. Put this device on the SAME Wi-Fi as the speaker.");
        log("Tap 'Discover Sonos', or type an IP and tap 'Read IP'.");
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
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    // ------------------------------------------------------------- discovery
    private void discoverSonos() {
        log("Discovering Sonos via SSDP (3s) ...");
        acquireMulticast();
        Set<String> ips = new LinkedHashSet<>();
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

            long end = System.currentTimeMillis() + 3000;
            // Re-send a few times; UDP replies can be missed.
            for (int i = 0; i < 3; i++) {
                sock.send(new DatagramPacket(out, out.length, group, 1900));
            }
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < end) {
                try {
                    DatagramPacket resp = new DatagramPacket(buf, buf.length);
                    sock.receive(resp);
                    String reply = new String(resp.getData(), 0, resp.getLength(), "UTF-8");
                    if (reply.contains("Sonos") || reply.toLowerCase(Locale.US).contains("zoneplayer")) {
                        String ip = resp.getAddress().getHostAddress();
                        if (ips.add(ip)) log("  found Sonos at " + ip);
                    }
                } catch (java.net.SocketTimeoutException ste) {
                    // keep waiting until the window closes
                }
            }
            sock.close();
        } catch (Exception e) {
            log("Discovery error: " + e);
        } finally {
            releaseMulticast();
        }

        if (ips.isEmpty()) {
            log("No Sonos found by multicast.");
            log("If you know the IP, type it and tap 'Read IP' to test the read path alone.");
            return;
        }
        for (String ip : ips) log("  room: " + sonosRoomName(ip) + " (" + ip + ")");
        currentIp = ips.iterator().next();
        log("Using " + currentIp + ". Starting now-playing poll ...");
        startPolling();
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
    private void startPolling() {
        stopPolling();
        poller = Executors.newSingleThreadScheduledExecutor();
        pollTask = poller.scheduleWithFixedDelay(this::readNowPlaying, 0, 4, TimeUnit.SECONDS);
    }

    private void stopPolling() {
        if (pollTask != null) { pollTask.cancel(true); pollTask = null; }
        if (poller != null) { poller.shutdownNow(); poller = null; }
    }

    private void readNowPlaying() {
        String ip = currentIp;
        if (ip == null) return;
        try {
            String[] np = sonosNowPlaying(ip);      // {title, artist, album}
            if (np == null) np = bluosNowPlaying(ip); // fall back to BluOS on this IP
            if (np == null) { log("No reader matched " + ip + " (not Sonos or BluOS on :1400/:11000?)."); return; }

            String title = np[0], artist = np[1], album = np[2];
            if (title.isEmpty() && artist.isEmpty()) { log("Nothing playing."); return; }

            String key = title + "\u0001" + artist;
            if (key.equals(lastTrackKey)) return;   // only log/act on a real change
            lastTrackKey = key;

            log("NOW PLAYING: " + title + "  -  " + artist + (album.isEmpty() ? "" : "  [" + album + "]"));
            fetchCover(artist, title);              // placeholder for the broker resolver
        } catch (Exception e) {
            log("Read error (" + ip + "): " + e);
        }
    }

    // ----------------------------------------------------------- Sonos read
    /** Returns {title, artist, album} or null if this IP is not a Sonos. */
    private String[] sonosNowPlaying(String ip) {
        String body =
                "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" " +
                "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
                "<s:Body><u:GetPositionInfo xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">" +
                "<InstanceID>0</InstanceID></u:GetPositionInfo></s:Body></s:Envelope>";
        String resp;
        try {
            resp = httpPost(
                    "http://" + ip + ":1400/MediaRenderer/AVTransport/Control",
                    body,
                    "urn:schemas-upnp-org:service:AVTransport:1#GetPositionInfo",
                    4000);
        } catch (Exception e) {
            return null; // not a Sonos at this IP
        }
        String meta = between(resp, "<TrackMetaData>", "</TrackMetaData>");
        if (meta == null) return new String[]{"", "", ""};
        meta = unescapeXml(meta);
        String title = orEmpty(between(meta, "<dc:title>", "</dc:title>"));
        String artist = orEmpty(between(meta, "<dc:creator>", "</dc:creator>"));
        if (artist.isEmpty()) artist = orEmpty(between(meta, "<upnp:artist>", "</upnp:artist>"));
        String album = orEmpty(between(meta, "<upnp:album>", "</upnp:album>"));
        return new String[]{title.trim(), artist.trim(), album.trim()};
    }

    // ----------------------------------------------------------- BluOS read
    /** Returns {title, artist, album} or null if this IP is not a BluOS player. */
    private String[] bluosNowPlaying(String ip) {
        String xml;
        try {
            xml = httpGet("http://" + ip + ":11000/Status", 4000);
        } catch (Exception e) {
            return null; // not a BluOS at this IP
        }
        // BluOS /Status uses <title1> track, <title2> artist, <title3> album,
        // and sometimes explicit <artist>/<album>/<name>. Prefer the explicit ones.
        String title = orEmpty(between(xml, "<name>", "</name>"));
        if (title.isEmpty()) title = orEmpty(between(xml, "<title1>", "</title1>"));
        String artist = orEmpty(between(xml, "<artist>", "</artist>"));
        if (artist.isEmpty()) artist = orEmpty(between(xml, "<title2>", "</title2>"));
        String album = orEmpty(between(xml, "<album>", "</album>"));
        if (album.isEmpty()) album = orEmpty(between(xml, "<title3>", "</title3>"));
        return new String[]{unescapeXml(title).trim(), unescapeXml(artist).trim(), unescapeXml(album).trim()};
    }

    // ------------------------------------------------- cover (PLACEHOLDER)
    // Stand-in for the real broker resolver: a single iTunes Search call so we
    // can SEE a cover appear end to end. Throwaway - the shipping resolver
    // (Apple/Deezer/CoverArt ranking + filtering) will live on the broker.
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
        byte[] out = body.getBytes("UTF-8");
        try (OutputStream os = c.getOutputStream()) {
            os.write(out);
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

    private static String unescapeXml(String s) {
        if (s == null) return "";
        return s.replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'")
                .replace("&amp;", "&");
    }

    // -------------------------------------------------------- multicast lock
    private void acquireMulticast() {
        try {
            WifiManager wifi = (WifiManager)
                    getApplicationContext().getSystemService(WIFI_SERVICE);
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
