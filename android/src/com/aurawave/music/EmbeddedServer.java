package com.aurawave.music;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Size;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Servidor HTTP/1.1 completo integrado dentro de LIVAN PREMIUM APK.
 * Comparte TODA la app por Wi-Fi a cualquier celular o PC sin instalar nada:
 *  - Interfaz web de lujo (LIVAN PREMIUM Web)
 *  - Biblioteca completa con portadas reales (/api/cover/:id)
 *  - Streaming con soporte HTTP Range 206 (/api/stream/:id)
 *  - Descarga directa al celular visitante (/api/download/:id)
 *  - Búsqueda, streaming y descarga M4A de YouTube para cualquier visitante (/api/yt/*)
 *  - Subida de música desde otros dispositivos (/api/upload)
 */
public class EmbeddedServer {
    public interface LibraryProvider {
        JSONArray getTracksJson();
        void onNewTrackUploaded(String fileName);
    }

    private final Context ctx;
    private final int port;
    private final LibraryProvider provider;
    private final File coversDir;
    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private byte[] cachedWebHtml = null;
    private byte[] cachedLogoPng = null;

    public EmbeddedServer(Context ctx, int port, LibraryProvider provider) {
        this.ctx = ctx.getApplicationContext();
        this.port = port;
        this.provider = provider;
        this.coversDir = new File(this.ctx.getFilesDir(), "covers");
        if (!coversDir.exists()) coversDir.mkdirs();
    }

    public synchronized boolean start() {
        if (running) return true;
        try {
            serverSocket = new ServerSocket(port);
            running = true;
            pool = Executors.newCachedThreadPool();
            pool.execute(this::acceptLoop);
            return true;
        } catch (Exception e) {
            running = false;
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (Exception ignored) {}
            serverSocket = null;
        }
        if (pool != null) {
            pool.shutdownNow();
            pool = null;
        }
    }

    public boolean isRunning() { return running; }
    public int getPort() { return port; }

    public static String getLanIp() {
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }

    private void acceptLoop() {
        while (running && serverSocket != null && !serverSocket.isClosed()) {
            try {
                Socket client = serverSocket.accept();
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(client));
                }
            } catch (Exception ignored) {
                if (!running) break;
            }
        }
    }

    private Map<String, String> parseQuery(String fullTarget) {
        Map<String, String> map = new HashMap<>();
        int qIdx = fullTarget.indexOf('?');
        if (qIdx < 0 || qIdx + 1 >= fullTarget.length()) return map;
        String qs = fullTarget.substring(qIdx + 1);
        for (String pair : qs.split("&")) {
            int eq = pair.indexOf('=');
            try {
                if (eq > 0) {
                    String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                    String v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                    map.put(k, v);
                } else if (!pair.isEmpty()) {
                    map.put(URLDecoder.decode(pair, "UTF-8"), "");
                }
            } catch (Exception ignored) {}
        }
        return map;
    }

    private byte[] readAssetBytes(String assetPath) throws IOException {
        try (InputStream is = ctx.getAssets().open(assetPath);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(45000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String fullTarget = parts[1];
            String path = fullTarget.contains("?") ? fullTarget.substring(0, fullTarget.indexOf('?')) : fullTarget;
            Map<String, String> query = parseQuery(fullTarget);

            Map<String, String> headers = new HashMap<>();
            String hline;
            while ((hline = readLine(in)) != null && !hline.isEmpty()) {
                int idx = hline.indexOf(':');
                if (idx > 0) {
                    headers.put(hline.substring(0, idx).trim().toLowerCase(), hline.substring(idx + 1).trim());
                }
            }

            if ("OPTIONS".equals(method)) {
                sendText(out, 204, "text/plain", "");
                return;
            }

            // 1. Página principal web de lujo (prioriza actualización OTA si existe)
            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                byte[] html = null;
                File otaWeb = new File(ctx.getFilesDir(), "ota/web_client.html");
                if (otaWeb.exists() && otaWeb.length() > 1000) {
                    try (FileInputStream fis = new FileInputStream(otaWeb);
                         ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
                        html = bos.toByteArray();
                    } catch (Exception ignored) {}
                }
                if (html == null) {
                    if (cachedWebHtml == null) {
                        cachedWebHtml = readAssetBytes("www/web_client.html");
                    }
                    html = cachedWebHtml;
                }
                sendBytes(out, 200, "text/html; charset=utf-8", html, null);
                return;
            }

            if ("GET".equals(method) && "/logo.png".equals(path)) {
                if (cachedLogoPng == null) {
                    cachedLogoPng = readAssetBytes("www/logo.png");
                }
                sendBytes(out, 200, "image/png", cachedLogoPng, "public, max-age=86400");
                return;
            }

            // 2. Estado / Salud
            if ("GET".equals(method) && "/api/health".equals(path)) {
                JSONArray tracks = provider.getTracksJson();
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("name", "LIVAN PREMIUM Web Server");
                o.put("ip", getLanIp());
                o.put("port", port);
                o.put("total", tracks.length());
                sendText(out, 200, "application/json; charset=utf-8", o.toString());
                return;
            }

            // 3. Biblioteca completa
            if ("GET".equals(method) && "/api/tracks".equals(path)) {
                JSONArray tracks = provider.getTracksJson();
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("total", tracks.length());
                o.put("tracks", tracks);
                sendText(out, 200, "application/json; charset=utf-8", o.toString());
                return;
            }

            // 4. Portada real de cada canción (caché -> embebida -> thumbnail -> iTunes)
            if ("GET".equals(method) && path.startsWith("/api/cover/")) {
                String id = URLDecoder.decode(path.substring("/api/cover/".length()), "UTF-8");
                byte[] jpg = resolveCoverBytes(id);
                if (jpg != null && jpg.length > 200) {
                    sendBytes(out, 200, "image/jpeg", jpg, "public, max-age=86400");
                } else {
                    sendText(out, 404, "text/plain", "No cover");
                }
                return;
            }

            // 5. Streaming con Range 206 o descarga directa de biblioteca local
            if ("GET".equals(method) && (path.startsWith("/api/stream/") || path.startsWith("/api/download/"))) {
                boolean asDl = path.startsWith("/api/download/");
                String id = URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1), "UTF-8");
                JSONObject found = findTrackById(id);
                if (found == null) {
                    sendText(out, 404, "application/json", "{\"ok\":false,\"error\":\"No encontrada\"}");
                    return;
                }
                serveTrack(out, found, asDl, headers.get("range"));
                return;
            }

            // 6. YouTube: buscar música desde cualquier celular conectado
            if ("GET".equals(method) && "/api/yt/search".equals(path)) {
                String q = query.getOrDefault("q", "").trim();
                if (q.isEmpty()) {
                    sendText(out, 400, "application/json", "{\"ok\":false,\"error\":\"Falta búsqueda\"}");
                    return;
                }
                try {
                    JSONArray res = YouTubeNativeEngine.search(q, MainActivity::classifyLocalGenre);
                    JSONObject o = new JSONObject();
                    o.put("ok", true);
                    o.put("results", res);
                    sendText(out, 200, "application/json; charset=utf-8", o.toString());
                } catch (Exception e) {
                    sendText(out, 500, "application/json; charset=utf-8",
                            new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())).toString());
                }
                return;
            }

            // 7. YouTube: streaming en vivo proxeado al celular visitante
            if ("GET".equals(method) && "/api/yt/stream".equals(path)) {
                String vid = query.getOrDefault("id", "").trim();
                if (vid.isEmpty()) {
                    sendText(out, 400, "text/plain", "Falta id");
                    return;
                }
                try {
                    YouTubeNativeEngine.ResolvedTrack rt = YouTubeNativeEngine.resolvePlayer(vid, MainActivity::classifyLocalGenre);
                    proxyRemoteAudio(out, rt.mediaUrl, rt.userAgent, headers.get("range"));
                } catch (Exception e) {
                    sendText(out, 500, "text/plain", "Error stream: " + e.getMessage());
                }
                return;
            }

            // 8. YouTube: descargar M4A directo al celular del visitante
            if ("GET".equals(method) && "/api/yt/download".equals(path)) {
                String vid = query.getOrDefault("id", "").trim();
                String customName = query.getOrDefault("name", "").trim();
                if (vid.isEmpty()) {
                    sendText(out, 400, "text/plain", "Falta id");
                    return;
                }
                File tmpM4a = new File(ctx.getCacheDir(), "web_yt_" + System.currentTimeMillis() + ".m4a");
                try {
                    YouTubeNativeEngine.ResolvedTrack rt = YouTubeNativeEngine.resolvePlayer(vid, MainActivity::classifyLocalGenre);
                    YouTubeNativeEngine.downloadAndExtractM4a(rt, ctx.getCacheDir(), tmpM4a, null);
                    String baseName = !customName.isEmpty() ? customName : (rt.title + " - " + rt.artist);
                    String safeName = baseName.replaceAll("[^a-zA-Z0-9._\\- ()áéíóúÁÉÍÓÚñÑ]", "_").trim();
                    if (safeName.isEmpty()) safeName = "cancion";
                    if (!safeName.toLowerCase().endsWith(".m4a")) safeName += ".m4a";
                    serveLocalFile(out, tmpM4a, "audio/mp4", safeName, true, null);
                } catch (Exception e) {
                    sendText(out, 500, "text/plain", "Error descargando: " + e.getMessage());
                } finally {
                    if (tmpM4a.exists()) tmpM4a.delete();
                }
                return;
            }

            // 9. YouTube: guardar canción también en el celular anfitrión
            if ("POST".equals(method) && "/api/yt/save_host".equals(path)) {
                String vid = query.getOrDefault("id", "").trim();
                String customName = query.getOrDefault("name", "").trim();
                if (vid.isEmpty()) {
                    sendText(out, 400, "application/json", "{\"ok\":false,\"error\":\"Falta id\"}");
                    return;
                }
                File tmpM4a = new File(ctx.getCacheDir(), "host_yt_" + System.currentTimeMillis() + ".m4a");
                try {
                    YouTubeNativeEngine.ResolvedTrack rt = YouTubeNativeEngine.resolvePlayer(vid, MainActivity::classifyLocalGenre);
                    YouTubeNativeEngine.downloadAndExtractM4a(rt, ctx.getCacheDir(), tmpM4a, null);
                    String baseName = !customName.isEmpty() ? customName : (rt.title + " - " + rt.artist);
                    String safe = baseName.replaceAll("[^a-zA-Z0-9._\\- ()áéíóúÁÉÍÓÚñÑ]", "_").trim();
                    if (!safe.toLowerCase().endsWith(".m4a")) safe += ".m4a";
                    try (FileInputStream fis = new FileInputStream(tmpM4a)) {
                        saveUploadedStream(fis, tmpM4a.length(), safe);
                    }
                    provider.onNewTrackUploaded(safe);
                    sendText(out, 200, "application/json; charset=utf-8",
                            new JSONObject().put("ok", true).put("fileName", safe).toString());
                } catch (Exception e) {
                    sendText(out, 500, "application/json; charset=utf-8",
                            new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())).toString());
                } finally {
                    if (tmpM4a.exists()) tmpM4a.delete();
                }
                return;
            }

            // 10. Subir audio desde otro dispositivo al celular anfitrión
            if ("POST".equals(method) && "/api/upload".equals(path)) {
                long contentLen = 0;
                try { contentLen = Long.parseLong(headers.getOrDefault("content-length", "0")); } catch (Exception ignored) {}
                String rawName = headers.getOrDefault("x-filename", "cancion_" + System.currentTimeMillis() + ".mp3");
                try { rawName = URLDecoder.decode(rawName, "UTF-8"); } catch (Exception ignored) {}
                if (contentLen <= 0 || contentLen > 120L * 1024L * 1024L) {
                    sendText(out, 400, "application/json", "{\"ok\":false,\"error\":\"Tamaño inválido\"}");
                    return;
                }
                String savedName = saveUploadedStream(in, contentLen, rawName);
                provider.onNewTrackUploaded(savedName);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("fileName", savedName);
                sendText(out, 200, "application/json; charset=utf-8", o.toString());
                return;
            }

            sendText(out, 404, "application/json", "{\"ok\":false,\"error\":\"Ruta no encontrada\"}");
        } catch (Exception ignored) {}
    }

    private JSONObject findTrackById(String id) {
        JSONArray tracks = provider.getTracksJson();
        for (int i = 0; i < tracks.length(); i++) {
            JSONObject t = tracks.optJSONObject(i);
            if (t != null && id.equals(t.optString("id"))) return t;
        }
        return null;
    }

    private byte[] resolveCoverBytes(String trackId) {
        try {
            String safe = trackId.replaceAll("[^a-zA-Z0-9_-]", "_");
            File cacheFile = new File(coversDir, safe + ".jpg");
            if (cacheFile.exists() && cacheFile.length() > 300) {
                return readFileBytes(cacheFile);
            }
            JSONObject track = findTrackById(trackId);
            if (track == null) return null;
            String uriStr = track.optString("uri", "");
            byte[] jpg = null;

            if (Build.VERSION.SDK_INT >= 29 && uriStr.startsWith("content://")) {
                try {
                    Bitmap thumb = ctx.getContentResolver().loadThumbnail(Uri.parse(uriStr), new Size(300, 300), null);
                    jpg = bitmapToJpeg(thumb);
                } catch (Exception ignored) {}
            }
            if (jpg == null && !uriStr.isEmpty() && !uriStr.startsWith("http")) {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    if (uriStr.startsWith("content://")) mmr.setDataSource(ctx, Uri.parse(uriStr));
                    else mmr.setDataSource(uriStr);
                    byte[] raw = mmr.getEmbeddedPicture();
                    if (raw != null && raw.length > 0) {
                        jpg = bitmapToJpeg(BitmapFactory.decodeByteArray(raw, 0, raw.length));
                    }
                } catch (Exception ignored) {
                } finally {
                    try { mmr.release(); } catch (Exception ignored) {}
                }
            }
            if (jpg != null && jpg.length > 300) {
                try (FileOutputStream fos = new FileOutputStream(cacheFile)) { fos.write(jpg); } catch (Exception ignored) {}
            }
            return jpg;
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] bitmapToJpeg(Bitmap bmp) {
        if (bmp == null) return null;
        try {
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, 300, 300, true);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 82, baos);
            if (scaled != bmp) scaled.recycle();
            bmp.recycle();
            return baos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private byte[] readFileBytes(File f) {
        try (FileInputStream fis = new FileInputStream(f); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) baos.write(buf, 0, n);
            return baos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private String inferMimeAndExt(JSONObject track, String[] extOut) {
        String fp = track.optString("filePath", track.optString("uri", "")).toLowerCase();
        String q = track.optString("quality", "").toLowerCase();
        if (fp.endsWith(".m4a") || fp.endsWith(".aac") || q.contains("aac") || q.contains("m4a")) {
            extOut[0] = ".m4a"; return "audio/mp4";
        }
        if (fp.endsWith(".flac") || q.contains("flac")) { extOut[0] = ".flac"; return "audio/flac"; }
        if (fp.endsWith(".ogg") || fp.endsWith(".opus")) { extOut[0] = ".ogg"; return "audio/ogg"; }
        if (fp.endsWith(".wav")) { extOut[0] = ".wav"; return "audio/wav"; }
        extOut[0] = ".mp3";
        return "audio/mpeg";
    }

    private void serveTrack(OutputStream out, JSONObject track, boolean asDownload, String rangeHeader) throws IOException {
        String uriStr = track.optString("uri", "");
        String[] extOut = new String[]{".mp3"};
        String mime = inferMimeAndExt(track, extOut);
        String cleanTitle = track.optString("title", "audio").replaceAll("[^a-zA-Z0-9._\\- ()áéíóúÁÉÍÓÚñÑ]", "_").trim();
        String dlFileName = cleanTitle + extOut[0];

        if (!uriStr.startsWith("content://")) {
            File f = new File(uriStr);
            if (!f.exists()) {
                sendText(out, 404, "text/plain", "Archivo no encontrado");
                return;
            }
            serveLocalFile(out, f, mime, dlFileName, asDownload, rangeHeader);
            return;
        }

        // Content URI con soporte HTTP 206 Range via ParcelFileDescriptor
        Uri uri = Uri.parse(uriStr);
        try (ParcelFileDescriptor pfd = ctx.getContentResolver().openFileDescriptor(uri, "r")) {
            if (pfd == null) {
                sendText(out, 404, "text/plain", "No accesible");
                return;
            }
            long totalLen = pfd.getStatSize();
            try (FileInputStream fis = new FileInputStream(pfd.getFileDescriptor())) {
                streamWithRange(out, fis, totalLen, mime, dlFileName, asDownload, rangeHeader);
            }
        } catch (Exception e) {
            try (InputStream src = ctx.getContentResolver().openInputStream(uri)) {
                if (src == null) { sendText(out, 404, "text/plain", "No accesible"); return; }
                StringBuilder hdr = new StringBuilder();
                hdr.append("HTTP/1.1 200 OK\r\nAccess-Control-Allow-Origin: *\r\nContent-Type: ").append(mime).append("\r\n");
                if (asDownload) hdr.append("Content-Disposition: attachment; filename=\"").append(dlFileName).append("\"\r\n");
                hdr.append("Connection: close\r\n\r\n");
                out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
                byte[] buf = new byte[16384];
                int n;
                while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
                out.flush();
            }
        }
    }

    private void serveLocalFile(OutputStream out, File f, String mime, String dlName, boolean asDownload, String rangeHeader) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            streamWithRange(out, fis, f.length(), mime, dlName, asDownload, rangeHeader);
        }
    }

    private void streamWithRange(OutputStream out, FileInputStream fis, long totalLen, String mime, String dlName, boolean asDownload, String rangeHeader) throws IOException {
        long start = 0;
        long end = totalLen > 0 ? totalLen - 1 : -1;
        boolean isPartial = false;

        if (!asDownload && rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLen > 0) {
            String spec = rangeHeader.substring(6).split(",")[0].trim();
            int dash = spec.indexOf('-');
            if (dash >= 0) {
                String sPart = spec.substring(0, dash).trim();
                String ePart = spec.substring(dash + 1).trim();
                try {
                    if (!sPart.isEmpty()) start = Long.parseLong(sPart);
                    if (!ePart.isEmpty()) end = Long.parseLong(ePart);
                    if (start < 0) start = 0;
                    if (end >= totalLen || end < start) end = totalLen - 1;
                    isPartial = true;
                } catch (Exception ignored) {
                    start = 0;
                    end = totalLen - 1;
                }
            }
        }

        if (start > 0) {
            fis.getChannel().position(start);
        }
        long toSend = (totalLen > 0 && end >= start) ? (end - start + 1) : -1;

        StringBuilder hdr = new StringBuilder();
        hdr.append(isPartial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        hdr.append("Access-Control-Allow-Origin: *\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Content-Type: ").append(mime).append("\r\n");
        if (toSend >= 0) hdr.append("Content-Length: ").append(toSend).append("\r\n");
        if (isPartial && totalLen > 0) {
            hdr.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(totalLen).append("\r\n");
        }
        if (asDownload) {
            hdr.append("Content-Disposition: attachment; filename=\"").append(dlName).append("\"\r\n");
        }
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));

        byte[] buf = new byte[32768];
        if (toSend >= 0) {
            long rem = toSend;
            while (rem > 0) {
                int n = fis.read(buf, 0, (int) Math.min(buf.length, rem));
                if (n <= 0) break;
                out.write(buf, 0, n);
                rem -= n;
            }
        } else {
            int n;
            while ((n = fis.read(buf)) > 0) out.write(buf, 0, n);
        }
        out.flush();
    }

    private void proxyRemoteAudio(OutputStream out, String remoteUrl, String ua, String rangeHeader) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(remoteUrl).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", (ua != null && !ua.isEmpty()) ? ua : "Mozilla/5.0");
            if (rangeHeader != null && !rangeHeader.isEmpty()) {
                conn.setRequestProperty("Range", rangeHeader);
            }
            int code = conn.getResponseCode();
            String ct = conn.getContentType();
            if (ct == null || ct.isEmpty()) ct = "audio/mp4";
            long cl = conn.getContentLengthLong();
            String cr = conn.getHeaderField("Content-Range");

            StringBuilder hdr = new StringBuilder();
            hdr.append("HTTP/1.1 ").append(code).append(code == 206 ? " Partial Content\r\n" : " OK\r\n");
            hdr.append("Access-Control-Allow-Origin: *\r\n");
            hdr.append("Accept-Ranges: bytes\r\n");
            hdr.append("Content-Type: ").append(ct).append("\r\n");
            if (cl > 0) hdr.append("Content-Length: ").append(cl).append("\r\n");
            if (cr != null && !cr.isEmpty()) hdr.append("Content-Range: ").append(cr).append("\r\n");
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));

            try (InputStream is = conn.getInputStream()) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String saveUploadedStream(InputStream in, long totalBytes, String rawName) throws IOException {
        String safe = rawName.replaceAll("[^a-zA-Z0-9._\\- ()áéíóúÁÉÍÓÚñÑ]", "_").trim();
        if (safe.isEmpty()) safe = "pista_" + System.currentTimeMillis() + ".mp3";
        if (!safe.contains(".")) safe += ".mp3";
        String low = safe.toLowerCase();
        String mime = low.endsWith(".m4a") ? "audio/mp4"
                : low.endsWith(".flac") ? "audio/flac"
                : low.endsWith(".ogg") || low.endsWith(".opus") ? "audio/ogg"
                : low.endsWith(".wav") ? "audio/wav" : "audio/mpeg";

        boolean saved = false;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                ContentResolver r = ctx.getContentResolver();
                ContentValues v = new ContentValues();
                v.put(MediaStore.Audio.Media.DISPLAY_NAME, safe);
                v.put(MediaStore.Audio.Media.MIME_TYPE, mime);
                v.put(MediaStore.Audio.Media.IS_MUSIC, 1);
                v.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/AuraWave");
                v.put(MediaStore.Audio.Media.IS_PENDING, 1);
                Uri u = r.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
                if (u != null) {
                    try (OutputStream os = r.openOutputStream(u)) {
                        copyExact(in, os, totalBytes);
                    }
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                    r.update(u, done, null, null);
                    saved = true;
                }
            } catch (Exception ignored) {}
        }

        if (!saved) {
            File dir = ctx.getExternalFilesDir(Environment.DIRECTORY_MUSIC);
            if (dir != null) {
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, safe);
                try (FileOutputStream fos = new FileOutputStream(f)) {
                    copyExact(in, fos, totalBytes);
                }
                MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()}, null, null);
            }
        }
        return safe;
    }

    private void copyExact(InputStream in, OutputStream out, long remaining) throws IOException {
        byte[] buf = new byte[16384];
        while (remaining > 0) {
            int want = (int) Math.min(buf.length, remaining);
            int n = in.read(buf, 0, want);
            if (n <= 0) break;
            out.write(buf, 0, n);
            remaining -= n;
        }
        out.flush();
    }

    private String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        return baos.toString("UTF-8");
    }

    private void sendBytes(OutputStream out, int code, String contentType, byte[] data, String cacheControl) throws IOException {
        String status = code == 200 ? "OK" : code == 204 ? "No Content" : code == 400 ? "Bad Request" : "Not Found";
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(code).append(" ").append(status).append("\r\n");
        hdr.append("Access-Control-Allow-Origin: *\r\n");
        hdr.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        hdr.append("Access-Control-Allow-Headers: Content-Type, X-Filename\r\n");
        hdr.append("Content-Type: ").append(contentType).append("\r\n");
        if (cacheControl != null) hdr.append("Cache-Control: ").append(cacheControl).append("\r\n");
        hdr.append("Content-Length: ").append(data.length).append("\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        if (data.length > 0) out.write(data);
        out.flush();
    }

    private void sendText(OutputStream out, int code, String contentType, String body) throws IOException {
        sendBytes(out, code, contentType, body.getBytes(StandardCharsets.UTF_8), null);
    }
}
