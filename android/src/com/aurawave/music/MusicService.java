package com.aurawave.music;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Size;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

public class MusicService extends Service {
    public static final String CHANNEL_ID = "aurawave_playback_v3";
    public static final int NOTIF_ID = 101;

    public static final String ACTION_TOGGLE = "com.aurawave.music.TOGGLE";
    public static final String ACTION_PLAY = "com.aurawave.music.PLAY";
    public static final String ACTION_PAUSE = "com.aurawave.music.PAUSE";
    public static final String ACTION_NEXT = "com.aurawave.music.NEXT";
    public static final String ACTION_PREV = "com.aurawave.music.PREV";
    public static final String ACTION_FF = "com.aurawave.music.FF";
    public static final String ACTION_RW = "com.aurawave.music.RW";
    public static final String ACTION_STOP = "com.aurawave.music.STOP";

    public static class Track {
        public String id;
        public String title;
        public String artist;
        public String album;
        public String uri;
        public String quality;
        public String artUrl;
        public long duration;
        public boolean remote;
    }

    public static MusicService instance;

    private EmbeddedServer embeddedServer;
    private EmbeddedServer.LibraryProvider serverLibraryProvider;
    private MediaPlayer player;
    private MediaSession mediaSession;
    private Equalizer equalizer;
    private BassBoost bassBoost;
    private LoudnessEnhancer loudness;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private SharedPreferences prefs;

