package com.aurawave.music;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 100% Standalone Native YouTube InnerTube Search (Anti-Mix), Playlist Extractor,
 * Preview & Lossless M4A Downloader with instant cancellation support.
 */
public class YouTubeNativeEngine {
    private static final String SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false";
    private static final String BROWSE_URL = "https://www.youtube.com/youtubei/v1/browse?prettyPrint=false";
    private static final String NEXT_URL = "https://www.youtube.com/youtubei/v1/next?prettyPrint=false";
    private static final String PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    private static final String SW_DATA_URL = "https://www.youtube.com/sw.js_data";

    private static volatile String uaWeb = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36";
    private static volatile String webClientVersion = "2.20261201.00.00";
    private static volatile String uaIosProducer = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)";
    private static volatile String iosProducerVersion = "0.147.945";
    private static volatile String uaVisionOs = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15";
    private static volatile String visionOsVersion = "1.02";
    private static volatile String uaAndroid = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip";
    private static volatile String androidVersion = "20.10.38";

    private static volatile String cachedVisitorData = "";
    private static volatile long cachedVisitorAt = 0L;

    private static final Pattern YT_ID_PATTERN = Pattern.compile(
            "(?:v=|youtu\\.be/|shorts/|embed/|live/)([a-zA-Z0-9_-]{11})"
    );
    private static final Pattern YT_LIST_PATTERN = Pattern.compile(
            "[?&]list=([a-zA-Z0-9_-]{10,})"
    );

    // Anti-Mix filter: blocks DJ mixes, megamixes, 1-hour compilations, enganchados, full albums, etc.
    // Word boundary \bmix\b intentionally preserves single-song "Remix" tracks!
    private static final Pattern MIX_TITLE_PATTERN = Pattern.compile(
            "\\b(" +
            "mix|mixes|mixtape|megamix|mega\\s+mix|minimix|mini\\s+mix|dj\\s*mix|" +
            "non\\s*stop|sin\\s+parar|enganchado|enganchados|popurri|medley|" +
            "compilacion|compilation|full\\s+album|album\\s+completo|" +
            "grandes\\s+exitos|mejores\\s+exitos|lo\\s+mejor\\s+de|" +
            "corta\\s+venas|continuado|continuados|sesion\\s+dj|dj\\s+set|" +
            "\\d+\\s*(?:hora|horas|hour|hours|canciones|alabanzas|exitos|temas)|" +
            "vol\\.?\\s*\\d+|volumen\\s*\\d+|" +
            "para\\s+bailar|para\\s+tomar|para\\s+orar|para\\s+limpiar|para\\s+trabajar|" +
            "playlist|recopilacion|maraton|variado|variadas|mixt" +
            ")\\b",
            Pattern.CASE_INSENSITIVE
    );

    public static final long MAX_SINGLE_SONG_SEC = 10 * 60; // 10 minutes max for individual songs

    public interface GenreClassifier {
        String classify(String tags, String title, String artist, String description);
    }

    public interface ProgressCallback {
        void onProgress(int pct);
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    public static class DownloadCancelledException extends Exception {
        public DownloadCancelledException() { super("Descarga detenida por el usuario"); }
    }

    public static class ResolvedTrack {
        public String videoId;
        public String title;
        public String artist;
        public String thumbnail;
        public String genre;
        public long durationSec;
        public String mediaUrl;
        public long contentLength;
        public boolean needsAudioRemux;
        public String userAgent;
    }

    public static class PlaylistResult {
        public String playlistId;
        public String title;
        public JSONArray items;
        public int skippedMixes;
    }

    /** Optional OTA update hook for YouTube InnerTube client versions without reinstalling APK. */
    public static void applyOtaConfig(JSONObject cfg) {
        if (cfg == null) return;
        String v;
        if (!(v = cfg.optString("webClientVersion", "")).isEmpty()) webClientVersion = v;
        if (!(v = cfg.optString("iosProducerVersion", "")).isEmpty()) iosProducerVersion = v;
        if (!(v = cfg.optString("uaIosProducer", "")).isEmpty()) uaIosProducer = v;
        if (!(v = cfg.optString("visionOsVersion", "")).isEmpty()) visionOsVersion = v;
        if (!(v = cfg.optString("uaVisionOs", "")).isEmpty()) uaVisionOs = v;
        if (!(v = cfg.optString("androidVersion", "")).isEmpty()) androidVersion = v;
        if (!(v = cfg.optString("uaAndroid", "")).isEmpty()) uaAndroid = v;
    }

    public static String extractVideoId(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.matches("^[a-zA-Z0-9_-]{11}$")) return s;
        Matcher m = YT_ID_PATTERN.matcher(s);
        if (m.find()) return m.group(1);
        return null;
    }

    public static String extractPlaylistId(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.matches("^(PL|OLAK5uy_|UU|LL|FL|RD)[a-zA-Z0-9_-]{8,}$")) return s;
        Matcher m = YT_LIST_PATTERN.matcher(s);
        if (m.find()) return m.group(1);
        return null;
    }

    private static String stripAccents(String s) {
        if (s == null) return "";
        return Normalizer.normalize(s, Normalizer.Form.NFD)
                .replaceAll("\\p{InCombiningDiacriticalMarks}+", "")
                .toLowerCase()
                .replaceAll("\\s+", " ")
                .trim();
    }

    /**
     * Returns true if a YouTube item is a music mix, DJ session, full album, compilation,
     * live 24/7 stream, or overly long video (>10 min).
     */
    public static boolean isMixOrCompilation(String title, long durationSec) {
        if (durationSec <= 0 || durationSec > MAX_SINGLE_SONG_SEC) {
            return true;
        }
        String norm = stripAccents(title);
        if (norm.isEmpty()) return true;
        if (MIX_TITLE_PATTERN.matcher(norm).find()) {
            return true;
        }
        // Catch "Artist1 / Artist2 / Artist3" or multi-song slash chains over 6 min
        if (durationSec > 420) {
            int slashes = 0;
            for (int i = 0; i < norm.length(); i++) {
                char ch = norm.charAt(i);
                if (ch == '/' || ch == '|') slashes++;
            }
            if (slashes >= 2) return true;
        }
        return false;
    }

    private static synchronized String getVisitorData() {
        long now = System.currentTimeMillis();
        if (!cachedVisitorData.isEmpty() && (now - cachedVisitorAt) < 20 * 60 * 1000L) {
            return cachedVisitorData;
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(SW_DATA_URL).openConnection();
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(12000);
            conn.setRequestProperty("User-Agent", uaWeb);
            int code = conn.getResponseCode();
            if (code >= 200 && code < 300) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                String raw = sb.toString().trim();
                if (raw.startsWith(")]}'")) raw = raw.substring(4).trim();
                JSONArray arr = new JSONArray(raw);
                String vd = arr.getJSONArray(0).getJSONArray(2).getJSONArray(0).getJSONArray(0).getString(13);
                if (vd != null && !vd.isEmpty()) {
                    cachedVisitorData = vd;
                    cachedVisitorAt = now;
                    return vd;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return cachedVisitorData;
    }

    private static JSONObject postJson(String urlStr, JSONObject body, String ua, String clientId, String clientVer, String visitorData) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("User-Agent", ua);
            if (clientId != null && !clientId.isEmpty()) {
                conn.setRequestProperty("X-YouTube-Client-Name", clientId);
            }
            if (clientVer != null && !clientVer.isEmpty()) {
                conn.setRequestProperty("X-YouTube-Client-Version", clientVer);
            }
            if (visitorData != null && !visitorData.isEmpty()) {
                conn.setRequestProperty("X-Goog-Visitor-Id", visitorData);
            }
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            StringBuilder sb = new StringBuilder();
            if (is != null) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
            }
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            return new JSONObject(sb.toString());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static JSONObject buildWebContext() throws Exception {
        JSONObject client = new JSONObject();
        client.put("clientName", "WEB");
        client.put("clientVersion", webClientVersion);
        client.put("hl", "es");
        client.put("gl", "DO");
        JSONObject context = new JSONObject();
        context.put("client", client);
        return context;
    }

    public static JSONArray search(String query, GenreClassifier classifier) throws Exception {
        JSONArray results = new JSONArray();
        String directVid = extractVideoId(query);
        if (directVid != null && (query.startsWith("http://") || query.startsWith("https://"))
                && extractPlaylistId(query) == null) {
            ResolvedTrack rt = resolvePlayer(directVid, classifier);
            JSONObject o = new JSONObject();
            o.put("title", rt.title);
            o.put("artist", rt.artist);
            o.put("videoId", rt.videoId);
            o.put("url", "https://www.youtube.com/watch?v=" + rt.videoId);
            o.put("duration", rt.durationSec);
            o.put("genre", rt.genre);
            o.put("thumbnail", rt.thumbnail);
            results.put(o);
            return results;
        }

        Set<String> seen = new HashSet<>();

        // Pass 1: Standard relevance search (filtering out all mixes & compilations)
        JSONObject body = new JSONObject();
        body.put("context", buildWebContext());
        body.put("query", query);
        JSONObject root = postJson(SEARCH_URL, body, uaWeb, "1", webClientVersion, "");
        collectVideoRenderers(root, results, seen, classifier, 18, true);

        // Pass 2: If YouTube flooded page 1 with 1-hour mixes, pull clean <4 min songs (EgQQARgB)
        if (results.length() < 12) {
            try {
                JSONObject bShort = new JSONObject();
                bShort.put("context", buildWebContext());
                bShort.put("query", query);
                bShort.put("params", "EgQQARgB");
                JSONObject rShort = postJson(SEARCH_URL, bShort, uaWeb, "1", webClientVersion, "");
                collectVideoRenderers(rShort, results, seen, classifier, 18, true);
            } catch (Exception ignored) {}
        }

        // Pass 3: If still fewer than 12 clean songs (e.g. worship songs 4-9 min), pull 4-20 min songs (EgQQARgD)
        if (results.length() < 12) {
            try {
                JSONObject bMed = new JSONObject();
                bMed.put("context", buildWebContext());
                bMed.put("query", query);
                bMed.put("params", "EgQQARgD");
                JSONObject rMed = postJson(SEARCH_URL, bMed, uaWeb, "1", webClientVersion, "");
                collectVideoRenderers(rMed, results, seen, classifier, 18, true);
            } catch (Exception ignored) {}
        }

        return results;
    }

    /**
     * Fetches songs from a YouTube playlist URL or ID (supports 2026 lockupViewModel,
     * legacy playlistVideoRenderer, continuation pagination, and /next fallback for RD mixes).
     */
    public static PlaylistResult fetchPlaylist(String urlOrId, GenreClassifier classifier, boolean skipMixes, int maxItems) throws Exception {
        String listId = extractPlaylistId(urlOrId);
        if (listId == null || listId.isEmpty()) {
            throw new Exception("Enlace de playlist de YouTube no válido");
        }
        int cap = Math.max(1, Math.min(maxItems, 300));
        PlaylistResult pr = new PlaylistResult();
        pr.playlistId = listId;
        pr.title = "Playlist de YouTube";
        pr.items = new JSONArray();
        pr.skippedMixes = 0;

        Set<String> seen = new HashSet<>();
        int[] skippedCounter = new int[]{0};
        String[] titleHolder = new String[]{""};
        String[] nextCont = new String[]{null};

        // 1. Primary: InnerTube browse VL + listId (with continuation pagination)
        try {
            JSONObject body = new JSONObject();
            body.put("context", buildWebContext());
            body.put("browseId", listId.startsWith("VL") ? listId : ("VL" + listId));
            JSONObject root = postJson(BROWSE_URL, body, uaWeb, "1", webClientVersion, "");
            collectPlaylistItems(root, pr.items, seen, classifier, cap, skipMixes, skippedCounter, titleHolder, nextCont);

            int page = 0;
            while (pr.items.length() < cap && nextCont[0] != null && !nextCont[0].isEmpty() && page < 4) {
                String tok = nextCont[0];
                nextCont[0] = null;
                page++;
                JSONObject cBody = new JSONObject();
                cBody.put("context", buildWebContext());
                cBody.put("continuation", tok);
                JSONObject cRoot = postJson(BROWSE_URL, cBody, uaWeb, "1", webClientVersion, "");
                int before = pr.items.length();
                collectPlaylistItems(cRoot, pr.items, seen, classifier, cap, skipMixes, skippedCounter, titleHolder, nextCont);
                if (pr.items.length() == before) break;
            }
        } catch (Exception ignored) {}

        // 2. Fallback: InnerTube /next endpoint (useful for watch?v=...&list=RD... radio playlists)
        if (pr.items.length() == 0) {
            try {
                JSONObject nBody = new JSONObject();
                nBody.put("context", buildWebContext());
                nBody.put("playlistId", listId);
                String vid = extractVideoId(urlOrId);
                if (vid != null && !vid.isEmpty()) nBody.put("videoId", vid);
                JSONObject nRoot = postJson(NEXT_URL, nBody, uaWeb, "1", webClientVersion, "");
                collectPlaylistItems(nRoot, pr.items, seen, classifier, cap, skipMixes, skippedCounter, titleHolder, nextCont);
            } catch (Exception ignored) {}
        }

        if (titleHolder[0] != null && !titleHolder[0].isEmpty()) {
            pr.title = titleHolder[0];
        }
        pr.skippedMixes = skippedCounter[0];
        if (pr.items.length() == 0) {
            throw new Exception("No se encontraron canciones públicas en esa playlist");
        }
        return pr;
    }

    private static void collectPlaylistItems(
            Object node, JSONArray out, Set<String> seen, GenreClassifier classifier,
            int maxItems, boolean skipMixes, int[] skippedCounter,
            String[] titleHolder, String[] nextCont) {
        if (node == null || out.length() >= maxItems) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;

            // Extract playlist title
            if (titleHolder[0].isEmpty()) {
                if (obj.has("playlistHeaderRenderer")) {
                    String t = readRunsText(obj.optJSONObject("playlistHeaderRenderer").optJSONObject("title"));
                    if (!t.isEmpty()) titleHolder[0] = t;
                } else if (obj.has("pageHeaderViewModel")) {
                    JSONObject ph = obj.optJSONObject("pageHeaderViewModel");
                    if (ph != null) {
                        JSONObject dt = ph.optJSONObject("title");
                        if (dt != null && dt.has("dynamicTextViewModel")) {
                            String t = dt.optJSONObject("dynamicTextViewModel")
                                    .optJSONObject("text") != null
                                    ? dt.optJSONObject("dynamicTextViewModel").optJSONObject("text").optString("content", "")
                                    : "";
                            if (!t.isEmpty()) titleHolder[0] = t;
                        }
                    }
                } else if (obj.has("playlistMetadataRenderer")) {
                    String t = obj.optJSONObject("playlistMetadataRenderer").optString("title", "");
                    if (!t.isEmpty()) titleHolder[0] = t;
                } else if (obj.has("playlist")) {
                    JSONObject pl = obj.optJSONObject("playlist");
                    if (pl != null) {
                        String t = pl.optString("title", "");
                        if (!t.isEmpty()) titleHolder[0] = t;
                    }
                }
            }

            // Capture continuation token
            if (nextCont[0] == null && obj.has("continuationCommand")) {
                JSONObject cc = obj.optJSONObject("continuationCommand");
                if (cc != null) {
                    String tok = cc.optString("token", "");
                    if (!tok.isEmpty()) nextCont[0] = tok;
                }
            }

            // Format A (2026 YouTube WEB): lockupViewModel
            if (obj.has("lockupViewModel")) {
                try {
                    JSONObject lv = obj.getJSONObject("lockupViewModel");
                    String ctype = lv.optString("contentType", "");
                    String vid = lv.optString("contentId", "");
                    if (("LOCKUP_CONTENT_TYPE_VIDEO".equals(ctype) || ctype.isEmpty())
                            && vid.length() == 11 && seen.add(vid)) {
                        String title = "";
                        String artist = "";
                        JSONObject meta = lv.optJSONObject("metadata");
                        if (meta != null) {
                            JSONObject lmv = meta.optJSONObject("lockupMetadataViewModel");
                            if (lmv != null) {
                                JSONObject tObj = lmv.optJSONObject("title");
                                if (tObj != null) title = tObj.optString("content", "").trim();
                                JSONObject mm = lmv.optJSONObject("metadata");
                                if (mm != null) {
                                    JSONObject cmv = mm.optJSONObject("contentMetadataViewModel");
                                    if (cmv != null) {
                                        JSONArray rows = cmv.optJSONArray("metadataRows");
                                        if (rows != null && rows.length() > 0) {
                                            JSONObject r0 = rows.optJSONObject(0);
                                            JSONArray parts = r0 != null ? r0.optJSONArray("metadataParts") : null;
                                            if (parts != null && parts.length() > 0) {
                                                JSONObject p0 = parts.optJSONObject(0);
                                                JSONObject txt = p0 != null ? p0.optJSONObject("text") : null;
                                                if (txt != null) artist = txt.optString("content", "").trim();
                                            }
                                        }
                                    }
                                }
                                if (artist.isEmpty()) {
                                    JSONObject img = lmv.optJSONObject("image");
                                    if (img != null && img.has("decoratedAvatarViewModel")) {
                                        String a11y = img.optJSONObject("decoratedAvatarViewModel").optString("a11yLabel", "");
                                        artist = a11y.replaceFirst("(?i)^ir al canal\\s+", "").replaceFirst("(?i)^go to channel\\s+", "").trim();
                                    }
                                }
                            }
                        }
                        long durSec = extractLockupDuration(lv);
                        if (artist.isEmpty()) artist = "YouTube";
                        if (!title.isEmpty()) {
                            if (skipMixes && isMixOrCompilation(title, durSec > 0 ? durSec : 240)) {
                                skippedCounter[0]++;
                            } else {
                                out.put(buildTrackJson(vid, title, artist, durSec, classifier));
                            }
                        }
                    }
                } catch (Exception ignored) {}
                return;
            }

            // Format B: playlistVideoRenderer
            if (obj.has("playlistVideoRenderer")) {
                try {
                    JSONObject vr = obj.getJSONObject("playlistVideoRenderer");
                    String vid = vr.optString("videoId", "");
                    if (vid.length() == 11 && seen.add(vid)) {
                        String title = readRunsText(vr.optJSONObject("title"));
                        String artist = readRunsText(vr.optJSONObject("shortBylineText"));
                        if (artist.isEmpty()) artist = "YouTube";
                        long durSec = parseLongSafe(vr.optString("lengthSeconds", "0"));
                        if (durSec <= 0) durSec = parseDurationSeconds(readRunsText(vr.optJSONObject("lengthText")));
                        if (!title.isEmpty()) {
                            if (skipMixes && isMixOrCompilation(title, durSec > 0 ? durSec : 240)) {
                                skippedCounter[0]++;
                            } else {
                                out.put(buildTrackJson(vid, title, artist, durSec, classifier));
                            }
                        }
                    }
                } catch (Exception ignored) {}
                return;
            }

            // Format C: playlistPanelVideoRenderer (/next endpoint)
            if (obj.has("playlistPanelVideoRenderer")) {
                try {
                    JSONObject vr = obj.getJSONObject("playlistPanelVideoRenderer");
                    String vid = vr.optString("videoId", "");
                    if (vid.length() == 11 && seen.add(vid)) {
                        String title = readRunsText(vr.optJSONObject("title"));
                        String artist = readRunsText(vr.optJSONObject("shortBylineText"));
                        if (artist.isEmpty()) artist = readRunsText(vr.optJSONObject("longBylineText"));
                        if (artist.isEmpty()) artist = "YouTube";
                        long durSec = parseDurationSeconds(readRunsText(vr.optJSONObject("lengthText")));
                        if (!title.isEmpty()) {
                            if (skipMixes && isMixOrCompilation(title, durSec > 0 ? durSec : 240)) {
                                skippedCounter[0]++;
                            } else {
                                out.put(buildTrackJson(vid, title, artist, durSec, classifier));
                            }
                        }
                    }
                } catch (Exception ignored) {}
                return;
            }

            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length() && out.length() < maxItems; i++) {
                    String k = names.optString(i);
                    collectPlaylistItems(obj.opt(k), out, seen, classifier, maxItems, skipMixes, skippedCounter, titleHolder, nextCont);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length() && out.length() < maxItems; i++) {
                collectPlaylistItems(arr.opt(i), out, seen, classifier, maxItems, skipMixes, skippedCounter, titleHolder, nextCont);
            }
        }
    }

    private static long extractLockupDuration(JSONObject lv) {
        try {
            JSONObject ci = lv.optJSONObject("contentImage");
            JSONObject tv = ci != null ? ci.optJSONObject("thumbnailViewModel") : null;
            JSONArray overlays = tv != null ? tv.optJSONArray("overlays") : null;
            if (overlays == null) return 0;
            for (int i = 0; i < overlays.length(); i++) {
                JSONObject ov = overlays.optJSONObject(i);
                JSONObject bot = ov != null ? ov.optJSONObject("thumbnailBottomOverlayViewModel") : null;
                JSONArray badges = bot != null ? bot.optJSONArray("badges") : null;
                if (badges != null) {
                    for (int j = 0; j < badges.length(); j++) {
                        JSONObject b = badges.optJSONObject(j);
                        JSONObject tb = b != null ? b.optJSONObject("thumbnailBadgeViewModel") : null;
                        if (tb != null) {
                            long sec = parseDurationSeconds(tb.optString("text", ""));
                            if (sec > 0) return sec;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private static JSONObject buildTrackJson(String vid, String title, String artist, long durSec, GenreClassifier classifier) throws Exception {
        String thumb = "https://i.ytimg.com/vi/" + vid + "/mqdefault.jpg";
        String genre = classifier != null ? classifier.classify("", title, artist, "") : "Otros";
        JSONObject item = new JSONObject();
        item.put("title", title);
        item.put("artist", artist);
        item.put("videoId", vid);
        item.put("url", "https://www.youtube.com/watch?v=" + vid);
        item.put("duration", durSec);
        item.put("genre", genre);
        item.put("thumbnail", thumb);
        return item;
    }

    private static void collectVideoRenderers(Object node, JSONArray out, Set<String> seen, GenreClassifier classifier, int maxItems, boolean skipMixes) {
        if (node == null || out.length() >= maxItems) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
            // Explicitly ignore YouTube auto-generated Mix/Radio cards
            if (obj.has("radioRenderer") || obj.has("playlistRenderer")) return;

            if (obj.has("videoRenderer")) {
                try {
                    JSONObject vr = obj.getJSONObject("videoRenderer");
                    String vid = vr.optString("videoId", "");
                    if (!vid.isEmpty() && seen.add(vid)) {
                        String title = readRunsText(vr.optJSONObject("title"));
                        String artist = readRunsText(vr.optJSONObject("ownerText"));
                        if (artist.isEmpty()) artist = readRunsText(vr.optJSONObject("longBylineText"));
                        if (artist.isEmpty()) artist = "YouTube";
                        String durTxt = readRunsText(vr.optJSONObject("lengthText"));
                        long durSec = parseDurationSeconds(durTxt);
                        if (!title.isEmpty()) {
                            if (skipMixes && isMixOrCompilation(title, durSec)) {
                                return;
                            }
                            out.put(buildTrackJson(vid, title, artist, durSec, classifier));
                        }
                    }
                } catch (Exception ignored) {}
                return;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length() && out.length() < maxItems; i++) {
                    String k = names.optString(i);
                    collectVideoRenderers(obj.opt(k), out, seen, classifier, maxItems, skipMixes);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length() && out.length() < maxItems; i++) {
                collectVideoRenderers(arr.opt(i), out, seen, classifier, maxItems, skipMixes);
            }
        }
    }

    private static String readRunsText(JSONObject obj) {
        if (obj == null) return "";
        String simple = obj.optString("simpleText", "");
        if (!simple.isEmpty()) return simple;
        JSONArray runs = obj.optJSONArray("runs");
        if (runs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < runs.length(); i++) {
            JSONObject r = runs.optJSONObject(i);
            if (r != null) sb.append(r.optString("text", ""));
        }
        return sb.toString().trim();
    }

    private static long parseDurationSeconds(String text) {
        if (text == null || text.isEmpty() || !text.contains(":")) return 0;
        try {
            String[] parts = text.trim().split(":");
            long sec = 0;
            for (String p : parts) {
                sec = sec * 60 + Long.parseLong(p.replaceAll("[^0-9]", ""));
            }
            return sec;
        } catch (Exception e) {
            return 0;
        }
    }

    private static JSONObject buildClient(String mode, String visitorData) throws Exception {
        JSONObject c = new JSONObject();
        if ("IOS_PRODUCER".equals(mode)) {
            c.put("clientName", "IOS_PRODUCER");
            c.put("clientVersion", iosProducerVersion);
            c.put("deviceMake", "Apple");
            c.put("deviceModel", "iPhone16,2");
            c.put("userAgent", uaIosProducer);
            c.put("osName", "iPhone");
            c.put("osVersion", "18.3.2.22D82");
        } else if ("VISIONOS".equals(mode)) {
            c.put("clientName", "VISIONOS");
            c.put("clientVersion", visionOsVersion);
            c.put("deviceMake", "Apple");
            c.put("deviceModel", "RealityDevice17,1");
            c.put("userAgent", uaVisionOs);
            c.put("osName", "visionOS");
            c.put("osVersion", "26.5.23O471");
        } else {
            c.put("clientName", "ANDROID");
            c.put("clientVersion", androidVersion);
            c.put("androidSdkVersion", 34);
        }
        c.put("hl", "es");
        c.put("gl", "DO");
        if (visitorData != null && !visitorData.isEmpty()) {
            c.put("visitorData", visitorData);
        }
        return c;
    }

    private static ResolvedTrack resolveWithMode(String vid, String mode, String visitorData, GenreClassifier classifier) throws Exception {
        String ua = "IOS_PRODUCER".equals(mode) ? uaIosProducer
                : ("VISIONOS".equals(mode) ? uaVisionOs : uaAndroid);
        String cid = "IOS_PRODUCER".equals(mode) ? "92"
                : ("VISIONOS".equals(mode) ? "101" : "3");
        String cver = "IOS_PRODUCER".equals(mode) ? iosProducerVersion
                : ("VISIONOS".equals(mode) ? visionOsVersion : androidVersion);

        JSONObject context = new JSONObject();
        context.put("client", buildClient(mode, visitorData));

        JSONObject body = new JSONObject();
        body.put("videoId", vid);
        body.put("context", context);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        JSONObject root = postJson(PLAYER_URL, body, ua, cid, cver, visitorData);
        JSONObject playStatus = root.optJSONObject("playabilityStatus");
        String status = playStatus != null ? playStatus.optString("status", "") : "";
        if (!"OK".equalsIgnoreCase(status)) {
            String reason = playStatus != null ? playStatus.optString("reason", "Video no disponible") : "Video no disponible";
            throw new Exception(mode + ": " + reason);
        }

        JSONObject vd = root.optJSONObject("videoDetails");
        ResolvedTrack rt = new ResolvedTrack();
        rt.videoId = vid;
        rt.title = vd != null ? vd.optString("title", "Canción") : "Canción";
        rt.artist = vd != null ? vd.optString("author", "YouTube") : "YouTube";
        rt.durationSec = vd != null ? vd.optLong("lengthSeconds", 0) : 0;
        rt.thumbnail = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
        rt.userAgent = ua;

        StringBuilder tagsSb = new StringBuilder();
        if (vd != null) {
            JSONArray kws = vd.optJSONArray("keywords");
            if (kws != null) {
                for (int i = 0; i < Math.min(kws.length(), 40); i++) {
                    tagsSb.append(kws.optString(i, "")).append(' ');
                }
            }
        }
        String desc = vd != null ? vd.optString("shortDescription", "") : "";
        if (desc.length() > 600) desc = desc.substring(0, 600);
        rt.genre = classifier != null ? classifier.classify(tagsSb.toString(), rt.title, rt.artist, desc) : "Otros";

        JSONObject sd = root.optJSONObject("streamingData");
        if (sd == null) throw new Exception("Sin flujo multimedia disponible");

        // Prioridad 1: Adaptive audio/mp4 (itag 140 AAC M4A directo sin re-codificar)
        JSONArray af = sd.optJSONArray("adaptiveFormats");
        if (af != null) {
            int bestBr = -1;
            for (int i = 0; i < af.length(); i++) {
                JSONObject f = af.optJSONObject(i);
                if (f != null && f.has("url") && f.optString("mimeType", "").contains("audio/mp4")) {
                    int br = f.optInt("bitrate", 0);
                    if (br > bestBr) {
                        bestBr = br;
                        rt.mediaUrl = f.optString("url");
                        rt.contentLength = parseLongSafe(f.optString("contentLength", "0"));
                        rt.needsAudioRemux = false;
                    }
                }
            }
        }

        // Prioridad 2: Progressive MP4 (remux sin pérdida con MediaMuxer)
        if (rt.mediaUrl == null || rt.mediaUrl.isEmpty()) {
            JSONArray fmts = sd.optJSONArray("formats");
            if (fmts != null) {
                for (int i = 0; i < fmts.length(); i++) {
                    JSONObject f = fmts.optJSONObject(i);
                    if (f != null && f.has("url") && f.optString("mimeType", "").contains("mp4")) {
                        rt.mediaUrl = f.optString("url");
                        rt.contentLength = parseLongSafe(f.optString("contentLength", "0"));
                        rt.needsAudioRemux = true;
                        break;
                    }
                }
            }
        }

        if (rt.mediaUrl == null || rt.mediaUrl.isEmpty()) {
            throw new Exception("No se encontró flujo de audio descargable (" + mode + ")");
        }
        return rt;
    }

    private static long parseLongSafe(String s) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return 0L; }
    }

    public static ResolvedTrack resolvePlayer(String videoIdOrUrl, GenreClassifier classifier) throws Exception {
        String vid = extractVideoId(videoIdOrUrl);
        if (vid == null || vid.isEmpty()) throw new Exception("ID de YouTube no válido");

        String visitorData = getVisitorData();
        String[] modes = {"IOS_PRODUCER", "VISIONOS", "ANDROID"};
        Exception lastErr = null;
        for (String mode : modes) {
            try {
                return resolveWithMode(vid, mode, visitorData, classifier);
            } catch (Exception e) {
                lastErr = e;
            }
        }
        throw (lastErr != null) ? lastErr : new Exception("No se pudo resolver el audio de YouTube");
    }

    public static void downloadAndExtractM4a(ResolvedTrack rt, File cacheDir, File outM4aFile, ProgressCallback cb) throws Exception {
        downloadAndExtractM4a(rt, cacheDir, outM4aFile, cb, null);
    }

    /**
     * Descarga el flujo de audio M4A usando descargas segmentadas por Range (512 KB) para evitar
     * throttling y cortes HTTP 403, con cancelación inmediata al pulsar STOP.
     */
    public static void downloadAndExtractM4a(ResolvedTrack rt, File cacheDir, File outM4aFile, ProgressCallback cb, CancelCheck cancelCheck) throws Exception {
        if (cancelCheck != null && cancelCheck.isCancelled()) throw new DownloadCancelledException();
        File tempMp4 = new File(cacheDir, "yt_tmp_" + System.currentTimeMillis() + ".mp4");
        try {
            if (rt.contentLength > 0) {
                downloadChunkedRange(rt.mediaUrl, rt.userAgent, rt.contentLength, tempMp4, cb, cancelCheck);
            } else {
                downloadDirect(rt.mediaUrl, rt.userAgent, tempMp4, cb, cancelCheck);
            }

            if (cancelCheck != null && cancelCheck.isCancelled()) throw new DownloadCancelledException();
            if (cb != null) cb.onProgress(92);

            if (rt.needsAudioRemux) {
                extractAudioTrackLossless(tempMp4, outM4aFile, cancelCheck);
            } else {
                if (!tempMp4.renameTo(outM4aFile)) {
                    copyFile(tempMp4, outM4aFile);
                }
            }
            if (cancelCheck != null && cancelCheck.isCancelled()) {
                if (outM4aFile.exists()) outM4aFile.delete();
                throw new DownloadCancelledException();
            }
            if (cb != null) cb.onProgress(100);
        } catch (DownloadCancelledException dce) {
            if (outM4aFile.exists()) outM4aFile.delete();
            throw dce;
        } finally {
            if (tempMp4.exists()) tempMp4.delete();
        }
    }

    private static void downloadChunkedRange(String mediaUrl, String ua, long totalLen, File outFile, ProgressCallback cb, CancelCheck cancelCheck) throws Exception {
        final long CHUNK = 512L * 1024L;
        long offset = 0;
        int lastPct = -1;
        try (FileOutputStream fos = new FileOutputStream(outFile)) {
            byte[] buf = new byte[32768];
            while (offset < totalLen) {
                if (cancelCheck != null && cancelCheck.isCancelled()) throw new DownloadCancelledException();
                long end = Math.min(offset + CHUNK - 1, totalLen - 1);
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(mediaUrl).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(30000);
                    conn.setInstanceFollowRedirects(true);
                    conn.setRequestProperty("User-Agent", ua);
                    conn.setRequestProperty("Range", "bytes=" + offset + "-" + end);
                    int code = conn.getResponseCode();
                    if (code != 206 && code != 200) {
                        throw new Exception("HTTP " + code);
                    }
                    try (InputStream in = conn.getInputStream()) {
                        long chunkRead = 0;
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            if (cancelCheck != null && cancelCheck.isCancelled()) throw new DownloadCancelledException();
                            fos.write(buf, 0, n);
                            chunkRead += n;
                            offset += n;
                            if (cb != null && totalLen > 0) {
                                int pct = (int) Math.min(88, (offset * 88L) / totalLen);
                                if (pct >= lastPct + 6) {
                                    lastPct = pct;
                                    cb.onProgress(pct);
                                }
                            }
                        }
                        if (chunkRead <= 0) break;
                        if (code == 200) break;
                    }
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }
        }
    }

    private static void downloadDirect(String mediaUrl, String ua, File outFile, ProgressCallback cb, CancelCheck cancelCheck) throws Exception {
        HttpURLConnection conn = null;
        try {
            if (cancelCheck != null && cancelCheck.isCancelled()) throw new DownloadCancelledException();
            conn = (HttpURLConnection) new URL(mediaUrl).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", ua);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            long total = conn.getContentLengthLong();
            try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(outFile)) {
                byte[] buf = new byte[32768];
                long readSum = 0;
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (cancelCheck != null && cancelCheck.isCancelled()) throw new DownloadCancelledException();
                    fos.write(buf, 0, n);
                    readSum += n;
                    if (total > 0 && cb != null) {
                        int pct = (int) Math.min(88, (readSum * 88L) / total);
                        if (pct >= lastPct + 8) {
                            lastPct = pct;
                            cb.onProgress(pct);
                        }
                    }
                }
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void copyFile(File src, File dst) throws Exception {
        try (java.io.FileInputStream in = new java.io.FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[32768];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void extractAudioTrackLossless(File srcMp4, File dstM4a, CancelCheck cancelCheck) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        try {
            extractor.setDataSource(srcMp4.getAbsolutePath());
            int audioTrackIdx = -1;
            MediaFormat audioFormat = null;
            int count = extractor.getTrackCount();
            for (int i = 0; i < count; i++) {
                MediaFormat fmt = extractor.getTrackFormat(i);
                String mime = fmt.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    audioTrackIdx = i;
                    audioFormat = fmt;
                    break;
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) {
                throw new Exception("No se encontró pista de audio AAC");
            }
            extractor.selectTrack(audioTrackIdx);
            muxer = new MediaMuxer(dstM4a.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int dstTrack = muxer.addTrack(audioFormat);
            muxer.start();

            ByteBuffer buffer = ByteBuffer.allocate(512 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int iter = 0;
            while (true) {
                if ((++iter & 63) == 0 && cancelCheck != null && cancelCheck.isCancelled()) {
                    throw new DownloadCancelledException();
                }
                info.offset = 0;
                info.size = extractor.readSampleData(buffer, 0);
                if (info.size < 0) break;
                info.presentationTimeUs = extractor.getSampleTime();
                info.flags = (extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                muxer.writeSampleData(dstTrack, buffer, info);
                extractor.advance();
            }
            muxer.stop();
        } finally {
            try { extractor.release(); } catch (Exception ignored) {}
            if (muxer != null) {
                try { muxer.release(); } catch (Exception ignored) {}
            }
        }
    }
}
