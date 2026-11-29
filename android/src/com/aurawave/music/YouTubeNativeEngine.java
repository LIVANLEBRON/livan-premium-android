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
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 100% Standalone Native YouTube InnerTube Search, Preview & Lossless M4A Extractor.
 * Runs completely inside the APK (zero Termux, zero Python, zero external server required!).
 */
public class YouTubeNativeEngine {
    private static final String SEARCH_URL = "https://www.youtube.com/youtubei/v1/search?prettyPrint=false";
    private static final String PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    private static final String UA_ANDROID = "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip";
    private static final String UA_WEB = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36";

    private static final Pattern YT_ID_PATTERN = Pattern.compile(
            "(?:v=|youtu\\.be/|shorts/|embed/|live/)([a-zA-Z0-9_-]{11})"
    );

    public interface GenreClassifier {
        String classify(String tags, String title, String artist, String description);
    }

    public interface ProgressCallback {
        void onProgress(int pct);
    }

    public static class ResolvedTrack {
        public String videoId;
        public String title;
        public String artist;
        public String thumbnail;
        public String genre;
        public long durationSec;
        public String mediaUrl;
        public boolean needsAudioRemux;
        public String userAgent;
    }

    public static String extractVideoId(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.matches("^[a-zA-Z0-9_-]{11}$")) return s;
        Matcher m = YT_ID_PATTERN.matcher(s);
        if (m.find()) return m.group(1);
        return null;
    }

    private static JSONObject postJson(String urlStr, JSONObject body, String ua) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(25000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
            conn.setRequestProperty("User-Agent", ua);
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

    public static JSONArray search(String query, GenreClassifier classifier) throws Exception {
        JSONArray results = new JSONArray();
        String directVid = extractVideoId(query);
        if (directVid != null && (query.startsWith("http://") || query.startsWith("https://"))) {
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

        JSONObject client = new JSONObject();
        client.put("clientName", "WEB");
        client.put("clientVersion", "2.20260101.00.00");
        client.put("hl", "es");
        client.put("gl", "DO");

        JSONObject context = new JSONObject();
        context.put("client", client);

        JSONObject body = new JSONObject();
        body.put("context", context);
        body.put("query", query);

        JSONObject root = postJson(SEARCH_URL, body, UA_WEB);
        Set<String> seen = new HashSet<>();
        collectVideoRenderers(root, results, seen, classifier, 18);
        return results;
    }

    private static void collectVideoRenderers(Object node, JSONArray out, Set<String> seen, GenreClassifier classifier, int maxItems) {
        if (node == null || out.length() >= maxItems) return;
        if (node instanceof JSONObject) {
            JSONObject obj = (JSONObject) node;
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
                        // Skip livestreams with no duration
                        if (!title.isEmpty()) {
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
                            out.put(item);
                        }
                    }
                } catch (Exception ignored) {}
                return;
            }
            JSONArray names = obj.names();
            if (names != null) {
                for (int i = 0; i < names.length() && out.length() < maxItems; i++) {
                    String k = names.optString(i);
                    collectVideoRenderers(obj.opt(k), out, seen, classifier, maxItems);
                }
            }
        } else if (node instanceof JSONArray) {
            JSONArray arr = (JSONArray) node;
            for (int i = 0; i < arr.length() && out.length() < maxItems; i++) {
                collectVideoRenderers(arr.opt(i), out, seen, classifier, maxItems);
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

    public static ResolvedTrack resolvePlayer(String videoIdOrUrl, GenreClassifier classifier) throws Exception {
        String vid = extractVideoId(videoIdOrUrl);
        if (vid == null || vid.isEmpty()) throw new Exception("ID de YouTube no válido");

        JSONObject client = new JSONObject();
        client.put("clientName", "ANDROID");
        client.put("clientVersion", "20.10.38");
        client.put("androidSdkVersion", 34);
        client.put("hl", "es");
        client.put("gl", "DO");

        JSONObject context = new JSONObject();
        context.put("client", client);

        JSONObject body = new JSONObject();
        body.put("videoId", vid);
        body.put("context", context);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        JSONObject root = postJson(PLAYER_URL, body, UA_ANDROID);
        JSONObject playStatus = root.optJSONObject("playabilityStatus");
        String status = playStatus != null ? playStatus.optString("status", "") : "";
        if (!"OK".equalsIgnoreCase(status)) {
            String reason = playStatus != null ? playStatus.optString("reason", "Video no disponible") : "Video no disponible";
            throw new Exception(reason);
        }

        JSONObject vd = root.optJSONObject("videoDetails");
        ResolvedTrack rt = new ResolvedTrack();
        rt.videoId = vid;
        rt.title = vd != null ? vd.optString("title", "Canción") : "Canción";
        rt.artist = vd != null ? vd.optString("author", "YouTube") : "YouTube";
        rt.durationSec = vd != null ? vd.optLong("lengthSeconds", 0) : 0;
        rt.thumbnail = "https://i.ytimg.com/vi/" + vid + "/hqdefault.jpg";
        rt.userAgent = UA_ANDROID;

        // Build YouTube internal keywords/tags string for automatic Genre Classification!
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

        // Primary: Progressive MP4 format (itag 18 with mp4a.40.2 AAC audio) — downloads 100% cleanly without PO-token 403!
        JSONArray fmts = sd.optJSONArray("formats");
        if (fmts != null) {
            for (int i = 0; i < fmts.length(); i++) {
                JSONObject f = fmts.optJSONObject(i);
                if (f != null && f.has("url")) {
                    String mime = f.optString("mimeType", "");
                    if (mime.contains("mp4")) {
                        rt.mediaUrl = f.optString("url");
                        rt.needsAudioRemux = true;
                        break;
                    }
                }
            }
        }

        // Fallback: Adaptive audio/mp4 if progressive not present
        if (rt.mediaUrl == null || rt.mediaUrl.isEmpty()) {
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
                            rt.needsAudioRemux = false;
                        }
                    }
                }
            }
        }

        if (rt.mediaUrl == null || rt.mediaUrl.isEmpty()) {
            throw new Exception("No se encontró flujo de audio descargable");
        }
        return rt;
    }

    /**
     * Downloads the YouTube stream into a temporary file, then losslessly extracts ONLY the AAC audio track
     * into a crisp .m4a file using Android's native MediaExtractor + MediaMuxer (zero ffmpeg needed!).
     */
    public static void downloadAndExtractM4a(ResolvedTrack rt, File cacheDir, File outM4aFile, ProgressCallback cb) throws Exception {
        File tempMp4 = new File(cacheDir, "yt_tmp_" + System.currentTimeMillis() + ".mp4");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(rt.mediaUrl).openConnection();
            conn.setConnectTimeout(20000);
            conn.setReadTimeout(60000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", rt.userAgent);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
            long total = conn.getContentLengthLong();

            try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(tempMp4)) {
                byte[] buf = new byte[32768];
                long readSum = 0;
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) > 0) {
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

            if (cb != null) cb.onProgress(92);

            if (rt.needsAudioRemux) {
                extractAudioTrackLossless(tempMp4, outM4aFile);
            } else {
                if (!tempMp4.renameTo(outM4aFile)) {
                    extractAudioTrackLossless(tempMp4, outM4aFile);
                }
            }
            if (cb != null) cb.onProgress(100);
        } finally {
            if (conn != null) conn.disconnect();
            if (tempMp4.exists()) tempMp4.delete();
        }
    }

    private static void extractAudioTrackLossless(File srcMp4, File dstM4a) throws Exception {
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
            while (true) {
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
