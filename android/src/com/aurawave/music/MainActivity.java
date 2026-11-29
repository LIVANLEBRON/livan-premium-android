package com.aurawave.music;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.IntentSender;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.Icon;
import android.media.AudioManager;
import android.media.MediaMetadataRetriever;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_PERMS = 404;
    private static final int REQ_DELETE_TRACK = 505;
    private static final Set<String> SUPPORTED_EXTS = new HashSet<>(Arrays.asList(
            ".mp3", ".m4a", ".aac", ".flac", ".wav", ".ogg", ".opus", ".wma", ".aiff", ".alac", ".mid", ".midi", ".mka"
    ));

    private WebView webView;
    private SharedPreferences prefs;
    private int statusBarInsetPx = 0;
    private int navBarInsetPx = 0;
    private final Map<String, String> artMemCache = Collections.synchronizedMap(new HashMap<>());
    private final Set<String> artInFlight = Collections.synchronizedSet(new HashSet<>());
    private final ExecutorService artPool = Executors.newFixedThreadPool(4);
    private File coversDir;
    private volatile JSONArray lastScannedTracks = new JSONArray();
    private volatile String pendingDeleteTrackId = null;
    private volatile boolean pageLoaded = false;
    private volatile String pendingShortcutAction = null;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        prefs = getSharedPreferences("aurawave_prefs", MODE_PRIVATE);
        coversDir = new File(getFilesDir(), "covers");
        if (!coversDir.exists()) coversDir.mkdirs();

        Window w = getWindow();
        w.getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );

        startService(new Intent(this, MusicService.class));

        webView = new WebView(this);
        webView.setOnApplyWindowInsetsListener((v, insets) -> {
            statusBarInsetPx = insets.getSystemWindowInsetTop();
            navBarInsetPx = insets.getSystemWindowInsetBottom();
            float density = getResources().getDisplayMetrics().density;
            int topDp = Math.round(statusBarInsetPx / density);
            int botDp = Math.round(navBarInsetPx / density);
            evalJs("window.__setSafeInsets && window.__setSafeInsets(" + topDp + "," + botDp + ");");
            return insets;
        });
        setContentView(webView);

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowFileAccessFromFileURLs(true);
        ws.setAllowUniversalAccessFromFileURLs(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        ws.setMediaPlaybackRequiresUserGesture(false);

        webView.setBackgroundColor(0xFF08080A);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                float density = getResources().getDisplayMetrics().density;
                int topDp = Math.round(statusBarInsetPx / density);
                int botDp = Math.round(navBarInsetPx / density);
                evalJs("window.__setSafeInsets && window.__setSafeInsets(" + topDp + "," + botDp + ");");
                dispatchPendingShortcut();
            }
        });
        webView.setWebChromeClient(new WebChromeClient());
        webView.addJavascriptInterface(new AuraBridge(), "AuraNative");
        webView.loadUrl("file:///android_asset/www/index.html");

        handleShortcutIntent(getIntent());
        requestNeededPermissions();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShortcutIntent(intent);
    }

    private void handleShortcutIntent(Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String act = intent.getAction();
        if ("com.aurawave.music.SHORTCUT_TOGGLE".equals(act)) {
            if (MusicService.instance != null) {
                MusicService.instance.togglePlay();
            } else {
                startService(new Intent(this, MusicService.class).setAction(MusicService.ACTION_TOGGLE));
            }
            pendingShortcutAction = "toggle";
            dispatchPendingShortcut();
        } else if ("com.aurawave.music.SHORTCUT_SHUFFLE".equals(act)) {
            pendingShortcutAction = "shuffle";
            dispatchPendingShortcut();
        } else if ("com.aurawave.music.SHORTCUT_FAVS".equals(act)) {
            pendingShortcutAction = "favs";
            dispatchPendingShortcut();
        } else if ("com.aurawave.music.SHORTCUT_YOUTUBE".equals(act)) {
            pendingShortcutAction = "youtube";
            dispatchPendingShortcut();
        } else if ("com.aurawave.music.SHORTCUT_DOWNLOADS".equals(act)) {
            pendingShortcutAction = "downloads";
            dispatchPendingShortcut();
        }
    }

    private void dispatchPendingShortcut() {
        String act = pendingShortcutAction;
        if (!pageLoaded || act == null || act.isEmpty()) return;
        pendingShortcutAction = null;
        if (webView != null) {
            webView.postDelayed(() -> evalJs("window.__onShortcutAction && window.__onShortcutAction(" + JSONObject.quote(act) + ");"), 220);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (MusicService.instance != null && MusicService.instance.handleMediaKeyEvent(event)) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (webView != null && pageLoaded) {
            webView.evaluateJavascript("(window.__handleAndroidBack ? window.__handleAndroidBack() : false)", value -> {
                if (!"true".equals(value)) {
                    moveTaskToBack(true);
                }
            });
            return;
        }
        moveTaskToBack(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (pageLoaded && webView != null) {
            webView.postDelayed(() -> evalJs("window.__onPermissionsUpdated && window.__onPermissionsUpdated();"), 200);
        }
    }

    @Override
    protected void onDestroy() {
        artPool.shutdownNow();
        super.onDestroy();
    }

    private void attachServerProvider() {
        if (MusicService.instance != null) {
            MusicService.instance.setServerLibraryProvider(new EmbeddedServer.LibraryProvider() {
                @Override
                public JSONArray getTracksJson() {
                    if (lastScannedTracks.length() == 0) {
                        lastScannedTracks = scanLocalMusicArray();
                    }
                    return lastScannedTracks;
                }

                @Override
                public void onNewTrackUploaded(String fileName) {
                    evalJs("window.__onServerUpload && window.__onServerUpload(" + JSONObject.quote(fileName) + ");");
                }
            });
        }
    }

    private void requestNeededPermissions() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO);
            }
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        } else if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), REQ_PERMS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS && webView != null) {
            webView.post(() -> evalJs("window.__onPermissionsUpdated && window.__onPermissionsUpdated();"));
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_DELETE_TRACK) {
            String tid = pendingDeleteTrackId;
            pendingDeleteTrackId = null;
            if (resultCode == RESULT_OK) {
                if (tid != null) {
                    cleanupDeletedTrackMeta(tid);
                }
                evalJs("window.__onDeleteDone && window.__onDeleteDone(true, "
                        + JSONObject.quote(tid != null ? tid : "") + ", "
                        + JSONObject.quote("Canción eliminada del teléfono") + ");");
            } else {
                evalJs("window.__onDeleteDone && window.__onDeleteDone(false, "
                        + JSONObject.quote(tid != null ? tid : "") + ", "
                        + JSONObject.quote("Eliminación cancelada") + ");");
            }
        }
    }

    private void cleanupDeletedTrackMeta(String trackId) {
        try {
            if (MusicService.instance != null) MusicService.instance.stopIfPlaying(trackId);
            artMemCache.remove(trackId);
            File cf = coverFileFor(trackId);
            if (cf.exists()) cf.delete();
            JSONObject gm = loadGenreMap();
            if (gm.has(trackId)) {
                gm.remove(trackId);
                saveGenreMap(gm);
            }
        } catch (Exception ignored) {}
    }

    private JSONObject loadGenreMap() {
        try {
            return new JSONObject(prefs.getString("track_genres", "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void saveGenreMap(JSONObject map) {
        prefs.edit().putString("track_genres", map.toString()).apply();
    }

    private static String normText(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFD).replaceAll("\\p{InCombiningDiacriticalMarks}+", "");
        return n.toLowerCase().replaceAll("\\s+", " ").trim();
    }

    private static final String[][] GENRE_RULES = new String[][]{
            {"Música Cristiana", "musica cristiana", "cristiana", "cristiano", "adoracion", "alabanza", "alabanzas", "worship", "gospel", "himno", "coritos", "pentecostal", "espiritu santo", "jehova", "aleluya", "hosanna", "yahweh", "miel san marcos", "barak", "montesanto", "oasis ministry", "averly morillo", "marcos witt", "jesus adrian romero", "alex campos", "lilly goodman", "christine d clario", "redimi2", "alex zurdo", "funky", "manny montes", "rubinsky rbk", "gabriel emc", "indiomar", "musiko", "kike pavon", "madiel lara", "lizzy parra", "natan el profeta", "ariel kelly", "evan craft", "elevation worship", "hillsong", "maverick city", "bethel music", "marcos brunet", "tercer cielo", "marcela gandara", "danilo montero", "ingrid rosario", "marco barrientos", "julio melgar", "un corazon", "generacion 12", "su presencia", "sarai rivera", "cales louima", "dariana", "lorens salcedo", "yamilka", "isabelle valdez", "nancy amancio", "rosa karina", "lenny salcedo", "danny berrios", "rene gonzalez", "samuel hernandez", "roberto orellana", "stanislao marino", "juan carlos alvarado", "rabito", "johan paulino", "priscila bueno", "aliento", "new wine", "kairo worship", "coalo zamorano", "daniel calveti", "grupo grace"},
            {"Salsa", "salsa", "salsero", "salsa brava", "salsa romantica", "timba", "son cubano", "guaguanco", "marc anthony", "hector lavoe", "ruben blades", "willie colon", "frankie ruiz", "gilberto santa rosa", "grupo niche", "el gran combo", "victor manuelle", "jerry rivera", "eddie santiago", "celia cruz", "oscar d leon", "joe arroyo", "la india", "tito nieves", "mickey tavera", "yiyo sarante", "chiquito team band", "alex matos", "david kada", "yanfourd", "sexappeal", "raulin rosendo", "jose alberto el canario", "luis enrique", "maelo ruiz", "guayacan", "adolescentes orquesta", "rey ruiz", "tony vega", "tito rojas", "ismael rivera", "cheo feliciano", "fania", "willie gonzalez", "sonora poncena", "fruko", "los van van", "alexander abreu", "andy montanez", "eddie palmieri", "grupo gale", "alberto barros", "michel el buenon", "felix manuel", "revolucion salsera"},
            {"Bachata", "bachata", "bachatero", "amargue", "romeo santos", "aventura", "prince royce", "anthony santos", "frank reyes", "raulin rodriguez", "zacarias ferreira", "el chaval", "luis vargas", "joe veras", "elvis martinez", "kiko rodriguez", "monchy y alexandra", "monchy & alexandra", "hector acosta", "el torito", "teodoro reyes", "alex bueno", "toby love", "xtreme", "daniel santacruz", "grupo extra", "dani j", "kewin cosmos", "pinto picasso", "luis miguel del amargue", "ramon torres", "dalvin la melodia", "yoskar sarante", "grupo rush", "joseph fonseca"},
            {"Merengue", "merengue", "merenguero", "tipico", "perico ripiao", "mambo violento", "juan luis guerra", "sergio vargas", "fernando villalona", "eddy herrera", "tono rosario", "los hermanos rosario", "elvis crespo", "miriam cruz", "wilfrido vargas", "omega", "ala jaza", "milly quezada", "rubby perez", "johnny ventura", "pochy familia", "coco band", "kinito mendez", "rikarena", "proyecto uno", "ilegales", "fulanito", "olga tanon", "manny cruz", "el prodigio", "krisspy", "banda real", "el blachy", "urbanda", "el rubio acordeon", "julian oro duro", "tulile", "el sujeto", "fefita la grande", "kerubanda", "conjunto quisqueya", "bonny cepeda", "los toros band", "grupo mania"},
            {"Dembow", "dembow", "el alfa", "chimbala", "rochy rd", "tokischa", "ceky viciny", "bulin 47", "yailin", "kiko el crazy", "dowba montana", "angel dior", "jey one", "braulio fogon", "haraca kiko", "la perversa", "la insuperable", "bulova", "el cherry scom", "yomel", "quimico ultra mega", "shadow blow", "mozart la para", "el mayor clasico", "secreto el famoso", "el fother", "shelow shaq", "nino freestyle", "flow 28", "lomiel", "donaty", "nfasis", "don miguelo", "poeta callejero", "black jonas point"},
            {"Reggaetón", "reggaeton", "regueton", "perreo", "urbano", "bad bunny", "feid", "ferxxo", "karol g", "daddy yankee", "ozuna", "rauw alejandro", "j balvin", "anuel", "myke towers", "arcangel", "don omar", "wisin", "yandel", "maluma", "mora", "quevedo", "young miko", "ryan castro", "blessd", "jhayco", "jhay cortez", "chencho corleone", "plan b", "nicky jam", "sech", "farruko", "eladio carrion", "bryant myers", "manuel turizo", "zion y lennox", "tego calderon", "de la ghetto", "nengo flow", "jowell y randy", "alexis y fido", "tainy", "floyymenor", "cris mj", "dei v", "omar courtz", "alvaro diaz", "lunay", "dalex", "lenny tavarez", "justin quiles", "becky g", "natti natasha", "maria becerra", "beele", "kapo", "danny ocean", "ivy queen"},
            {"Cumbia", "cumbia", "cumbias", "sonora dinamita", "sonora santanera", "los angeles azules", "celso pina", "grupo canaveral", "kumbia kings", "selena", "rafaga", "damas gratis", "ke personajes", "la delio valdez", "los palmeras", "grupo 5", "agua marina", "armonia 10", "corazon serrano", "pastor lopez", "rodolfo aicardi", "lisandro meza", "aniceto molina", "raymix", "gilda", "amar azul", "chico trujillo", "americo", "leo mattioli"},
            {"Vallenato", "vallenato", "vallenatos", "carlos vives", "silvestre dangond", "diomedes diaz", "binomio de oro", "jorge celedon", "jean carlos centeno", "rafael orozco", "los diablitos", "omar geles", "martin elias", "poncho zuleta", "ivan villazon", "peter manjarres", "felipe pelaez", "nelson velasquez", "los inquietos del vallenato", "kaleth morales", "elder dayan", "ana del castillo", "hebert vargas", "alex manga", "patricia teheran", "farid ortiz"},
            {"Regional & Corridos", "corrido", "corridos", "tumbados", "banda", "norteno", "mariachi", "ranchera", "sierreno", "regional mexicano", "peso pluma", "natanael cano", "junior h", "fuerza regida", "grupo frontera", "carin leon", "christian nodal", "eslabon armado", "xavi", "tito double p", "gabito ballesteros", "luis r conriquez", "banda ms", "calibre 50", "los tigres del norte", "vicente fernandez", "alejandro fernandez", "pepe aguilar", "joan sebastian", "chalino sanchez", "valentin elizalde", "julion alvarez", "alfredo olivas", "grupo firme", "los tucanes de tijuana", "banda el recodo", "intocable", "bronco", "ariel camacho"},
            {"Bolero & Balada", "balada", "baladas", "romantica", "bolero", "boleros", "trova", "acustico", "sin bandera", "camila", "reik", "ricardo arjona", "luis miguel", "jose jose", "juan gabriel", "camilo sesto", "chayanne", "marco antonio solis", "alejandro sanz", "pablo alboran", "jesse y joy", "ha ash", "ha-ash", "morat", "sebastian yatra", "camilo", "rio roma", "cristian castro", "franco de vita", "ricardo montaner", "natalia lafourcade", "mon laferte", "carlos rivera", "yuridia", "ana gabriel", "los panchos", "julio jaramillo", "leo dan", "rocio durcal", "armando manzanero", "danny rivera", "anthony rios", "jose feliciano", "adele", "sam smith", "ed sheeran", "bruno mars"},
            {"Cuarteto, RKT & Brasil", "cuarteto", "rkt", "turreo", "samba", "pagode", "sertanejo", "funk brasileiro", "baile funk", "forro", "bossa nova", "l-gante", "callejero fino", "la joaqui", "luck ra", "la konga", "rodrigo bueno", "ulises bueno", "q lokura", "anitta", "gusttavo lima", "marilia mendonca", "jorge e mateus", "thiaguinho", "raca negra", "seu jorge", "roberto carlos"},
            {"Trap & Rap", "trap", "hip hop", "hip-hop", "rap", "freestyle", "drill", "bzrp", "bizarrap", "duki", "trueno", "residente", "calle 13", "canserbero", "kendo kaponi", "cosculluela", "lapiz conciente", "drake", "travis scott", "kendrick lamar", "eminem", "2pac", "tupac", "snoop dogg", "kanye west", "future", "metro boomin", "21 savage", "lil baby", "post malone", "xxxtentacion", "juice wrld", "playboi carti", "central cee", "santa fe klan", "aleman", "wos", "paulo londra", "ysy a", "tiago pzk", "milo j"},
            {"Electrónica", "electronic", "electronica", "edm", "house", "techno", "trance", "dubstep", "guaracha", "aleteo", "remix", "dj mix", "david guetta", "calvin harris", "martin garrix", "tiesto", "avicii", "marshmello", "alan walker", "skrillex", "daft punk", "kygo", "fred again", "peggy gou", "fisher", "anyma", "alesso", "zedd", "dj adoni"},
            {"Rock & Alternativo", "rock", "metal", "punk", "indie", "alternativo", "alternative", "grunge", "soda stereo", "gustavo cerati", "mana", "enanitos verdes", "heroes del silencio", "caifanes", "zoe", "cuarteto de nos", "babasonicos", "cafe tacvba", "molotov", "fabulosos cadillacs", "charly garcia", "fito paez", "andres calamaro", "mago de oz", "juanes", "queen", "metallica", "nirvana", "linkin park", "coldplay", "imagine dragons", "arctic monkeys", "red hot chili peppers", "guns n roses", "pink floyd", "beatles", "green day", "foo fighters"},
            {"Pop", "pop", "k-pop", "kpop", "r&b", "rnb", "the weeknd", "taylor swift", "dua lipa", "billie eilish", "ariana grande", "justin bieber", "shakira", "enrique iglesias", "ricky martin", "rosalia", "aitana", "tini", "harry styles", "olivia rodrigo", "sabrina carpenter", "sza", "rihanna", "beyonce", "lady gaga", "michael jackson", "bts", "blackpink", "doja cat", "cnco"},
            {"Lo-Fi & Chill", "lofi", "lo-fi", "chill", "study", "relax", "ambient", "instrumental", "piano", "jazz", "classical", "clasica", "phonk"}
    };

    static String classifyLocalGenre(String rawTag, String title, String artist, String album) {
        String combined = normText((rawTag != null ? rawTag : "") + " " + (title != null ? title : "") + " "
                + (artist != null ? artist : "") + " " + (album != null ? album : ""));
        if (combined.isEmpty()) return "Otros";
        String bestGenre = "Otros";
        int bestScore = 0;
        for (String[] rule : GENRE_RULES) {
            String gName = rule[0];
            int score = 0;
            for (int i = 1; i < rule.length; i++) {
                String kw = rule[i];
                if (combined.contains(kw)) {
                    score += (i == 1 ? 5 : 2);
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestGenre = gName;
            }
        }
        return bestGenre;
    }

    private void evalJs(String js) {
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    /**
     * Strictly excludes WhatsApp voice notes/audios, call recordings, system ringtones/alarms,
     * while welcoming every real music format (MP3, FLAC, M4A, AAC, OGG, OPUS, WAV, WMA, AIFF, etc.).
     */
    private static boolean isExcludedNonMusic(String relPath, String dataPath, String displayName, String album, long durationMs) {
        String combined = ((relPath != null ? relPath : "") + " " + (dataPath != null ? dataPath : "")
                + " " + (displayName != null ? displayName : "") + " " + (album != null ? album : "")).toLowerCase();

        // Always allow songs in AuraWave's own Music folder!
        if (combined.contains("music/aurawave") || combined.contains("aurawave")) {
            return false;
        }

        // Reject WhatsApp audio / voice notes / status / calls / system sounds
        String[] blockedKeywords = new String[]{
                "whatsapp", "com.whatsapp", "ptt-", "aud-20", "wa00", "voice notes", "voicenote",
                "call recording", "call_recording", "soundrecorder", "recordings/", "voice recorder",
                "ringtones/", "notifications/", "alarms/", "android/data/", "android/obb/",
                "telegram audio", "telegram voice", "messenger/", "facebook/", "viber/", "tiktok/"
        };
        for (String kw : blockedKeywords) {
            if (combined.contains(kw)) return true;
        }

        // Check file extension if present
        if (displayName != null && displayName.contains(".")) {
            String ext = displayName.substring(displayName.lastIndexOf('.')).toLowerCase();
            if (!SUPPORTED_EXTS.contains(ext)) return true;
        }

        // Skip very short audio clips (< 25s) which are usually voice notes or SFX
        return durationMs > 0 && durationMs < 25000;
    }

    private static String cleanDisplayTitle(String raw) {
        if (raw == null) return "Pista";
        String cleaned = raw
                .replaceAll("\\([^)]*(MP3_\\d+K|M4A_\\d+K|128K|160K|320K|Video Oficial|VIDEO OFICIAL|Official Video|Official Audio|HD|4K|Lyric)[^)]*\\)", "")
                .replaceAll("\\[[^\\]]*(Official|Video|HD|MP3|M4A)[^\\]]*\\]", "")
                .replaceAll("(?i)\\b(video oficial|official video|official audio|mp3_\\d+k|m4a_\\d+k)\\b", "")
                .replaceAll("\\s{2,}", " ")
                .trim();
        return cleaned.isEmpty() ? raw : cleaned;
    }

    private static String inferQualityBadge(String fileName, long size, long durationMs) {
        String low = fileName != null ? fileName.toLowerCase() : "";
        if (low.endsWith(".flac")) return "FLAC";
        if (low.endsWith(".wav") || low.endsWith(".aiff")) return "HI-RES";
        if (low.endsWith(".opus")) return "OPUS";
        if (low.endsWith(".ogg")) return "OGG";
        if (durationMs > 2000 && size > 0) {
            long kbps = (size * 8L) / durationMs;
            if (kbps >= 290) return "320K";
            if (kbps >= 210) return "256K";
            if (kbps >= 150) return "160K";
        }
        if (low.endsWith(".m4a") || low.endsWith(".aac")) return "AAC HQ";
        return "MP3";
    }

    private static String mimeFromName(String fileName) {
        String low = fileName.toLowerCase();
        if (low.endsWith(".m4a") || low.endsWith(".aac")) return "audio/mp4";
        if (low.endsWith(".flac")) return "audio/flac";
        if (low.endsWith(".ogg") || low.endsWith(".opus")) return "audio/ogg";
        if (low.endsWith(".wav")) return "audio/wav";
        return "audio/mpeg";
    }

    private static String cleanTitleForSearch(String title, String artist) {
        String raw = (artist != null && !artist.equals("Artista Local") && !artist.equals("<unknown>") && !artist.equals("Biblioteca Personal"))
                ? (artist + " " + title)
                : title;
        if (raw == null) return "";
        String s = cleanDisplayTitle(raw)
                .replaceAll("[_]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    private byte[] fetchBytes(String urlStr, int timeoutMs) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "AuraWaveMusic/4.0");
            if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return null;
            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
                return baos.toByteArray();
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private byte[] fetchOnlineAlbumCover(String title, String artist) {
        try {
            String query = cleanTitleForSearch(title, artist);
            if (query.length() < 3) return null;
            // 1. iTunes official album cover
            String apiUrl = "https://itunes.apple.com/search?term="
                    + URLEncoder.encode(query, "UTF-8")
                    + "&media=music&entity=song&limit=1";
            byte[] jsonBytes = fetchBytes(apiUrl, 5500);
            if (jsonBytes != null) {
                JSONObject root = new JSONObject(new String(jsonBytes, StandardCharsets.UTF_8));
                JSONArray results = root.optJSONArray("results");
                if (results != null && results.length() > 0) {
                    String artUrl = results.getJSONObject(0).optString("artworkUrl100", "");
                    if (!artUrl.isEmpty()) {
                        artUrl = artUrl.replace("100x100bb", "300x300bb");
                        byte[] img = fetchBytes(artUrl, 5500);
                        if (img != null && img.length > 500) return img;
                    }
                }
            }
            // 2. Fallback: YouTube thumbnail (excelente para mixes, en vivo, bachata/dembow)
            try {
                JSONArray ytRes = YouTubeNativeEngine.search(query, MainActivity::classifyLocalGenre);
                if (ytRes != null && ytRes.length() > 0) {
                    String thumb = ytRes.getJSONObject(0).optString("thumbnail", "");
                    if (thumb.startsWith("http")) {
                        byte[] raw = fetchBytes(thumb, 5500);
                        if (raw != null && raw.length > 500) {
                            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
                            byte[] jpg = bitmapToJpeg(bmp);
                            if (jpg != null && jpg.length > 500) return jpg;
                        }
                    }
                }
            } catch (Exception ignored) {}
            return null;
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

    private String bytesToDataUrl(byte[] jpg) {
        return "data:image/jpeg;base64," + Base64.encodeToString(jpg, Base64.NO_WRAP);
    }

    private File coverFileFor(String trackId) {
        String safe = trackId.replaceAll("[^a-zA-Z0-9_-]", "_");
        return new File(coversDir, safe + ".jpg");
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

    private boolean hasAudioPermInternal() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
    }

    private JSONArray scanLocalMusicArray() {
        JSONArray out = new JSONArray();
        Set<String> seen = new HashSet<>();
        JSONObject savedGenres = loadGenreMap();

        if (hasAudioPermInternal()) {
            List<String> cols = new ArrayList<>();
            cols.add(MediaStore.Audio.Media._ID);
            cols.add(MediaStore.Audio.Media.TITLE);
            cols.add(MediaStore.Audio.Media.ARTIST);
            cols.add(MediaStore.Audio.Media.ALBUM);
            cols.add(MediaStore.Audio.Media.DURATION);
            cols.add(MediaStore.Audio.Media.DISPLAY_NAME);
            cols.add(MediaStore.Audio.Media.SIZE);
            cols.add(MediaStore.Audio.Media.DATE_ADDED);
            cols.add(MediaStore.Audio.Media.DATA);
            if (Build.VERSION.SDK_INT >= 29) {
                cols.add(MediaStore.Audio.Media.RELATIVE_PATH);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                cols.add(MediaStore.Audio.Media.GENRE);
            }
            try (Cursor c = getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    cols.toArray(new String[0]),
                    null,
                    null,
                    MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
                if (c != null) {
                    int iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID);
                    int iTitle = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE);
                    int iArtist = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST);
                    int iAlbum = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM);
                    int iDur = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION);
                    int iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME);
                    int iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE);
                    int iDate = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED);
                    int iData = c.getColumnIndex(MediaStore.Audio.Media.DATA);
                    int iRel = Build.VERSION.SDK_INT >= 29 ? c.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH) : -1;
                    int iGenre = Build.VERSION.SDK_INT >= 30 ? c.getColumnIndex(MediaStore.Audio.Media.GENRE) : -1;

                    while (c.moveToNext()) {
                        long id = c.getLong(iId);
                        String title = c.getString(iTitle);
                        String artist = c.getString(iArtist);
                        String album = c.getString(iAlbum);
                        long dur = c.getLong(iDur);
                        String dName = c.getString(iName);
                        long size = c.getLong(iSize);
                        long dateAdded = c.getLong(iDate);
                        String dataPath = iData >= 0 ? c.getString(iData) : "";
                        String relPath = iRel >= 0 ? c.getString(iRel) : "";
                        String rawGenre = iGenre >= 0 ? c.getString(iGenre) : "";

                        // Strictly filter out WhatsApp voice notes, call recordings, ringtones, alarms!
                        if (isExcludedNonMusic(relPath, dataPath, dName, album, dur)) continue;

                        if (dName != null) seen.add(dName.toLowerCase());

                        String baseTitle = (title != null && !title.isEmpty()) ? title : (dName != null ? dName.replaceFirst("\\.[^.]+$", "") : "Pista");
                        String cleanArtist = (artist != null && !artist.equals("<unknown>") && !artist.isEmpty()) ? artist : "Artista Local";
                        String cleanTitle = cleanDisplayTitle(baseTitle);

                        if (cleanArtist.equals("Artista Local") && cleanTitle.contains(" - ")) {
                            int dash = cleanTitle.indexOf(" - ");
                            String p1 = cleanTitle.substring(0, dash).trim();
                            String p2 = cleanTitle.substring(dash + 3).trim();
                            if (!p1.isEmpty() && !p2.isEmpty()) {
                                cleanArtist = p1;
                                cleanTitle = p2;
                            }
                        }

                        Uri uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                        String pathLow = ((relPath != null ? relPath : "") + " " + (dataPath != null ? dataPath : "")).toLowerCase();
                        boolean isAura = pathLow.contains("aurawave");
                        String tid = "ms_" + id;
                        String genre = savedGenres.optString(tid, "");
                        if (genre.isEmpty()) {
                            genre = classifyLocalGenre(rawGenre, cleanTitle, cleanArtist, album);
                        }
                        JSONObject o = new JSONObject();
                        o.put("id", tid);
                        o.put("title", cleanTitle);
                        o.put("artist", cleanArtist);
                        o.put("album", (album != null && !album.equals("<unknown>")) ? album : "Música");
                        o.put("genre", genre);
                        o.put("uri", uri.toString());
                        o.put("filePath", dataPath != null ? dataPath : "");
                        o.put("duration", dur);
                        o.put("dateAdded", dateAdded);
                        o.put("quality", inferQualityBadge(dName, size, dur));
                        o.put("downloaded", isAura);
                        o.put("remote", false);
                        out.put(o);
                    }
                }
            } catch (Exception ignored) {}
        }

        // Scan direct music folders on storage (catches Download/Música & any files not yet in MediaStore.Audio)
        List<File> extraDirs = new ArrayList<>();
        File extRoot = Environment.getExternalStorageDirectory();
        if (extRoot != null && extRoot.exists()) {
            extraDirs.add(new File(extRoot, "Download/Música"));
            extraDirs.add(new File(extRoot, "Download/Musica"));
            extraDirs.add(new File(extRoot, "Download"));
            extraDirs.add(new File(extRoot, "Music"));
            extraDirs.add(new File(extRoot, "Music/AuraWave"));
        }
        File dlDir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
        if (dlDir != null && dlDir.exists()) extraDirs.add(dlDir);

        List<String> unindexedPaths = new ArrayList<>();
        Set<String> seenPaths = new HashSet<>();
        for (int i = 0; i < out.length(); i++) {
            JSONObject item = out.optJSONObject(i);
            if (item != null) {
                String p = item.optString("filePath", "");
                if (!p.isEmpty()) seenPaths.add(p.toLowerCase());
            }
        }
        for (File dir : extraDirs) {
            scanFolderRecursive(dir, 0, 3, seen, seenPaths, savedGenres, out, unindexedPaths);
        }
        if (!unindexedPaths.isEmpty()) {
            try {
                int cap = Math.min(unindexedPaths.size(), 60);
                MediaScannerConnection.scanFile(
                        getApplicationContext(),
                        unindexedPaths.subList(0, cap).toArray(new String[0]),
                        null,
                        null);
            } catch (Exception ignored) {}
        }

        lastScannedTracks = out;
        attachServerProvider();
        return out;
    }

    private void scanFolderRecursive(
            File dir, int depth, int maxDepth,
            Set<String> seenNames, Set<String> seenPaths,
            JSONObject savedGenres, JSONArray out, List<String> unindexedPaths) {
        if (dir == null || !dir.exists() || !dir.isDirectory() || depth > maxDepth) return;
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) {
                String dn = f.getName().toLowerCase();
                if (dn.startsWith(".") || dn.equals("android") || dn.contains("whatsapp")) continue;
                scanFolderRecursive(f, depth + 1, maxDepth, seenNames, seenPaths, savedGenres, out, unindexedPaths);
                continue;
            }
            if (!f.isFile()) continue;
            String fname = f.getName();
            if (!fname.contains(".")) continue;
            String ext = fname.substring(fname.lastIndexOf('.')).toLowerCase();
            if (!SUPPORTED_EXTS.contains(ext)) continue;
            String absPath = f.getAbsolutePath();
            String absLow = absPath.toLowerCase();
            String nameLow = fname.toLowerCase();
            if (seenPaths.contains(absLow) || seenNames.contains(nameLow)) continue;
            if (isExcludedNonMusic(absPath, absPath, fname, dir.getName(), 0)) continue;
            if (f.length() < 40_000) continue; // omitir clips diminutos

            seenPaths.add(absLow);
            seenNames.add(nameLow);
            unindexedPaths.add(absPath);
            try {
                String rawName = fname.replaceFirst("\\.[^.]+$", "");
                String cleanTitle = cleanDisplayTitle(rawName);
                String cleanArtist = "Artista Local";
                if (cleanTitle.contains(" - ")) {
                    int dash = cleanTitle.indexOf(" - ");
                    String p1 = cleanTitle.substring(0, dash).trim();
                    String p2 = cleanTitle.substring(dash + 3).trim();
                    if (!p1.isEmpty() && !p2.isEmpty()) {
                        cleanArtist = p1;
                        cleanTitle = p2;
                    }
                }
                String tid = "fs_" + Math.abs(absPath.hashCode());
                String genre = savedGenres.optString(tid, "");
                if (genre.isEmpty()) genre = classifyLocalGenre("", cleanTitle, cleanArtist, dir.getName());
                boolean isAura = absLow.contains("aurawave") || absLow.contains("/files/music");
                JSONObject o = new JSONObject();
                o.put("id", tid);
                o.put("title", cleanTitle);
                o.put("artist", isAura && cleanArtist.equals("Artista Local") ? "LIVAN Descargas" : cleanArtist);
                o.put("album", dir.getName());
                o.put("genre", genre);
                o.put("uri", absPath);
                o.put("filePath", absPath);
                o.put("duration", 0);
                o.put("dateAdded", f.lastModified() / 1000L);
                o.put("quality", inferQualityBadge(fname, f.length(), 0));
                o.put("downloaded", isAura);
                o.put("remote", false);
                out.put(o);
            } catch (Exception ignored) {}
        }
    }

    private class AuraBridge {
        @JavascriptInterface
        public boolean hasAudioPermission() { return hasAudioPermInternal(); }

        @JavascriptInterface
        public void requestPermissionsNow() { runOnUiThread(MainActivity.this::requestNeededPermissions); }

        @JavascriptInterface
        public String startMyServer() {
            if (MusicService.instance == null) startService(new Intent(MainActivity.this, MusicService.class));
            attachServerProvider();
            if (MusicService.instance == null) return "{\"running\":false}";
            return MusicService.instance.startEmbeddedServer().toString();
        }

        @JavascriptInterface
        public String stopMyServer() {
            if (MusicService.instance == null) return "{\"running\":false}";
            return MusicService.instance.stopEmbeddedServer().toString();
        }

        @JavascriptInterface
        public String getMyServerStatus() {
            attachServerProvider();
            if (MusicService.instance == null) return "{\"running\":false,\"port\":8090,\"lanUrl\":\"http://" + EmbeddedServer.getLanIp() + ":8090\",\"localUrl\":\"http://127.0.0.1:8090\"}";
            return MusicService.instance.getEmbeddedServerStatus().toString();
        }

        @JavascriptInterface
        public void copyText(String text) {
            runOnUiThread(() -> {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("AuraWave", text));
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void openUrl(String urlStr) {
            runOnUiThread(() -> {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(urlStr)));
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void youtubeSearchNative(String reqId, String query) {
            new Thread(() -> {
                try {
                    JSONArray arr = YouTubeNativeEngine.search(query, MainActivity::classifyLocalGenre);
                    JSONObject res = new JSONObject();
                    res.put("results", arr);
                    evalJs("window.__onNativeHttp && window.__onNativeHttp("
                            + JSONObject.quote(reqId) + ",true,200," + JSONObject.quote(res.toString()) + ");");
                } catch (Exception e) {
                    evalJs("window.__onNativeHttp && window.__onNativeHttp("
                            + JSONObject.quote(reqId) + ",false,500," + JSONObject.quote(String.valueOf(e.getMessage())) + ");");
                }
            }).start();
        }

        @JavascriptInterface
        public void youtubeResolveStreamNative(String reqId, String videoIdOrUrl) {
            new Thread(() -> {
                try {
                    YouTubeNativeEngine.ResolvedTrack rt = YouTubeNativeEngine.resolvePlayer(
                            videoIdOrUrl, MainActivity::classifyLocalGenre);
                    JSONObject res = new JSONObject();
                    res.put("url", rt.mediaUrl);
                    res.put("title", rt.title);
                    res.put("artist", rt.artist);
                    res.put("genre", rt.genre);
                    res.put("thumbnail", rt.thumbnail);
                    evalJs("window.__onNativeHttp && window.__onNativeHttp("
                            + JSONObject.quote(reqId) + ",true,200," + JSONObject.quote(res.toString()) + ");");
                } catch (Exception e) {
                    evalJs("window.__onNativeHttp && window.__onNativeHttp("
                            + JSONObject.quote(reqId) + ",false,500," + JSONObject.quote(String.valueOf(e.getMessage())) + ");");
                }
            }).start();
        }

        @JavascriptInterface
        public void youtubeDownloadNative(String videoIdOrUrl, String customFileName, String coverUrlHint, String genreHint) {
            new Thread(() -> {
                File tmpM4a = new File(getCacheDir(), "livan_out_" + System.currentTimeMillis() + ".m4a");
                try {
                    evalJs("window.__onDownloadProgress && window.__onDownloadProgress('Preparando', 5);");
                    YouTubeNativeEngine.ResolvedTrack rt = YouTubeNativeEngine.resolvePlayer(
                            videoIdOrUrl, MainActivity::classifyLocalGenre);

                    String rawName = (customFileName != null && !customFileName.trim().isEmpty()
                            && !customFileName.startsWith("Cancion_"))
                            ? customFileName
                            : (rt.title + " - " + rt.artist + ".m4a");
                    String safe = rawName.replaceAll("[^a-zA-Z0-9._\\- ()áéíóúÁÉÍÓÚñÑ]", "_").trim();
                    if (safe.isEmpty()) safe = "cancion_" + System.currentTimeMillis() + ".m4a";
                    if (!safe.toLowerCase().endsWith(".m4a")) safe = safe.replaceFirst("\\.[^.]+$", "") + ".m4a";

                    final String displaySafe = safe;
                    YouTubeNativeEngine.downloadAndExtractM4a(rt, getCacheDir(), tmpM4a, pct ->
                            evalJs("window.__onDownloadProgress && window.__onDownloadProgress("
                                    + JSONObject.quote(displaySafe) + "," + pct + ");")
                    );

                    String detectedGenre = (rt.genre != null && !rt.genre.equals("Otros"))
                            ? rt.genre
                            : ((genreHint != null && !genreHint.isEmpty()) ? genreHint : "Otros");
                    String finalCover = (coverUrlHint != null && coverUrlHint.startsWith("http"))
                            ? coverUrlHint : rt.thumbnail;

                    boolean savedToPublicMusic = false;
                    String savedTrackId = null;
                    if (Build.VERSION.SDK_INT >= 29) {
                        try {
                            ContentResolver resolver = getContentResolver();
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.Audio.Media.DISPLAY_NAME, safe);
                            values.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
                            values.put(MediaStore.Audio.Media.IS_MUSIC, 1);
                            values.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/AuraWave");
                            values.put(MediaStore.Audio.Media.IS_PENDING, 1);

                            Uri targetUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
                            if (targetUri != null) {
                                try (FileInputStream in = new FileInputStream(tmpM4a);
                                     OutputStream out = resolver.openOutputStream(targetUri)) {
                                    if (out == null) throw new Exception("Stream nulo");
                                    byte[] buf = new byte[32768];
                                    int n;
                                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                                }
                                ContentValues done = new ContentValues();
                                done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                                resolver.update(targetUri, done, null, null);
                                savedToPublicMusic = true;
                                try { savedTrackId = "ms_" + ContentUris.parseId(targetUri); } catch (Exception ignored) {}
                            }
                        } catch (Exception ignored) {
                            savedToPublicMusic = false;
                        }
                    }

                    if (!savedToPublicMusic) {
                        File dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
                        if (dir == null) throw new Exception("Sin carpeta de música");
                        if (!dir.exists()) dir.mkdirs();
                        File outFile = new File(dir, safe);
                        try (FileInputStream in = new FileInputStream(tmpM4a);
                             FileOutputStream fos = new FileOutputStream(outFile)) {
                            byte[] buf = new byte[32768];
                            int n;
                            while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                        }
                        savedTrackId = "dl_" + Math.abs(outFile.getName().hashCode());
                        MediaScannerConnection.scanFile(MainActivity.this, new String[]{outFile.getAbsolutePath()}, null, null);
                    }

                    if (savedTrackId != null && !detectedGenre.isEmpty()) {
                        try {
                            JSONObject gm = loadGenreMap();
                            gm.put(savedTrackId, detectedGenre);
                            saveGenreMap(gm);
                        } catch (Exception ignored) {}
                    }

                    if (savedTrackId != null && finalCover != null && finalCover.startsWith("http")) {
                        try {
                            byte[] rawImg = fetchBytes(finalCover, 10000);
                            if (rawImg != null && rawImg.length > 500) {
                                Bitmap bmp = BitmapFactory.decodeByteArray(rawImg, 0, rawImg.length);
                                byte[] jpg = bitmapToJpeg(bmp);
                                if (jpg != null && jpg.length > 500) {
                                    File cf = coverFileFor(savedTrackId);
                                    try (FileOutputStream fos = new FileOutputStream(cf)) { fos.write(jpg); }
                                    artMemCache.put(savedTrackId, bytesToDataUrl(jpg));
                                }
                            }
                        } catch (Exception ignored) {}
                    }

                    String msg = JSONObject.quote("Descargada M4A · Género: " + detectedGenre);
                    evalJs("window.__onDownloadDone && window.__onDownloadDone(true, " + msg + ");");
                } catch (Exception e) {
                    String msg = JSONObject.quote("Error al descargar: " + e.getMessage());
                    evalJs("window.__onDownloadDone && window.__onDownloadDone(false, " + msg + ");");
                } finally {
                    if (tmpM4a.exists()) tmpM4a.delete();
                }
            }).start();
        }

        @JavascriptInterface
        public void httpGet(String reqId, String urlStr) {
            new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(urlStr).openConnection();
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(45000);
                    conn.setInstanceFollowRedirects(true);
                    conn.setRequestProperty("User-Agent", "AuraWaveMusic/4.1");
                    int code = conn.getResponseCode();
                    InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
                    StringBuilder sb = new StringBuilder();
                    if (is != null) {
                        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
                            String line;
                            while ((line = br.readLine()) != null) sb.append(line);
                        }
                    }
                    boolean ok = code >= 200 && code < 300;
                    evalJs("window.__onNativeHttp && window.__onNativeHttp("
                            + JSONObject.quote(reqId) + "," + ok + "," + code + "," + JSONObject.quote(sb.toString()) + ");");
                } catch (Exception e) {
                    evalJs("window.__onNativeHttp && window.__onNativeHttp("
                            + JSONObject.quote(reqId) + ",false,0," + JSONObject.quote(String.valueOf(e.getMessage())) + ");");
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }).start();
        }

        @JavascriptInterface
        public String scanLocalMusic() {
            return scanLocalMusicArray().toString();
        }

        @JavascriptInterface
        public void requestTrackArt(String trackId, String uriStr, String title, String artist) {
            if (trackId == null || trackId.isEmpty()) return;
            String mem = artMemCache.get(trackId);
            if (mem != null) {
                if (!mem.isEmpty()) {
                    evalJs("window.__onTrackArt && window.__onTrackArt(" + JSONObject.quote(trackId) + "," + JSONObject.quote(mem) + ");");
                }
                return;
            }
            if (!artInFlight.add(trackId)) return;

            artPool.execute(() -> {
                try {
                    byte[] jpg = null;
                    File cacheFile = coverFileFor(trackId);

                    if (cacheFile.exists() && cacheFile.length() > 500) {
                        jpg = readFileBytes(cacheFile);
                    }

                    if (jpg == null && uriStr != null && !uriStr.startsWith("http")) {
                        if (Build.VERSION.SDK_INT >= 29 && uriStr.startsWith("content://")) {
                            try {
                                Bitmap thumb = getContentResolver().loadThumbnail(Uri.parse(uriStr), new Size(300, 300), null);
                                jpg = bitmapToJpeg(thumb);
                            } catch (Exception ignored) {}
                        }
                        if (jpg == null) {
                            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                            try {
                                if (uriStr.startsWith("content://")) mmr.setDataSource(getApplicationContext(), Uri.parse(uriStr));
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
                    }

                    if (jpg == null) {
                        jpg = fetchOnlineAlbumCover(title, artist);
                    }

                    if (jpg != null && jpg.length > 500) {
                        try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
                            fos.write(jpg);
                        } catch (Exception ignored) {}
                        if (MusicService.instance != null) {
                            MusicService.instance.notifyCoverCached(trackId);
                        }
                        String dataUrl = bytesToDataUrl(jpg);
                        if (artMemCache.size() > 500) artMemCache.clear();
                        artMemCache.put(trackId, dataUrl);
                        evalJs("window.__onTrackArt && window.__onTrackArt(" + JSONObject.quote(trackId) + "," + JSONObject.quote(dataUrl) + ");");
                    } else {
                        // No bloquear reintentos futuros si no había internet
                        artMemCache.put(trackId, "");
                    }
                } finally {
                    artInFlight.remove(trackId);
                }
            });
        }

        private void withService(Runnable task, int retriesLeft) {
            if (MusicService.instance != null) {
                task.run();
                return;
            }
            startService(new Intent(MainActivity.this, MusicService.class));
            if (retriesLeft > 0 && webView != null) {
                webView.postDelayed(() -> withService(task, retriesLeft - 1), 120);
            }
        }

        @JavascriptInterface
        public void playQueue(String queueJson, int index) {
            try {
                final JSONArray arr = new JSONArray(queueJson);
                withService(() -> {
                    if (MusicService.instance != null) MusicService.instance.setQueueAndPlay(arr, index);
                }, 12);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void playQueueShuffled(String queueJson, int startIndex) {
            try {
                final JSONArray arr = new JSONArray(queueJson);
                withService(() -> {
                    if (MusicService.instance != null) {
                        MusicService.instance.setShuffle(true);
                        MusicService.instance.setQueueAndPlay(arr, startIndex);
                    }
                }, 12);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void togglePlay() { if (MusicService.instance != null) MusicService.instance.togglePlay(); }
        @JavascriptInterface
        public void nextTrack() { if (MusicService.instance != null) MusicService.instance.playNext(); }
        @JavascriptInterface
        public void prevTrack() { if (MusicService.instance != null) MusicService.instance.playPrev(); }
        @JavascriptInterface
        public void seekTo(int ms) { if (MusicService.instance != null) MusicService.instance.seekTo(ms); }
        @JavascriptInterface
        public void seekRelative(int deltaMs) { if (MusicService.instance != null) MusicService.instance.seekRelative(deltaMs); }
        @JavascriptInterface
        public void playQueueIndex(int idx) { if (MusicService.instance != null) MusicService.instance.playIndex(idx); }
        @JavascriptInterface
        public String getQueueJson() {
            if (MusicService.instance == null) return "{\"currentIndex\":-1,\"tracks\":[]}";
            return MusicService.instance.getQueueJson().toString();
        }
        @JavascriptInterface
        public void refreshWatchSync() {
            if (MusicService.instance == null) startService(new Intent(MainActivity.this, MusicService.class));
            if (MusicService.instance != null) MusicService.instance.refreshWatchSync();
        }
        @JavascriptInterface
        public boolean hasNotificationPermission() {
            if (Build.VERSION.SDK_INT >= 33) {
                return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
            }
            return true;
        }
        @JavascriptInterface
        public boolean canPinHomeShortcuts() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            return sm != null && sm.isRequestPinShortcutSupported();
        }
        @JavascriptInterface
        public boolean pinHomeShortcut(String type) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false;
            try {
                ShortcutManager sm = getSystemService(ShortcutManager.class);
                if (sm == null || !sm.isRequestPinShortcutSupported()) return false;
                String id;
                String label;
                String action;
                int iconRes;
                if ("shuffle".equals(type)) {
                    id = "pin_livan_shuffle";
                    label = "Aleatorio VIP";
                    action = "com.aurawave.music.SHORTCUT_SHUFFLE";
                    iconRes = R.drawable.ic_shortcut_shuffle;
                } else if ("favs".equals(type)) {
                    id = "pin_livan_favs";
                    label = "Favoritas LIVAN";
                    action = "com.aurawave.music.SHORTCUT_FAVS";
                    iconRes = R.drawable.ic_shortcut_favs;
                } else if ("youtube".equals(type)) {
                    id = "pin_livan_youtube";
                    label = "YouTube LIVAN";
                    action = "com.aurawave.music.SHORTCUT_YOUTUBE";
                    iconRes = R.drawable.ic_shortcut_youtube;
                } else if ("downloads".equals(type)) {
                    id = "pin_livan_downloads";
                    label = "Descargas LIVAN";
                    action = "com.aurawave.music.SHORTCUT_DOWNLOADS";
                    iconRes = R.drawable.ic_shortcut_downloads;
                } else {
                    id = "pin_livan_toggle";
                    label = "Play/Pausa LIVAN";
                    action = "com.aurawave.music.SHORTCUT_TOGGLE";
                    iconRes = R.drawable.ic_shortcut_youtube;
                }
                Intent intent = new Intent(MainActivity.this, MainActivity.class);
                intent.setAction(action);
                ShortcutInfo info = new ShortcutInfo.Builder(MainActivity.this, id)
                        .setShortLabel(label)
                        .setLongLabel(label)
                        .setIcon(Icon.createWithResource(MainActivity.this, iconRes))
                        .setIntent(intent)
                        .build();
                return sm.requestPinShortcut(info, null);
            } catch (Exception e) {
                return false;
            }
        }
        @JavascriptInterface
        public void minimizeApp() {
            runOnUiThread(() -> moveTaskToBack(true));
        }
        @JavascriptInterface
        public void setShuffle(boolean on) {
            withService(() -> {
                if (MusicService.instance != null) MusicService.instance.setShuffle(on);
            }, 10);
        }
        @JavascriptInterface
        public void setRepeatMode(int mode) { if (MusicService.instance != null) MusicService.instance.setRepeatMode(mode); }
        @JavascriptInterface
        public void setEqPreset(int preset) { if (MusicService.instance != null) MusicService.instance.applyEqPreset(preset); }
        @JavascriptInterface
        public void setBandPercent(int band, int pct) { if (MusicService.instance != null) MusicService.instance.setBandPercent(band, pct); }
        @JavascriptInterface
        public void setBassStrength(int pct) { if (MusicService.instance != null) MusicService.instance.setBassStrength(pct); }
        @JavascriptInterface
        public void setLoudnessEnabled(boolean on) { if (MusicService.instance != null) MusicService.instance.setLoudnessEnabled(on); }
        @JavascriptInterface
        public void setSleepTimer(int minutes) { if (MusicService.instance != null) MusicService.instance.setSleepTimerMinutes(minutes); }

        @JavascriptInterface
        public String getState() {
            if (MusicService.instance == null) return "{}";
            return MusicService.instance.getStateJson().toString();
        }

        @JavascriptInterface
        public String getPref(String key, String fallback) { return prefs.getString(key, fallback); }
        @JavascriptInterface
        public void setPref(String key, String value) { prefs.edit().putString(key, value).apply(); }

        @JavascriptInterface
        public void setTrackGenre(String trackId, String genre) {
            if (trackId == null || trackId.isEmpty() || genre == null || genre.isEmpty()) return;
            try {
                JSONObject gm = loadGenreMap();
                gm.put(trackId, genre);
                saveGenreMap(gm);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void deleteTrack(String trackId, String uriStr) {
            runOnUiThread(() -> {
                try {
                    if (uriStr == null || uriStr.isEmpty()) {
                        evalJs("window.__onDeleteDone && window.__onDeleteDone(false, "
                                + JSONObject.quote(trackId != null ? trackId : "") + ", "
                                + JSONObject.quote("No se encontró el archivo") + ");");
                        return;
                    }
                    if (uriStr.startsWith("content://")) {
                        Uri uri = Uri.parse(uriStr);
                        try {
                            int rows = getContentResolver().delete(uri, null, null);
                            if (rows > 0) {
                                cleanupDeletedTrackMeta(trackId);
                                evalJs("window.__onDeleteDone && window.__onDeleteDone(true, "
                                        + JSONObject.quote(trackId) + ", "
                                        + JSONObject.quote("Canción eliminada del teléfono") + ");");
                                return;
                            }
                        } catch (SecurityException se) {
                            if (Build.VERSION.SDK_INT >= 30) {
                                pendingDeleteTrackId = trackId;
                                PendingIntent pi = MediaStore.createDeleteRequest(
                                        getContentResolver(), Collections.singletonList(uri));
                                startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE_TRACK, null, 0, 0, 0);
                                return;
                            }
                            throw se;
                        }
                        if (Build.VERSION.SDK_INT >= 30) {
                            pendingDeleteTrackId = trackId;
                            PendingIntent pi = MediaStore.createDeleteRequest(
                                    getContentResolver(), Collections.singletonList(uri));
                            startIntentSenderForResult(pi.getIntentSender(), REQ_DELETE_TRACK, null, 0, 0, 0);
                            return;
                        }
                        evalJs("window.__onDeleteDone && window.__onDeleteDone(false, "
                                + JSONObject.quote(trackId) + ", "
                                + JSONObject.quote("No se pudo eliminar este archivo") + ");");
                    } else {
                        File f = new File(uriStr);
                        boolean ok = f.exists() && f.delete();
                        if (ok) cleanupDeletedTrackMeta(trackId);
                        evalJs("window.__onDeleteDone && window.__onDeleteDone(" + ok + ", "
                                + JSONObject.quote(trackId) + ", "
                                + JSONObject.quote(ok ? "Canción eliminada del teléfono" : "No se pudo eliminar") + ");");
                    }
                } catch (Exception e) {
                    evalJs("window.__onDeleteDone && window.__onDeleteDone(false, "
                            + JSONObject.quote(trackId != null ? trackId : "") + ", "
                            + JSONObject.quote("Error al eliminar: " + e.getMessage()) + ");");
                }
            });
        }

        @JavascriptInterface
        public void downloadTrack(String urlStr, String fileName) {
            downloadTrackFull(urlStr, fileName, "", "");
        }

        @JavascriptInterface
        public void downloadTrackWithCover(String urlStr, String fileName, String coverUrl) {
            downloadTrackFull(urlStr, fileName, coverUrl, "");
        }

        @JavascriptInterface
        public void downloadTrackFull(String urlStr, String fileName, String coverUrl, String genreHint) {
            new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    String safe = (fileName != null ? fileName : "cancion.m4a")
                            .replaceAll("[^a-zA-Z0-9._\\- ()áéíóúÁÉÍÓÚñÑ]", "_")
                            .trim();
                    if (safe.isEmpty()) safe = "cancion_" + System.currentTimeMillis() + ".m4a";
                    if (!safe.contains(".")) safe += ".m4a";
                    String mime = mimeFromName(safe);

                    conn = (HttpURLConnection) new URL(urlStr).openConnection();
                    conn.setConnectTimeout(20000);
                    conn.setReadTimeout(240000);
                    conn.setInstanceFollowRedirects(true);
                    conn.setRequestProperty("User-Agent", "LivanPremium/5.0");
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
                    long total = conn.getContentLengthLong();

                    // Read YouTube auto-detected genre from Livan Server response header
                    String detectedGenre = (genreHint != null) ? genreHint.trim() : "";
                    String hdrUtf8 = conn.getHeaderField("X-Livan-Genre-Utf8");
                    if (hdrUtf8 != null && !hdrUtf8.isEmpty()) {
                        try {
                            String dec = URLDecoder.decode(hdrUtf8, "UTF-8").trim();
                            if (!dec.isEmpty() && !dec.equalsIgnoreCase("Otros")) detectedGenre = dec;
                        } catch (Exception ignored) {}
                    }
                    if (detectedGenre.isEmpty()) {
                        String hdrAscii = conn.getHeaderField("X-Livan-Genre");
                        if (hdrAscii != null && !hdrAscii.trim().isEmpty()) detectedGenre = hdrAscii.trim();
                    }
                    if (detectedGenre.isEmpty() || detectedGenre.equalsIgnoreCase("Otros")) {
                        detectedGenre = classifyLocalGenre("", safe, "", "");
                    }

                    boolean savedToPublicMusic = false;
                    String savedTrackId = null;
                    if (Build.VERSION.SDK_INT >= 29) {
                        try {
                            ContentResolver resolver = getContentResolver();
                            ContentValues values = new ContentValues();
                            values.put(MediaStore.Audio.Media.DISPLAY_NAME, safe);
                            values.put(MediaStore.Audio.Media.MIME_TYPE, mime);
                            values.put(MediaStore.Audio.Media.IS_MUSIC, 1);
                            values.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/AuraWave");
                            values.put(MediaStore.Audio.Media.IS_PENDING, 1);

                            Uri targetUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values);
                            if (targetUri != null) {
                                try (InputStream in = conn.getInputStream(); OutputStream out = resolver.openOutputStream(targetUri)) {
                                    if (out == null) throw new Exception("Stream nulo");
                                    copyWithProgress(in, out, total, safe);
                                }
                                ContentValues done = new ContentValues();
                                done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                                resolver.update(targetUri, done, null, null);
                                savedToPublicMusic = true;
                                try {
                                    savedTrackId = "ms_" + ContentUris.parseId(targetUri);
                                } catch (Exception ignored) {}
                            }
                        } catch (Exception ignored) {
                            savedToPublicMusic = false;
                        }
                    }

                    if (!savedToPublicMusic) {
                        File dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
                        if (dir == null) throw new Exception("Sin carpeta de música");
                        if (!dir.exists()) dir.mkdirs();
                        File outFile = new File(dir, safe);
                        try (InputStream in = conn.getInputStream(); FileOutputStream fos = new FileOutputStream(outFile)) {
                            copyWithProgress(in, fos, total, safe);
                        }
                        savedTrackId = "dl_" + Math.abs(outFile.getName().hashCode());
                        MediaScannerConnection.scanFile(MainActivity.this, new String[]{outFile.getAbsolutePath()}, null, null);
                    }

                    if (savedTrackId != null && !detectedGenre.isEmpty()) {
                        try {
                            JSONObject gm = loadGenreMap();
                            gm.put(savedTrackId, detectedGenre);
                            saveGenreMap(gm);
                        } catch (Exception ignored) {}
                    }

                    if (savedTrackId != null && coverUrl != null && coverUrl.startsWith("http")) {
                        try {
                            byte[] rawImg = fetchBytes(coverUrl, 10000);
                            if (rawImg != null && rawImg.length > 500) {
                                Bitmap bmp = BitmapFactory.decodeByteArray(rawImg, 0, rawImg.length);
                                byte[] jpg = bitmapToJpeg(bmp);
                                if (jpg != null && jpg.length > 500) {
                                    File cf = coverFileFor(savedTrackId);
                                    try (FileOutputStream fos = new FileOutputStream(cf)) {
                                        fos.write(jpg);
                                    }
                                    artMemCache.put(savedTrackId, bytesToDataUrl(jpg));
                                }
                            }
                        } catch (Exception ignored) {}
                    }

                    String genreLabel = (!detectedGenre.isEmpty() ? (" · Género: " + detectedGenre) : "");
                    String msg = JSONObject.quote("Guardada en Descargas" + genreLabel);
                    evalJs("window.__onDownloadDone && window.__onDownloadDone(true, " + msg + ");");
                } catch (Exception e) {
                    String msg = JSONObject.quote("Error al descargar: " + e.getMessage());
                    evalJs("window.__onDownloadDone && window.__onDownloadDone(false, " + msg + ");");
                } finally {
                    if (conn != null) conn.disconnect();
                }
            }).start();
        }

        private void copyWithProgress(InputStream in, OutputStream out, long total, String name) throws Exception {
            byte[] buf = new byte[16384];
            long readSum = 0;
            int lastPct = -1;
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                readSum += n;
                if (total > 0) {
                    int pct = (int) Math.min(100, (readSum * 100L) / total);
                    if (pct >= lastPct + 12) {
                        lastPct = pct;
                        evalJs("window.__onDownloadProgress && window.__onDownloadProgress(" + JSONObject.quote(name) + "," + pct + ");");
                    }
                }
            }
        }
    }
}
