package com.spinjacket.sourcespike;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLEncoder;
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
 * LOOK vs NOW-PLAYING (standalone design): the full render "look" (background,
 * branding, layout, text, mode, etc.) is COMPOSED BY THE BROKER (one composer, next
 * to the engine - see broker /display/local-state) and handed here via setComposed().
 * The now-playing (title/artist/cover) is set here via update() as the LAN reader
 * resolves it, so text/cover still update instantly without waiting on a broker call.
 * stateJson() merges the two: the broker look with the live now-playing spliced in.
 * Owner assets (logo/scene) are pulled from the broker through /localtv/asset using
 * the pairing token, so the stick shows the owner's branding like a paired TV.
 *
 * Only simple GETs are served, and every response is Connection: close.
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

    // Broker-composed "look" payload (full render-state minus the live now-playing,
    // which we splice in per poll). Null until the first compose lands -> minimal fallback.
    private volatile String composed = null;
    // Pairing token + broker base, for proxying owner assets (logo/scene) from R2.
    private volatile String brokerBase = "";
    private volatile String token = "";
    // Carried through from the broker-composed now_playing so the live splice does NOT
    // erase them: art_mode selects Artist/Rotate/Spotlight, artist_image_urls feeds them,
    // rotate_secs times the rotation. (The stick used to hardcode art_mode="album" and drop
    // the artist urls, so artist modes never showed on the standalone - fixed 2026-12-22.)
    private volatile String composedArtMode = "album";
    private volatile String composedArtistUrls = "[]";
    private volatile String composedRotateSecs = "10";
    // True while the broker is still looking up this artist's photos (or a new artist just started),
    // so the engine waits on a neutral background instead of flashing the jacket.
    private volatile boolean composedArtistPending = false;
    // 2c: carry playback position/duration + the device wall-clock at the read, so the engine
    // interpolates synced lyrics against its own (same-device) clock between polls.
    private volatile String composedPosMs = "0";
    private volatile String composedPosWall = "0";
    private volatile String composedDurMs = "0";
    // EQ bars (decorative, play-state driven): whether eq_visualizer is on, and the bar colour
    // (the title colour, so it follows album theming). Read from the broker-composed payload.
    private volatile boolean composedEq = false;
    private volatile String composedEqColor = "#048a9b";
    private volatile String composedBpm = "110";   // track tempo (from the broker/Deezer) so the EQ pulses to the beat
    // Per-screen settings QR (stick builds these from the broker settings_code; empty for non-Pro).
    private volatile String settingsQr = "", settingsUrl = "";

    // Sonos-style zone prompt (set by MainActivity.autoTick): the discovered zones that are
    // playing, whether to ASK which to follow, and the one currently followed. Injected into
    // /localtv/state so the TV engine can show the picker; answered via /localtv/zone-select.
    private volatile String zonesJson = "[]";
    private volatile boolean zonePromptFlag = false;
    private volatile String zoneCurrent = "";
    public interface ZoneAnswerListener { void onZoneAnswer(String target); }
    private volatile ZoneAnswerListener zoneAnswerListener = null;
    public void setZoneAnswerListener(ZoneAnswerListener l) { this.zoneAnswerListener = l; }

    /** MainActivity publishes the live zone set here; bumps rev (only on a real change) so the TV re-renders. */
    public void setZones(String zones, boolean prompt, String current) {
        String z = (zones == null || zones.isEmpty()) ? "[]" : zones;
        String cur = (current == null) ? "" : current;
        if (z.equals(this.zonesJson) && prompt == this.zonePromptFlag && cur.equals(this.zoneCurrent)) return;
        this.zonesJson = z; this.zonePromptFlag = prompt; this.zoneCurrent = cur;
        this.rev++;
    }

    // The link screen (/link): code + state for its page, and the logo it draws.
    private volatile String linkHtml = "", linkCode = "", linkState = "connecting";
    private volatile byte[] logoPng = new byte[0];
    public void setLinkPage(String page, byte[] logo) { linkHtml = nz(page); if (logo != null) logoPng = logo; }
    public void setLink(String code, String state) { linkCode = nz(code); linkState = nz(state); }

    // Free version: no account token. Only the built-in Spinjacket slides are fetched.
    private volatile boolean free = false;
    public void setFree(boolean f) { free = f; }

    // The jacket filter hid this song's cover: show the slideshow for the song, like the PC.
    private volatile boolean hidden = false;
    public synchronized void setHidden(boolean h) { if (h != hidden) { hidden = h; rev++; } }
    public boolean hasLook() { return composed != null; }
    public synchronized void clearLook() { composed = null; composedEq = false; composedArtistUrls = "[]"; composedArtistPending = false; settingsQr = ""; settingsUrl = ""; rev++; }
    private boolean idle() { return hidden || (title.isEmpty() && artist.isEmpty()); }

    public DisplayServer(String html, Log log) {
        // Sticks with an old web engine (before 2020) do not know the "inset" shorthand and would draw the art in a corner with
        // no background, so spell it out. Same meaning everywhere; the shared engine file itself stays untouched.
        this.html = html != null ? html.replace("inset:0", "top:0;right:0;bottom:0;left:0") : "<html><body>no engine</body></html>";
        this.log = log;
    }

    public int getPort() { return port; }

    /** Bind the broker + pairing token so /localtv/asset can proxy owner assets. */
    public void setBrokerAuth(String base, String tok) { this.brokerBase = nz(base); this.token = nz(tok); }

    /** Set the broker-composed look payload (JSON object string). Bumps rev so the
     *  engine re-renders on its next poll. */
    public synchronized void setComposed(String payloadJson, String forArtist) {
        this.composed = payloadJson;
        this.composedArtMode    = npStr(payloadJson, "art_mode", "album");
        // Photos are only accepted for the artist that is on screen right now.
        if (nz(forArtist).equals(this.artist)) {
            this.composedArtistUrls = npArr(payloadJson, "artist_image_urls");
            this.composedArtistPending = npSeg(payloadJson).contains("\"artist_images_pending\":true");
        }
        this.composedRotateSecs = npNum(payloadJson, "rotate_secs", "10");
        this.composedPosMs      = npNum(payloadJson, "position_ms", "0");
        this.composedPosWall    = npNum(payloadJson, "pos_wall_ms", "0");
        this.composedDurMs      = npNum(payloadJson, "duration_ms", "0");
        this.composedEq         = payloadJson != null && payloadJson.contains("\"equalizer\":true");
        String _tc = jsonStr(payloadJson, "title_color");
        this.composedEqColor    = (_tc == null || _tc.isEmpty()) ? "#048a9b" : _tc;
        this.composedBpm        = npNum(payloadJson, "bpm", "110");
        this.rev++;
    }

    public synchronized void start() throws Exception {
        if (running) return;
        // Same address every launch, so the web view keeps its cached pictures. Any free port if it is taken.
        try { ss = new ServerSocket(); ss.setReuseAddress(true); ss.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), 47811), 50); }
        catch (Exception busy) { ss = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1")); }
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
    public synchronized void update(String title, String artist, String album, String artUrl) {
        if (!nz(artist).equals(this.artist)) {   // new artist: the previous artist's photos must not carry over
            this.composedArtistUrls = "[]";
            this.composedArtistPending = !nz(artist).isEmpty();
        }
        if (!nz(title).equals(this.title) || !nz(artist).equals(this.artist)) hidden = false;   // a new song is judged on its own
        this.title = nz(title);
        this.artist = nz(artist);
        this.album = nz(album);
        this.artUrl = nz(artUrl);
        this.rev++;
    }

    /** Per-screen settings QR image URL + settings page URL, supplied by the stick (empty for non-Pro). */
    public void setSettingsQr(String qr, String url) {
        qr = nz(qr); url = nz(url);
        if (!qr.equals(this.settingsQr) || !url.equals(this.settingsUrl)) {
            this.settingsQr = qr; this.settingsUrl = url; this.rev++;
        }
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
            // drain headers, capturing Content-Length so we can read a POST body (zone actions)
            int contentLength = 0;
            String h;
            while ((h = in.readLine()) != null && !h.isEmpty()) {
                if (h.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                    try { contentLength = Integer.parseInt(h.substring(15).trim()); } catch (Exception ignore) {}
                }
            }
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
            } else if (path.equals("/link")) {
                writeResponse(c, 200, "text/html; charset=utf-8", linkHtml.getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/link/state")) {
                writeResponse(c, 200, "application/json; charset=utf-8", ("{\"code\":\"" + esc(linkCode) + "\",\"state\":\"" + esc(linkState)
                        + "\",\"qr\":\"" + esc(linkCode.isEmpty() ? "" : brokerBase + "/qr?pair=" + linkCode) + "\"}").getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/logo.png")) {
                writeResponse(c, 200, "image/png", logoPng, "public, max-age=86400");
            } else if (path.equals("/localtv/state")) {
                writeResponse(c, 200, "application/json; charset=utf-8",
                        stateJson(param(query, "since")).getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/localtv/eq")) {
                // The #sjeq layer polls this for on/busy/color/bpm (it was never served before, so the
                // EQ bars never turned on). Same fields the state branch splices in.
                writeResponse(c, 200, "application/json; charset=utf-8",
                        eqJson().getBytes(StandardCharsets.UTF_8));
            } else if (path.equals("/localtv/asset")) {
                proxyAsset(c, query);
            } else if (path.equals("/localtv/action")) {
                // The TV engine's screen menu posts actions here (zone prompt: set_zone / keep_zone,
                // answered with the Fire TV remote). Read the JSON body and route a zone answer.
                String bodyStr = "";
                if (contentLength > 0) {
                    char[] buf = new char[Math.min(contentLength, 8192)];
                    int rd = 0, want = Math.min(contentLength, buf.length);
                    while (rd < want) { int n = in.read(buf, rd, want - rd); if (n < 0) break; rd += n; }
                    bodyStr = new String(buf, 0, rd);
                }
                handleAction(bodyStr);
                writeResponse(c, 200, "application/json; charset=utf-8", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
            } else {
                writeResponse(c, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            if (log != null) log.line("display server handle error: " + e);
        } finally {
            try { c.close(); } catch (Exception ignored) {}
        }
    }

    /** Proxy an owner asset (logo/scene/cover) from the broker's R2 using the pairing
     *  token. Static engine assets (vinyl/bokeh) and anything unbound -> 404, which the
     *  engine handles by falling back (gradient / embedded default logo). */
    private void proxyAsset(Socket c, String query) throws Exception {
        String name = param(query, "name");
        String url = null;
        if (name.equals("vinyl") || name.equals("bokeh") || name.equals("spotify")) {
            // Shared static engine assets (same for every venue) - no token needed.
            if (!brokerBase.isEmpty()) url = brokerBase + "/static-asset?name=" + URLEncoder.encode(name, "UTF-8");
        } else if (!token.isEmpty() && !brokerBase.isEmpty()) {
            // Owner assets, pulled from this license's R2 via the pairing token.
            String kind = null;
            if (name.equals("logo")) kind = "logo";
            else if (name.equals("cover")) kind = "cover";
            else if (name.equals("scene")) kind = "scene:" + udec(param(query, "s"));
            else if (name.startsWith("slide:") || name.startsWith("pslide:") || name.startsWith("set:")) kind = name;   // idle/slideshow + content-set images (same R2 keys as the PC)
            if (kind != null) url = brokerBase + "/display/asset?token=" + URLEncoder.encode(token, "UTF-8") + "&kind=" + URLEncoder.encode(kind, "UTF-8");
        }
        else if (free && !brokerBase.isEmpty() && (name.startsWith("slide:") || name.startsWith("pslide:")))
            url = brokerBase + "/display/asset?free=1&kind=" + URLEncoder.encode(name, "UTF-8");
        if (url == null) {
            writeResponse(c, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if (code != 200) {
                writeResponse(c, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String ct = conn.getContentType();
            if (ct == null || ct.isEmpty()) ct = "image/png";
            String cc = conn.getHeaderField("Cache-Control");
            if (cc == null || cc.isEmpty()) cc = "public, max-age=86400";
            byte[] body;
            try (InputStream in = conn.getInputStream()) { body = readAll(in); }
            writeResponse(c, 200, ct, body, cc);
        } catch (Exception e) {
            writeResponse(c, 404, "text/plain; charset=utf-8", "not found".getBytes(StandardCharsets.UTF_8));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** Standalone EQ feed for the #sjeq layer (/localtv/eq). No audio analyzer on the stick, so the
     *  bars animate (busy) whenever the EQ is enabled and music is playing, pulsing to the track BPM. */
    private String eqJson() {
        boolean fallback = idle();
        boolean eqOn = composedEq && !fallback;
        return "{\"on\":" + eqOn + ",\"busy\":" + eqOn + ",\"color\":\"" + esc(composedEqColor)
                + "\",\"bpm\":" + composedBpm + ",\"levels\":[]}";
    }

    private String stateJson(String since) {
        long r = rev;
        boolean fallback = idle();
        // EQ bars (decorative): the #sjeq layer polls /localtv/state for on/busy/color. The stick has
        // no audio analyzer, so drive it by play-state - animate (busy) whenever the EQ is enabled and
        // music is playing. Emitted in EVERY branch so it doesn't flicker between revision bumps.
        boolean eqOn = composedEq && !fallback;
        String eqFields = "\"on\":" + eqOn + ",\"busy\":" + eqOn + ",\"color\":\"" + esc(composedEqColor) + "\",\"bpm\":" + composedBpm + ",";
        String sqFields = "\"settings_qr\":\"" + esc(settingsQr) + "\",\"settings_url\":\"" + esc(settingsUrl) + "\",";
        boolean changed = !String.valueOf(r).equals(since);
        if (!changed) {
            return "{\"build\":\"local\"," + eqFields + sqFields + "\"changed\":false,\"revision\":\"" + r + "\"}";
        }
        String look = composed;
        if (look != null) {
            // Splice the LIVE now-playing into the broker's composed look, and override
            // showing_fallback by the current play/idle state (the composed value is
            // only right for the moment it was composed). now_playing has no nested
            // braces, so the first '}' after it closes it.
            String np = nowPlayingJson();
            int i = look.indexOf("\"now_playing\":{");
            if (i >= 0) {
                int e = look.indexOf("}", i);
                if (e > i) look = look.substring(0, i) + np + look.substring(e + 1);
            }
            look = look.replace("\"showing_fallback\":true", "\"showing_fallback\":" + fallback)
                       .replace("\"showing_fallback\":false", "\"showing_fallback\":" + fallback);
            look = injectZones(look);
            return "{\"build\":\"local\"," + eqFields + sqFields + "\"changed\":true,\"revision\":\"" + r + "\",\"payload\":" + look + "}";
        }
        // Fallback minimal payload (pre-binding or broker unreachable): still shows the
        // cover on a plain gradient so the stick is never blank. Unlinked = Free, so it carries the Powered by mark.
        String payload =
            "{" + nowPlayingJson() + "," +
            "\"background\":{\"bg_style\":\"gradient\",\"grad_color1\":\"#14243c\",\"grad_color2\":\"#05080f\"}," +
            "\"layout\":{\"art_size\":\"full\",\"art_position\":\"center\"}," +
            "\"text\":{\"show_track\":true,\"title_color\":\"#ffffff\",\"artist_color\":\"#cccccc\"}," +
            "\"branding\":{\"show_logo\":true,\"show_powered_by\":" + token.isEmpty() + "}," +
            "\"mode\":{\"display_mode\":\"standard\",\"showing_fallback\":" + fallback + "}}";
        return "{\"build\":\"local\"," + eqFields + sqFields + "\"changed\":true,\"revision\":\"" + r + "\",\"payload\":" + payload + "}";
    }

    /** Overwrite the composed payload's zone placeholders with the stick's LIVE zone set, so the
     *  TV picker reflects what's actually playing now (not the broker's 8s-old echo). The broker
     *  always emits the defaults below, so literal replacement is safe. */
    private String injectZones(String look) {
        try {
            look = look.replace("\"sonos_zones\":[]", "\"sonos_zones\":" + zonesJson);
            look = look.replace("\"sonos_zone_prompt\":false", "\"sonos_zone_prompt\":" + zonePromptFlag);
            look = look.replace("\"sonos_current\":\"\"", "\"sonos_current\":\"" + esc(zoneCurrent) + "\"");
        } catch (Exception e) { /* leave look unchanged */ }
        return look;
    }

    /** Route a screen-menu action from the TV engine. Only zone answers are acted on here;
     *  set_zone{ip} switches, keep_zone keeps. Other actions are no-ops on the stick for now. */
    private void handleAction(String body) {
        try {
            String action = jsonStr(body, "action");
            ZoneAnswerListener zl = zoneAnswerListener;
            if (zl == null) return;
            if ("set_zone".equals(action)) {
                String ip = jsonStr(body, "ip");
                if (ip != null && !ip.isEmpty()) zl.onZoneAnswer(ip);
            } else if ("keep_zone".equals(action)) {
                zl.onZoneAnswer("__keep__");
            }
        } catch (Exception e) { /* ignore a malformed action */ }
    }

    /** Minimal JSON string-value extractor for a flat object: "key":"value". Null if absent. */
    private static String jsonStr(String body, String key) {
        try {
            if (body == null) return null;
            String needle = "\"" + key + "\"";
            int k = body.indexOf(needle); if (k < 0) return null;
            int colon = body.indexOf(':', k + needle.length()); if (colon < 0) return null;
            int i = colon + 1;
            while (i < body.length() && (body.charAt(i) == ' ' || body.charAt(i) == '\t')) i++;
            if (i >= body.length() || body.charAt(i) != '"') return null;
            StringBuilder sb = new StringBuilder(); boolean esc = false;
            for (int j = i + 1; j < body.length(); j++) {
                char ch = body.charAt(j);
                if (esc) { sb.append(ch); esc = false; }
                else if (ch == '\\') esc = true;
                else if (ch == '"') break;
                else sb.append(ch);
            }
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    /** The live now-playing object (album-art mode). Spliced into the composed look. */
    private String nowPlayingJson() {
        return "\"now_playing\":{" +
                "\"title\":\"" + esc(title) + "\"," +
                "\"artist\":\"" + esc(artist) + "\"," +
                "\"album\":\"" + esc(album) + "\"," +
                "\"art_url\":\"" + esc(artUrl) + "\"," +
                "\"art_mode\":\"" + esc(composedArtMode) + "\"," +
                "\"artist_image_urls\":" + composedArtistUrls + "," +
                "\"artist_images_pending\":" + composedArtistPending + "," +
                "\"rotate_secs\":" + composedRotateSecs + "," +
                "\"position_ms\":" + composedPosMs + ",\"pos_wall_ms\":" + composedPosWall + ",\"duration_ms\":" + composedDurMs + "," +
                "\"is_spotify\":false}";
    }

    // --- Pull fields out of the broker-composed now_playing block (no nested braces). ---
    private static String npSeg(String payload) {
        if (payload == null) return "";
        int i = payload.indexOf("\"now_playing\":{");
        if (i < 0) return "";
        int e = payload.indexOf("}", i);
        return (e > i) ? payload.substring(i, e) : payload.substring(i);
    }
    private static String npStr(String payload, String key, String dflt) {
        String seg = npSeg(payload);
        String pat = "\"" + key + "\":\"";
        int k = seg.indexOf(pat);
        if (k < 0) return dflt;
        int st = k + pat.length();
        int e = seg.indexOf("\"", st);
        return (e > st) ? seg.substring(st, e) : dflt;
    }
    private static String npArr(String payload, String key) {
        String seg = npSeg(payload);
        String pat = "\"" + key + "\":[";
        int k = seg.indexOf(pat);
        if (k < 0) return "[]";
        int st = k + pat.length() - 1;   // at the '['
        int e = seg.indexOf("]", st);
        return (e > st) ? seg.substring(st, e + 1) : "[]";
    }
    private static String npNum(String payload, String key, String dflt) {
        String seg = npSeg(payload);
        String pat = "\"" + key + "\":";
        int k = seg.indexOf(pat);
        if (k < 0) return dflt;
        int st = k + pat.length();
        while (st < seg.length() && (seg.charAt(st)==' '||seg.charAt(st)=='\t')) st++;
        int e = st;
        while (e < seg.length() && "-0123456789.".indexOf(seg.charAt(e)) >= 0) e++;
        String v = seg.substring(st, e).trim();
        return v.isEmpty() ? dflt : v;
    }

    private void writeResponse(Socket c, int code, String contentType, byte[] body) throws Exception {
        writeResponse(c, code, contentType, body, "no-store");
    }
    private void writeResponse(Socket c, int code, String contentType, byte[] body, String cacheControl) throws Exception {
        OutputStream os = c.getOutputStream();
        String status = (code == 200) ? "200 OK" : (code == 404 ? "404 Not Found" : (code + " Status"));
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(status).append("\r\n");
        head.append("Content-Type: ").append(contentType).append("\r\n");
        head.append("Content-Length: ").append(body.length).append("\r\n");
        head.append("Access-Control-Allow-Origin: *\r\n");
        head.append("Cache-Control: ").append(cacheControl == null || cacheControl.isEmpty() ? "no-store" : cacheControl).append("\r\n");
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

    /** Minimal percent-decode for a query value (scene name may be encoded). */
    private static String udec(String s) {
        if (s == null || s.isEmpty()) return "";
        try { return java.net.URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        return bos.toByteArray();
    }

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
