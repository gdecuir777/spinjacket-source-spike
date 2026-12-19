package com.spinjacket.sourcespike;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal, dependency-free localhost HTTP server that serves the SpinJacket /tv
 * display engine (local_display.html) and feeds it now-playing state, exactly the
 * way the PC app's Flask server does at /localtv + /localtv/state. The WebView
 * loads http://127.0.0.1:<port>/localtv and polls /localtv/state every ~4s.
 *
 * This lets local_display.html run BYTE-FOR-BYTE identical to the PC/TV display -
 * the native layer only populates the state; the web engine does all the drawing.
 *
 * Only simple GETs are served (the engine never POSTs on the local path), and
 * every response is Connection: close, so no keep-alive bookkeeping is needed.
 */
public class DisplayServer {

    public interface Log { void line(String s); }

    private final String html;              // local_display.html, loaded from assets
    private final Log log;
    private ServerSocket ss;
    private int port = -1;
    private volatile boolean running = false;
    private final ExecutorService pool = Executors.newCachedThreadPool();

    // Current now-playing state (populated by the LAN reader).
    private volatile String title = "";
    private volatile String artist = "";
    private volatile String album = "";
    private volatile String artUrl = "";
    private volatile long rev = 1;          // bumped on every change; 1 so the first poll renders

    public DisplayServer(String html, Log log) {
        this.html = html != null ? html : "<html><body>no engine</body></html>";
        this.log = log;
    }

    public int getPort() { return port; }

    public synchronized void start() throws Exception {
        if (running) return;
        ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        port = ss.getLocalPort();
        running = true;
        Thread t = new Thread(this::acceptLoop, "sj-display-server");
        t.setDaemon(true);
        t.start();
        if (log != null) log.line("Display server on 127.0.0.1:" + port);
    }

    public synchronized void stop() {
        running = false;
        try { if (ss != null) ss.close(); } catch (Exception ignored) {}
        pool.shutdownNow();
    }

    /** Called by the LAN reader when the track (or its resolved cover) changes. */
    public void update(String title, String artist, String album, String artUrl) {
        this.title = nz(title);
        this.artist = nz(artist);
        this.album = nz(album);
        this.artUrl = nz(artUrl);
        this.rev++;
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket c = ss.accept();
                pool.submit(() -> handle(c));
            } catch (Exception e) {
                if (running && log != null) log.line("display server accept error: " + e);
            }
        }
    }

    private void handle(Socket c) {
        try {
            c.setSoTimeout(8000);
            BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String reqLine = in.readLine();
            // drain headers
            String h;
            while ((h = in.readLine()) != null && !h.isEmpty()) { /* ignore */ }
            if (reqLine == null) { c.close(); return; }

            String path = "/", query = "";
            String[] parts = reqLine.split(" ");
            if (parts.length >= 2) {
                String target = parts[1];
                int q = target.indexOf('?');
                if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }
                else path = target;
            }

            if (path.equals("/localtv") || path.equals("/localtv/") || path.equals("/")) {
                writeResponse(c, 200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/localtv/state")) {
                writeResponse(c, 200, "application/json; charset=utf-8",
                        stateJson(param(query, "since")).getBytes(StandardCharsets.UTF_8));
            } else {
                // /localtv/asset and anything else: not needed for the blur-background MVP
                writeResponse(c, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            if (log != null) log.line("display server handle error: " + e);
        } finally {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    private String stateJson(String since) {
        long r = rev;
        boolean changed = !String.valueOf(r).equals(since);
        if (!changed) {
            return "{\"build\":\"local\",\"changed\":false,\"revision\":\"" + r + "\"}";
        }
        boolean fallback = title.isEmpty() && artist.isEmpty();
        String payload =
            "{\"now_playing\":{" +
                "\"title\":\"" + esc(title) + "\"," +
                "\"artist\":\"" + esc(artist) + "\"," +
                "\"art_url\":\"" + esc(artUrl) + "\"," +
                "\"art_mode\":\"album\"," +
                "\"is_spotify\":false}," +
            "\"background\":{\"bg_style\":\"blur\"}," +
            "\"layout\":{\"art_size\":\"full\",\"art_position\":\"center\"}," +
            "\"text\":{\"show_track\":true,\"title_color\":\"#ffffff\",\"artist_color\":\"#cccccc\"}," +
            "\"branding\":{\"show_logo\":true}," +
            "\"mode\":{\"display_mode\":\"standard\",\"showing_fallback\":" + fallback + "}}";
        return "{\"build\":\"local\",\"changed\":true,\"revision\":\"" + r + "\",\"payload\":" + payload + "}";
    }

    private void writeResponse(Socket c, int code, String contentType, byte[] body) throws Exception {
        OutputStream os = c.getOutputStream();
        String status = (code == 200) ? "200 OK" : (code == 404 ? "404 Not Found" : (code + " Status"));
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append("\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Access-Control-Allow-Origin: *\r\n");
        head.append("Cache-Control: no-store\r\n");
        head.append("Connection: close\r\n\r\n");
        os.write(head.toString().getBytes(StandardCharsets.UTF_8));
        os.write(body);
        os.flush();
    }

    // ---- helpers ----
    private static String param(String query, String key) {
        if (query == null || query.isEmpty()) return "";
        for (String kv : query.split("&")) {
            int eq = kv.indexOf('=');
            String k = eq >= 0 ? kv.substring(0, eq) : kv;
            if (k.equals(key)) return eq >= 0 ? kv.substring(eq + 1) : "";
        }
        return "";
    }

    private static String nz(String s) { return s == null ? "" : s; }

    /** Minimal JSON string escaping. */
    private static String esc(String s) {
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
}