    private final List<Track> queue = new ArrayList<>();
    private final List<Integer> shuffleOrder = new ArrayList<>();
    private int shufflePos = -1;
    private int currentIndex = -1;
    private boolean isPreparing = false;
    private boolean resumeOnFocusGain = false;
    private boolean shuffle = false;
    private int repeatMode = 0; // 0=off, 1=all, 2=one
    private int eqPreset = 0;
    private int bassStrength = 300; // 0..1000
    private boolean loudnessOn = false;
    private final short[] customBands = new short[]{0, 0, 0, 0, 0};
    private long sleepEndMs = 0;
    private Bitmap currentArtBitmap = null;
    private String currentArtTrackId = "";
    private final Random random = new Random();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean noisyReceiverRegistered = false;
    private int headsetClickCount = 0;
    private final Runnable headsetClickRunner = () -> {
        int clicks = headsetClickCount;
        headsetClickCount = 0;
        if (clicks == 1) togglePlay();
        else if (clicks == 2) playNext();
        else if (clicks >= 3) playPrev();
    };

    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                pause();
            }
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = focusChange -> {
        if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
            resumeOnFocusGain = false;
            pause();
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            resumeOnFocusGain = (player != null && !isPreparing && player.isPlaying());
            pause();
        } else if (focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
            if (player != null) {
                try { player.setVolume(0.28f, 0.28f); } catch (Exception ignored) {}
            }
        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
            if (player != null) {
                try { player.setVolume(1f, 1f); } catch (Exception ignored) {}
            }
            if (resumeOnFocusGain) {
                resumeOnFocusGain = false;
                play();
            }
        }
    };

    private final Runnable sleepChecker = new Runnable() {
        @Override
        public void run() {
            if (sleepEndMs > 0 && System.currentTimeMillis() >= sleepEndMs) {
                sleepEndMs = 0;
                pause();
            }
            if (sleepEndMs > 0) handler.postDelayed(this, 1000);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        prefs = getSharedPreferences("aurawave_prefs", MODE_PRIVATE);
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        createChannel();
        initMediaSession();
        restoreSavedQueue();

        try {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(noisyReceiver, filter);
            }
            noisyReceiverRegistered = true;
        } catch (Exception ignored) {}
    }

    private void initMediaSession() {
        try {
            mediaSession = new MediaSession(this, "LivanPremiumMediaSession");
            mediaSession.setFlags(
                    MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                            | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            );

            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            mediaSession.setPlaybackToLocal(attrs);

            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent sessionPi = PendingIntent.getActivity(
                    this, 10, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            mediaSession.setSessionActivity(sessionPi);

            Intent mbIntent = new Intent(Intent.ACTION_MEDIA_BUTTON);
            mbIntent.setClass(this, MediaButtonReceiver.class);
            int mbFlags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent mbPi = PendingIntent.getBroadcast(this, 11, mbIntent, mbFlags);
            mediaSession.setMediaButtonReceiver(mbPi);

            mediaSession.setCallback(new MediaSession.Callback() {
                @Override
                public void onPlay() {
                    play();
                }

                @Override
                public void onPause() {
                    pause();
                }

                @Override
                public void onSkipToNext() {
                    playNext();
                }

                @Override
                public void onSkipToPrevious() {
                    playPrev();
                }

                @Override
                public void onSeekTo(long pos) {
                    seekTo((int) pos);
                }

                @Override
                public void onFastForward() {
                    seekRelative(10000);
                }

                @Override
                public void onRewind() {
                    seekRelative(-10000);
                }

                @Override
                public void onStop() {
                    pause();
                }

                @Override
                public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                    if (mediaButtonIntent != null) {
                        KeyEvent ke = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                        if (handleMediaKeyEvent(ke)) {
                            return true;
                        }
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent);
                }
            }, handler);

            updateMediaSessionMetadata();
            updateMediaSessionState();
        } catch (Exception ignored) {}
    }

    public boolean handleMediaKeyEvent(KeyEvent ke) {
        if (ke == null) return false;
        int code = ke.getKeyCode();
        boolean isMediaKey = (code == KeyEvent.KEYCODE_HEADSETHOOK
                || code == KeyEvent.KEYCODE_MEDIA_PLAY
                || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                || code == KeyEvent.KEYCODE_MEDIA_NEXT
                || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS
                || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                || code == KeyEvent.KEYCODE_MEDIA_REWIND
                || code == KeyEvent.KEYCODE_MEDIA_STOP);
        if (!isMediaKey) return false;
        if (ke.getAction() != KeyEvent.ACTION_DOWN) return true; // consume ACTION_UP cleanly
        if (ke.getRepeatCount() > 0) return true; // ignore long-press repeats
        return handleMediaKeyCode(code);
    }

    public boolean handleMediaKeyCode(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_HEADSETHOOK:
                handler.removeCallbacks(headsetClickRunner);
                headsetClickCount++;
                if (headsetClickCount >= 3) {
                    headsetClickCount = 0;
                    playPrev();
                } else {
                    handler.postDelayed(headsetClickRunner, 360);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                play();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                pause();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                togglePlay();
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                playNext();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                playPrev();
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                seekRelative(10000);
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                seekRelative(-10000);
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                pause();
                return true;
            default:
                return false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String act = intent.getAction();
            if (Intent.ACTION_MEDIA_BUTTON.equals(act)) {
                KeyEvent ke = intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                handleMediaKeyEvent(ke);
            } else if (ACTION_TOGGLE.equals(act)) {
                togglePlay();
            } else if (ACTION_PLAY.equals(act)) {
                play();
            } else if (ACTION_PAUSE.equals(act)) {
                pause();
            } else if (ACTION_NEXT.equals(act)) {
                playNext();
            } else if (ACTION_PREV.equals(act)) {
                playPrev();
            } else if (ACTION_FF.equals(act)) {
                seekRelative(10000);
            } else if (ACTION_RW.equals(act)) {
                seekRelative(-10000);
            } else if (ACTION_STOP.equals(act)) {
                pause();
                stopForeground(true);
                stopSelf();
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        stopEmbeddedServer();
        handler.removeCallbacks(sleepChecker);
        handler.removeCallbacks(headsetClickRunner);
        if (noisyReceiverRegistered) {
            try { unregisterReceiver(noisyReceiver); } catch (Exception ignored) {}
            noisyReceiverRegistered = false;
        }
        releasePlayer();
        if (mediaSession != null) {
            try {
                mediaSession.setActive(false);
                mediaSession.release();
            } catch (Exception ignored) {}
            mediaSession = null;
        }
        instance = null;
        QuickPlayTileService.requestTileUpdate(this);
        super.onDestroy();
    }

    public void setServerLibraryProvider(EmbeddedServer.LibraryProvider provider) {
        this.serverLibraryProvider = provider;
    }

    public synchronized JSONObject startEmbeddedServer() {
        if (embeddedServer != null && embeddedServer.isRunning()) {
            return getEmbeddedServerStatus();
        }
        EmbeddedServer.LibraryProvider p = this.serverLibraryProvider;
        if (p == null) {
            p = new EmbeddedServer.LibraryProvider() {
                @Override public JSONArray getTracksJson() { return new JSONArray(); }
                @Override public void onNewTrackUploaded(String fileName) {}
            };
        }
        int[] ports = new int[]{8090, 8091, 8095};
        for (int port : ports) {
            EmbeddedServer srv = new EmbeddedServer(getApplicationContext(), port, p);
            if (srv.start()) {
                embeddedServer = srv;
                updateForegroundNotification();
                break;
            }
        }
        return getEmbeddedServerStatus();
    }

    public synchronized JSONObject stopEmbeddedServer() {
        if (embeddedServer != null) {
            embeddedServer.stop();
            embeddedServer = null;
            updateForegroundNotification();
        }
        return getEmbeddedServerStatus();
    }

    public synchronized JSONObject getEmbeddedServerStatus() {
        JSONObject o = new JSONObject();
        try {
            boolean on = embeddedServer != null && embeddedServer.isRunning();
            int port = on ? embeddedServer.getPort() : 8090;
            String ip = EmbeddedServer.getLanIp();
            o.put("running", on);
            o.put("port", port);
            o.put("lanUrl", "http://" + ip + ":" + port);
            o.put("localUrl", "http://127.0.0.1:" + port);
        } catch (Exception ignored) {}
        return o;
    }

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build())
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception ignored) {}
    }

    private void saveQueuePrefs() {
        if (prefs == null) return;
        try {
            JSONArray arr = new JSONArray();
            int limit = Math.min(queue.size(), 1500);
            for (int i = 0; i < limit; i++) {
                Track t = queue.get(i);
                JSONObject o = new JSONObject();
                o.put("id", t.id);
                o.put("title", t.title);
                o.put("artist", t.artist);
                o.put("album", t.album);
                o.put("uri", t.uri);
                o.put("quality", t.quality);
                o.put("artUrl", t.artUrl != null ? t.artUrl : "");
                o.put("duration", t.duration);
                o.put("remote", t.remote);
                arr.put(o);
            }
            prefs.edit()
                    .putString("last_queue_json", arr.toString())
                    .putInt("last_queue_idx", Math.max(0, Math.min(currentIndex, Math.max(0, limit - 1))))
                    .putBoolean("last_shuffle_on", shuffle)
                    .apply();
        } catch (Exception ignored) {}
    }

    private void rebuildShuffleOrder(int anchorIndex) {
        shuffleOrder.clear();
        shufflePos = -1;
        if (queue.isEmpty()) return;
        List<Integer> rest = new ArrayList<>(queue.size());
        for (int i = 0; i < queue.size(); i++) {
            if (i != anchorIndex) rest.add(i);
        }
        Collections.shuffle(rest, random);
        if (anchorIndex >= 0 && anchorIndex < queue.size()) {
            shuffleOrder.add(anchorIndex);
            shuffleOrder.addAll(rest);
            shufflePos = 0;
        } else {
            shuffleOrder.addAll(rest);
            shufflePos = 0;
        }
    }

    private void syncShufflePosFor(int idx) {
        if (!shuffle || queue.isEmpty()) return;
        if (shuffleOrder.size() != queue.size()) {
            rebuildShuffleOrder(idx);
            return;
        }
        int found = shuffleOrder.indexOf(idx);
        if (found >= 0) {
            shufflePos = found;
        } else {
            rebuildShuffleOrder(idx);
        }
    }

    private void restoreSavedQueue() {
        if (prefs == null || !queue.isEmpty()) return;
        try {
            shuffle = prefs.getBoolean("last_shuffle_on", false);
            String raw = prefs.getString("last_queue_json", "");
            if (raw == null || raw.isEmpty()) return;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Track t = new Track();
                t.id = o.optString("id", String.valueOf(i));
                t.title = o.optString("title", "Sin título");
                t.artist = o.optString("artist", "Desconocido");
                t.album = o.optString("album", "Biblioteca");
                t.uri = o.optString("uri", "");
                t.quality = o.optString("quality", "HQ");
                t.artUrl = o.optString("artUrl", "");
                t.duration = o.optLong("duration", 0);
                t.remote = o.optBoolean("remote", t.uri.startsWith("http"));
                if (!t.uri.isEmpty()) queue.add(t);
            }
            if (!queue.isEmpty()) {
                int savedIdx = prefs.getInt("last_queue_idx", 0);
                currentIndex = Math.max(0, Math.min(savedIdx, queue.size() - 1));
                if (shuffle) rebuildShuffleOrder(currentIndex);
            }
        } catch (Exception ignored) {}
    }

    public synchronized void setQueueAndPlay(JSONArray arr, int startIdx) {
        queue.clear();
        shuffleOrder.clear();
        shufflePos = -1;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Track t = new Track();
            t.id = o.optString("id", String.valueOf(i));
            t.title = o.optString("title", "Sin título");
            t.artist = o.optString("artist", "Desconocido");
            t.album = o.optString("album", "Biblioteca");
            t.uri = o.optString("uri", "");
            t.quality = o.optString("quality", "HQ");
            t.artUrl = o.optString("artUrl", "");
            t.duration = o.optLong("duration", 0);
            t.remote = o.optBoolean("remote", t.uri.startsWith("http"));
            if (!t.uri.isEmpty()) queue.add(t);
        }
        if (queue.isEmpty()) return;
        currentIndex = Math.max(0, Math.min(startIdx, queue.size() - 1));
        if (shuffle) rebuildShuffleOrder(currentIndex);
        saveQueuePrefs();
        playIndex(currentIndex);
    }

    public synchronized void playIndex(int idx) {
        if (queue.isEmpty() || idx < 0 || idx >= queue.size()) return;
        currentIndex = idx;
        if (shuffle) syncShufflePosFor(idx);
        saveQueuePrefs();
        Track track = queue.get(idx);
        releasePlayer();
        loadCoverBitmapAsync(track);

        try {
            requestAudioFocus();
            if (mediaSession != null) mediaSession.setActive(true);
            player = new MediaPlayer();
            player.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build());

            if (track.uri.startsWith("content://")) {
                player.setDataSource(getApplicationContext(), Uri.parse(track.uri));
            } else {
                player.setDataSource(track.uri);
            }

            isPreparing = true;
            player.setOnPreparedListener(mp -> {
                isPreparing = false;
                try {
                    int realDur = mp.getDuration();
                    if (realDur > 0) track.duration = realDur;
                } catch (Exception ignored) {}
                attachAudioEffects(mp.getAudioSessionId());
                mp.start();
                syncMediaSessionAndNotification();
            });
            player.setOnSeekCompleteListener(mp -> updateMediaSessionState());
            player.setOnCompletionListener(mp -> {
                if (repeatMode == 2) {
                    mp.seekTo(0);
                    mp.start();
                    syncMediaSessionAndNotification();
                } else {
                    playNext();
                }
            });
            player.setOnErrorListener((mp, what, extra) -> {
                isPreparing = false;
                syncMediaSessionAndNotification();
                return true;
            });
            player.prepareAsync();
            syncMediaSessionAndNotification();
        } catch (Exception e) {
            isPreparing = false;
            syncMediaSessionAndNotification();
        }
    }

    public void notifyCoverCached(String trackId) {
        Track cur = getCurrentTrack();
        if (cur != null && trackId != null && trackId.equals(cur.id)) {
            loadCoverBitmapAsync(cur);
        }
    }

    private Bitmap decodeSafeBitmap(byte[] raw) {
        if (raw == null || raw.length == 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
            int maxDim = Math.max(bounds.outWidth, bounds.outHeight);
            int sample = 1;
            while (maxDim / sample > 512) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
            return scaleDownBitmap(bmp, 384);
        } catch (Exception e) {
            return null;
        }
    }

    private Bitmap scaleDownBitmap(Bitmap bmp, int maxSize) {
        if (bmp == null) return null;
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        if (w <= maxSize && h <= maxSize) return bmp;
        float ratio = Math.min((float) maxSize / w, (float) maxSize / h);
        int nw = Math.max(1, Math.round(w * ratio));
        int nh = Math.max(1, Math.round(h * ratio));
        Bitmap scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true);
        if (scaled != bmp) bmp.recycle();
        return scaled;
    }

    private void loadCoverBitmapAsync(Track track) {
        final String targetId = track != null && track.id != null ? track.id : "";
        currentArtBitmap = null;
        currentArtTrackId = targetId;
        if (track == null) return;

        new Thread(() -> {
            Bitmap bmp = null;
            try {
                // 1. Check cached cover saved by MainActivity (YouTube/iTunes/Local cache)
                if (!targetId.isEmpty()) {
                    String safe = targetId.replaceAll("[^a-zA-Z0-9_-]", "_");
                    File cached = new File(new File(getFilesDir(), "covers"), safe + ".jpg");
                    if (cached.exists() && cached.length() > 300) {
                        bmp = scaleDownBitmap(BitmapFactory.decodeFile(cached.getAbsolutePath()), 384);
                    }
                }

                // 2. Android 10+ MediaStore thumbnail
                if (bmp == null && !track.remote && Build.VERSION.SDK_INT >= 29
                        && track.uri != null && track.uri.startsWith("content://")) {
                    try {
                        Bitmap thumb = getContentResolver().loadThumbnail(Uri.parse(track.uri), new Size(384, 384), null);
                        bmp = scaleDownBitmap(thumb, 384);
                    } catch (Exception ignored) {}
                }

                // 3. Embedded audio artwork
                if (bmp == null && !track.remote && track.uri != null && !track.uri.isEmpty()) {
                    MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                    try {
                        if (track.uri.startsWith("content://")) {
                            mmr.setDataSource(getApplicationContext(), Uri.parse(track.uri));
                        } else {
                            mmr.setDataSource(track.uri);
                        }
                        byte[] art = mmr.getEmbeddedPicture();
                        bmp = decodeSafeBitmap(art);
                    } catch (Exception ignored) {
                    } finally {
                        try { mmr.release(); } catch (Exception ignored) {}
                    }
                }

                // 4. Remote art URL (YouTube / iTunes stream)
                if (bmp == null && track.artUrl != null && track.artUrl.startsWith("http")) {
                    HttpURLConnection conn = null;
                    try {
                        conn = (HttpURLConnection) new URL(track.artUrl).openConnection();
                        conn.setConnectTimeout(6000);
                        conn.setReadTimeout(6000);
                        conn.setInstanceFollowRedirects(true);
                        if (conn.getResponseCode() >= 200 && conn.getResponseCode() < 300) {
                            try (InputStream in = conn.getInputStream(); ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) > 0) baos.write(buf, 0, n);
                                bmp = decodeSafeBitmap(baos.toByteArray());
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                }
            } catch (Exception ignored) {}

            final Bitmap finalBmp = bmp;
            if (finalBmp != null) {
                handler.post(() -> {
                    Track cur = getCurrentTrack();
                    if (cur != null && targetId.equals(cur.id)) {
                        currentArtBitmap = finalBmp;
                        currentArtTrackId = targetId;
                        syncMediaSessionAndNotification();
                    }
                });
            }
        }).start();
    }

    public synchronized void play() {
        if (isPreparing) return;
        if (player != null) {
            if (!player.isPlaying()) {
                requestAudioFocus();
                if (mediaSession != null) mediaSession.setActive(true);
                player.start();
                syncMediaSessionAndNotification();
            }
            return;
        }
        if (queue.isEmpty()) restoreSavedQueue();
        if (!queue.isEmpty()) {
            int idx = (currentIndex >= 0 && currentIndex < queue.size()) ? currentIndex : 0;
            playIndex(idx);
        }
    }

    public synchronized void togglePlay() {
        if (isPreparing) return;
        if (player == null) {
            play();
            return;
        }
        if (player.isPlaying()) {
            resumeOnFocusGain = false;
            player.pause();
            syncMediaSessionAndNotification();
        } else {
            requestAudioFocus();
            if (mediaSession != null) mediaSession.setActive(true);
            player.start();
            syncMediaSessionAndNotification();
        }
    }

    public synchronized void pause() {
        if (player != null && !isPreparing && player.isPlaying()) {
            player.pause();
            syncMediaSessionAndNotification();
        }
    }

    public synchronized void playNext() {
        if (queue.isEmpty()) restoreSavedQueue();
        if (queue.isEmpty()) return;
        if (shuffle && queue.size() > 1) {
            if (shuffleOrder.size() != queue.size() || shufflePos < 0) {
                rebuildShuffleOrder(currentIndex);
            }
            int nextPos = shufflePos + 1;
            if (nextPos >= shuffleOrder.size()) {
                // Todas las canciones ya sonaron una vez sin repetirse:
                // barajar un ciclo nuevo evitando repetir la última canción al inicio
                int lastIdx = currentIndex;
                List<Integer> fresh = new ArrayList<>(queue.size());
                for (int i = 0; i < queue.size(); i++) fresh.add(i);
                Collections.shuffle(fresh, random);
                if (fresh.size() > 1 && fresh.get(0) == lastIdx) {
                    Collections.swap(fresh, 0, fresh.size() - 1);
                }
                shuffleOrder.clear();
                shuffleOrder.addAll(fresh);
                if (repeatMode == 1 || repeatMode == 0) {
                    shufflePos = 0;
                    playIndex(shuffleOrder.get(0));
                } else {
                    pause();
                }
                return;
            }
            shufflePos = nextPos;
            playIndex(shuffleOrder.get(shufflePos));
            return;
        }
        int next = currentIndex + 1;
        if (next >= queue.size()) {
            if (repeatMode == 1) next = 0;
            else {
                pause();
                return;
            }
        }
        playIndex(next);
    }

    public synchronized void playPrev() {
        if (queue.isEmpty()) restoreSavedQueue();
        if (queue.isEmpty()) return;
        if (player != null && !isPreparing && player.getCurrentPosition() > 3500) {
            player.seekTo(0);
            syncMediaSessionAndNotification();
            return;
        }
        if (shuffle && queue.size() > 1) {
            if (shuffleOrder.size() != queue.size() || shufflePos < 0) {
                rebuildShuffleOrder(currentIndex);
            }
            int prevPos = shufflePos - 1;
            if (prevPos < 0) prevPos = shuffleOrder.size() - 1;
            shufflePos = prevPos;
            playIndex(shuffleOrder.get(shufflePos));
            return;
        }
        int prev = currentIndex - 1;
        if (prev < 0) prev = queue.size() - 1;
        playIndex(prev);
    }

    public synchronized void seekTo(int ms) {
        if (player != null && !isPreparing) {
            try {
                int dur = Math.max(0, player.getDuration());
                int clamped = dur > 0 ? Math.max(0, Math.min(ms, dur)) : Math.max(0, ms);
                player.seekTo(clamped);
                updateMediaSessionState();
            } catch (Exception ignored) {}
        }
    }

    public synchronized void seekRelative(int deltaMs) {
        if (player != null && !isPreparing) {
            try {
                seekTo(player.getCurrentPosition() + deltaMs);
            } catch (Exception ignored) {}
        }
    }

    public synchronized void setShuffle(boolean val) {
        shuffle = val;
        if (shuffle && !queue.isEmpty()) {
            rebuildShuffleOrder(currentIndex);
        } else {
            shuffleOrder.clear();
            shufflePos = -1;
        }
        if (prefs != null) prefs.edit().putBoolean("last_shuffle_on", shuffle).apply();
    }
    public void setRepeatMode(int mode) { repeatMode = mode % 3; }

    public void setSleepTimerMinutes(int minutes) {
        handler.removeCallbacks(sleepChecker);
        if (minutes <= 0) {
            sleepEndMs = 0;
        } else {
            sleepEndMs = System.currentTimeMillis() + (long) minutes * 60_000L;
            handler.postDelayed(sleepChecker, 1000);
        }
    }

    public void applyEqPreset(int preset) {
        eqPreset = preset;
        short[][] presets = new short[][]{
                {0, 0, 0, 0, 0},
                {750, 500, 50, 120, 220},
                {320, 220, 40, 260, 420},
                {480, 180, -80, 320, 520},
                {640, 340, 120, 380, 580},
                {-120, 180, 480, 380, 140}
        };
        if (preset >= 0 && preset < presets.length) {
            System.arraycopy(presets[preset], 0, customBands, 0, 5);
            pushAudioEffects();
        }
    }

    public void setBandPercent(int band, int percent) {
        if (band < 0 || band >= 5) return;
        eqPreset = -1;
        customBands[band] = (short) Math.max(-1000, Math.min(1000, percent * 10));
        pushAudioEffects();
    }

    public void setBassStrength(int pct) {
        bassStrength = Math.max(0, Math.min(1000, pct * 10));
        pushAudioEffects();
    }

    public void setLoudnessEnabled(boolean on) {
        loudnessOn = on;
        pushAudioEffects();
    }

    private void attachAudioEffects(int sessionId) {
        releaseEffects();
        try {
            equalizer = new Equalizer(0, sessionId);
            equalizer.setEnabled(true);
        } catch (Exception ignored) { equalizer = null; }
        try {
            bassBoost = new BassBoost(0, sessionId);
            bassBoost.setEnabled(true);
        } catch (Exception ignored) { bassBoost = null; }
        try {
            loudness = new LoudnessEnhancer(sessionId);
            loudness.setTargetGain(350);
            loudness.setEnabled(loudnessOn);
        } catch (Exception ignored) { loudness = null; }
        pushAudioEffects();
    }

    private void pushAudioEffects() {
        if (equalizer != null) {
            try {
                short numBands = equalizer.getNumberOfBands();
                short[] range = equalizer.getBandLevelRange();
                for (short i = 0; i < Math.min(5, numBands); i++) {
                    short val = (short) Math.max(range[0], Math.min(range[1], customBands[i]));
                    equalizer.setBandLevel(i, val);
                }
            } catch (Exception ignored) {}
        }
        if (bassBoost != null) {
            try { bassBoost.setStrength((short) bassStrength); } catch (Exception ignored) {}
        }
        if (loudness != null) {
            try { loudness.setEnabled(loudnessOn); } catch (Exception ignored) {}
        }
    }

    private void releaseEffects() {
        if (equalizer != null) { try { equalizer.release(); } catch (Exception ignored) {} equalizer = null; }
        if (bassBoost != null) { try { bassBoost.release(); } catch (Exception ignored) {} bassBoost = null; }
        if (loudness != null) { try { loudness.release(); } catch (Exception ignored) {} loudness = null; }
    }

    public synchronized void stopIfPlaying(String trackId) {
        if (trackId == null || trackId.isEmpty()) return;
        Track cur = getCurrentTrack();
        if (cur != null && trackId.equals(cur.id)) {
            releasePlayer();
            queue.remove(currentIndex);
            currentIndex = -1;
            syncMediaSessionAndNotification();
        } else {
            queue.removeIf(t -> trackId.equals(t.id));
        }
    }

    public synchronized Track getCurrentTrack() {
        return (currentIndex >= 0 && currentIndex < queue.size()) ? queue.get(currentIndex) : null;
    }

    public synchronized boolean isCurrentlyPlaying() {
        return player != null && !isPreparing && player.isPlaying();
    }

    public synchronized void refreshWatchSync() {
        if (mediaSession != null && getCurrentTrack() != null) {
            mediaSession.setActive(true);
        }
        syncMediaSessionAndNotification();
    }

    public synchronized JSONObject getQueueJson() {
        JSONObject out = new JSONObject();
        try {
            JSONArray arr = new JSONArray();
            if (shuffle && shuffleOrder.size() == queue.size() && !queue.isEmpty()) {
                for (int pos = 0; pos < shuffleOrder.size(); pos++) {
                    int realIdx = shuffleOrder.get(pos);
                    Track t = queue.get(realIdx);
                    JSONObject o = new JSONObject();
                    o.put("index", realIdx);
                    o.put("id", t.id);
                    o.put("title", t.title);
                    o.put("artist", t.artist);
                    o.put("duration", t.duration);
                    o.put("quality", t.quality);
                    o.put("remote", t.remote);
                    arr.put(o);
                }
                out.put("currentIndex", shufflePos);
                out.put("tracks", arr);
                out.put("shuffled", true);
            } else {
                for (int i = 0; i < queue.size(); i++) {
                    Track t = queue.get(i);
                    JSONObject o = new JSONObject();
                    o.put("index", i);
                    o.put("id", t.id);
                    o.put("title", t.title);
                    o.put("artist", t.artist);
                    o.put("duration", t.duration);
                    o.put("quality", t.quality);
                    o.put("remote", t.remote);
                    arr.put(o);
                }
                out.put("currentIndex", currentIndex);
                out.put("tracks", arr);
                out.put("shuffled", false);
            }
        } catch (Exception ignored) {}
        return out;
    }

    public synchronized JSONObject getStateJson() {
        JSONObject obj = new JSONObject();
        try {
            Track cur = getCurrentTrack();
            boolean playing = player != null && !isPreparing && player.isPlaying();
            int pos = (player != null && !isPreparing) ? player.getCurrentPosition() : 0;
            int dur = (player != null && !isPreparing) ? Math.max(0, player.getDuration()) : (cur != null ? (int) cur.duration : 0);

            obj.put("hasTrack", cur != null);
            obj.put("id", cur != null ? cur.id : "");
            obj.put("title", cur != null ? cur.title : "LIVAN PREMIUM");
            obj.put("artist", cur != null ? cur.artist : "Usuario LIVAN VIP");
            obj.put("album", cur != null ? cur.album : "");
            obj.put("quality", cur != null ? cur.quality : "HQ");
            obj.put("uri", cur != null ? cur.uri : "");
            obj.put("remote", cur != null && cur.remote);
            obj.put("isPlaying", playing);
            obj.put("isPreparing", isPreparing);
            obj.put("position", pos);
            obj.put("duration", dur);
            obj.put("queueSize", queue.size());
            obj.put("queueIndex", currentIndex);
            obj.put("sessionActive", mediaSession != null && mediaSession.isActive());
            obj.put("shuffle", shuffle);
            obj.put("repeatMode", repeatMode);
            obj.put("eqPreset", eqPreset);
            obj.put("bassPct", bassStrength / 10);
            obj.put("loudnessOn", loudnessOn);
            JSONArray bands = new JSONArray();
            for (short b : customBands) bands.put(b / 10);
            obj.put("eqBands", bands);
            long remSec = sleepEndMs > 0 ? Math.max(0, (sleepEndMs - System.currentTimeMillis()) / 1000) : 0;
            obj.put("sleepSec", remSec);
        } catch (Exception ignored) {}
        return obj;
    }

    private void releasePlayer() {
        releaseEffects();
        if (player != null) {
            try {
                player.stop();
                player.reset();
                player.release();
            } catch (Exception ignored) {}
            player = null;
        }
    }

    private void syncMediaSessionAndNotification() {
        updateMediaSessionMetadata();
        updateMediaSessionState();
        updateForegroundNotification();
        QuickPlayTileService.requestTileUpdate(this);
    }

    private void updateMediaSessionMetadata() {
        if (mediaSession == null) return;
        try {
            Track cur = getCurrentTrack();
            String title = cur != null ? cur.title : "LIVAN PREMIUM";
            String artist = cur != null ? cur.artist : "Usuario LIVAN VIP";
            String album = (cur != null && cur.album != null && !cur.album.isEmpty()) ? cur.album : "LIVAN PREMIUM";
            long dur = 0;
            if (player != null && !isPreparing) {
                try { dur = Math.max(0, player.getDuration()); } catch (Exception ignored) {}
            }
            if (dur <= 0 && cur != null && cur.duration > 0) dur = cur.duration;

            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, cur != null ? cur.id : "livan_idle")
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                    .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist);

            if (dur > 0) {
                mb.putLong(MediaMetadata.METADATA_KEY_DURATION, dur);
            }

            if (currentArtBitmap != null && !currentArtBitmap.isRecycled()
                    && cur != null && currentArtTrackId.equals(cur.id)) {
                mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentArtBitmap);
                mb.putBitmap(MediaMetadata.METADATA_KEY_ART, currentArtBitmap);
                mb.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, currentArtBitmap);
            }

            mediaSession.setMetadata(mb.build());
        } catch (Exception ignored) {}
    }

    private void updateMediaSessionState() {
        if (mediaSession == null) return;
        try {
            Track cur = getCurrentTrack();
            boolean playing = player != null && !isPreparing && player.isPlaying();
            long pos = 0;
            if (player != null && !isPreparing) {
                try { pos = Math.max(0, player.getCurrentPosition()); } catch (Exception ignored) {}
            }

            int state;
            float speed;
            if (isPreparing) {
                state = PlaybackState.STATE_BUFFERING;
                speed = 0f;
            } else if (playing) {
                state = PlaybackState.STATE_PLAYING;
                speed = 1.0f;
            } else if (cur != null) {
                state = PlaybackState.STATE_PAUSED;
                speed = 0f;
            } else {
                state = PlaybackState.STATE_STOPPED;
                speed = 0f;
            }

            long actions = PlaybackState.ACTION_PLAY
                    | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE
                    | PlaybackState.ACTION_SKIP_TO_NEXT
                    | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_SEEK_TO
                    | PlaybackState.ACTION_FAST_FORWARD
                    | PlaybackState.ACTION_REWIND
                    | PlaybackState.ACTION_STOP;

            PlaybackState pbState = new PlaybackState.Builder()
                    .setActions(actions)
                    .setState(state, pos, speed, SystemClock.elapsedRealtime())
                    .build();

            mediaSession.setPlaybackState(pbState);
            if (cur != null && !mediaSession.isActive()) {
                mediaSession.setActive(true);
            }
        } catch (Exception ignored) {}
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "LIVAN PREMIUM Reproducción",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Controles Hi-Fi y sincronización con Samsung Galaxy Fit3");
            ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            ch.setShowBadge(false);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private PendingIntent serviceIntent(String action, int reqCode) {
        Intent i = new Intent(this, MusicService.class).setAction(action);
        return PendingIntent.getService(this, reqCode, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateForegroundNotification() {
        Track cur = getCurrentTrack();
        String title = cur != null ? cur.title : "LIVAN PREMIUM";
        String artist = cur != null ? cur.artist : "Usuario LIVAN VIP";
        boolean playing = player != null && !isPreparing && player.isPlaying();

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);

        Notification.MediaStyle mediaStyle = new Notification.MediaStyle()
                .setShowActionsInCompactView(0, 1, 2);
        if (mediaSession != null) {
            mediaStyle.setMediaSession(mediaSession.getSessionToken());
        }

        builder.setSmallIcon(R.drawable.ic_tile_music)
                .setContentTitle(title)
                .setContentText(artist)
                .setSubText("LIVAN PREMIUM")
                .setContentIntent(contentPi)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setShowWhen(false)
                .setOnlyAlertOnce(true)
                .setOngoing(playing)
                .addAction(android.R.drawable.ic_media_previous, "Anterior", serviceIntent(ACTION_PREV, 1))
                .addAction(
                        playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
                        playing ? "Pausar" : "Reproducir",
                        serviceIntent(ACTION_TOGGLE, 2))
                .addAction(android.R.drawable.ic_media_next, "Siguiente", serviceIntent(ACTION_NEXT, 3))
                .setStyle(mediaStyle);

        if (currentArtBitmap != null && !currentArtBitmap.isRecycled()) {
            builder.setLargeIcon(currentArtBitmap);
        }

        Notification notif = builder.build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Exception ignored) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, notif);
        }
    }
}
