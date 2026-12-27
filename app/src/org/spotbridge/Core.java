package org.spotbridge;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.LruCache;
import android.util.SparseArray;

import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/**
 * Process-wide state: owns the native engine, the audio output and everything the user
 * interface shows. Lives as long as the process; the activity and the service come and go.
 */
final class Core implements Native.Listener, AudioManager.OnAudioFocusChangeListener {
    private static final String TAG = "SpotBridge";

    interface Callback {
        void onResult(boolean ok, byte[] data);
    }

    /** Stands in for the native engine in user interface tests (see src-test). */
    interface Backend {
        void command(int command, int argument);

        void load(String spec) throws Exception;

        void request(String kind, String argument, Callback callback);
    }

    interface ImageCallback {
        void onImage(String url, Bitmap bitmap);
    }

    private static Core instance;

    static synchronized Core get(Context context) {
        if (instance == null) {
            instance = new Core(context.getApplicationContext());
        }
        return instance;
    }

    final Context context;
    final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Mdns mdns;

    // ---- State, main thread only -----------------------------------------------------------

    /** starting | login | connecting | connected | offline | stopped | fatal */
    String phase = "starting";
    String phaseMessage = "";
    String user = "";
    String code = "";
    String codeUrl = "";
    String codeError = "";
    String loginNotice = "";

    String trackUri = "";
    String trackName = "";
    String trackArtists = "";
    String trackAlbum = "";
    String coverUrl = "";
    int durationMs;
    /** playing | paused | loading | stopped */
    String playState = "stopped";
    boolean shuffle;
    boolean active;
    private int positionMs;
    private long positionAt;

    /** Shown once by the activity, then cleared. */
    String toast;

    /** The navigation stack of the activity; kept here so it survives the activity. */
    final ArrayList<Object> pages = new ArrayList<Object>();

    Runnable uiListener;
    Runnable serviceListener;
    Backend backend;

    private final ArrayList<String> log = new ArrayList<String>();
    private boolean started;
    private boolean quitting;

    private Core(Context context) {
        this.context = context;
        this.prefs = context.getSharedPreferences("spotbridge", Context.MODE_PRIVATE);
        this.mdns = new Mdns(context, this);
    }

    String deviceName() {
        String model = Build.MODEL == null ? "" : Build.MODEL.trim();
        String fallback = model.length() == 0 ? "SpotBridge" : "SpotBridge " + model;
        return prefs.getString("deviceName", fallback);
    }

    String deviceId() {
        String id = prefs.getString("deviceId", null);
        if (id == null || id.length() != 40) {
            byte[] random = new byte[20];
            new SecureRandom().nextBytes(random);
            StringBuilder sb = new StringBuilder();
            for (byte b : random) {
                sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            }
            id = sb.toString();
            prefs.edit().putString("deviceId", id).commit();
        }
        return id;
    }

    int bitrate() {
        return prefs.getInt("bitrate", 160);
    }

    /** Starts the native engine once. */
    void start() {
        if (started || backend != null) {
            return;
        }
        started = true;
        if (!Native.LOADED) {
            phase = "fatal";
            phaseMessage = "Die native Bibliothek konnte nicht geladen werden:\n" + Native.LOAD_ERROR;
            addLog("E " + phaseMessage);
            return;
        }
        addLog("I SpotBridge auf Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT
                + "), " + Build.MANUFACTURER + " " + Build.MODEL + ", " + Build.CPU_ABI);
        boolean ok = Native.start(context.getFilesDir().getAbsolutePath(),
                context.getCacheDir().getAbsolutePath(), deviceName(), deviceId(), bitrate(), this,
                audioBuffer);
        if (!ok) {
            phase = "fatal";
            phaseMessage = "Der Wiedergabe-Kern konnte nicht gestartet werden.";
        }
    }

    boolean isQuitting() {
        return quitting;
    }

    /** Stops everything and ends the process (the engine cannot be restarted within it). */
    void quit() {
        quitting = true;
        if (Native.LOADED) {
            Native.command(Native.SHUTDOWN, 0);
        }
        mdns.stop();
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        }, 4000);
        // Sooner, as soon as the engine reports that it has signed off (see handleEvent).
    }

    void logout() {
        command(Native.LOGOUT, 0);
        pages.clear();
        clearTrack();
        notifyListeners();
    }

    boolean isPlaying() {
        return "playing".equals(playState);
    }

    boolean hasTrack() {
        return trackUri.length() > 0;
    }

    int position() {
        int pos = positionMs;
        if (isPlaying()) {
            pos += (int) (SystemClock.elapsedRealtime() - positionAt);
        }
        if (durationMs > 0 && pos > durationMs) {
            pos = durationMs;
        }
        return Math.max(pos, 0);
    }

    private void setPosition(int ms) {
        positionMs = ms;
        positionAt = SystemClock.elapsedRealtime();
    }

    private void clearTrack() {
        trackUri = trackName = trackArtists = trackAlbum = coverUrl = "";
        durationMs = 0;
        playState = "stopped";
        setPosition(0);
    }

    // ---- Commands --------------------------------------------------------------------------

    void command(int command, int argument) {
        if (backend != null) {
            backend.command(command, argument);
        } else if (Native.LOADED) {
            Native.command(command, argument);
        }
    }

    /** A second of test tone through the same audio output as the music, without Spotify. */
    void testTone() {
        if (sinkRunning) {
            toast = "Der Testton geht nur, solange keine Musik läuft.";
            notifyListeners();
        } else if (backend == null && Native.LOADED) {
            addLog("I Testton");
            Native.command(Native.TEST_TONE, 0);
        }
    }

    void seek(int ms) {
        setPosition(ms);
        command(Native.SEEK, ms);
    }

    /** The most tracks handed over as a plain list; more make the player state unwieldy. */
    private static final int MAX_BEFORE = 100, MAX_AFTER = 400;

    /** What a context was started at, to check that Spotify really starts there. */
    private String expectedUri;
    private ArrayList<String> fallbackUris;
    private int loadSerial;
    /** Whether the engine is delivering audio at the moment (set on its player thread). */
    private volatile boolean sinkRunning;

    /**
     * Plays a context (playlist, album), starting at {@code trackUri}. {@code uris} is the
     * track list as shown, in case the context turns out not to start at that track.
     */
    void playContext(String contextUri, String trackUri, ArrayList<String> uris) {
        try {
            JSONObject spec = new JSONObject();
            spec.put("context", contextUri);
            spec.put("track", trackUri);
            spec.put("shuffle", shuffle);
            if (load(spec)) {
                expectedUri = trackUri;
                fallbackUris = uris;
            }
        } catch (Exception e) {
            addLog("E " + e);
        }
    }

    /** Plays a plain list of tracks, starting at {@code index}. */
    void playTracks(ArrayList<String> uris, int index) {
        try {
            // Long lists: the part around the chosen track.
            int from = Math.max(0, index - MAX_BEFORE);
            int to = Math.min(uris.size(), index + MAX_AFTER);
            JSONObject spec = new JSONObject();
            spec.put("tracks", new org.json.JSONArray(uris.subList(from, to)));
            spec.put("index", index - from);
            spec.put("shuffle", shuffle);
            load(spec);
        } catch (Exception e) {
            addLog("E " + e);
        }
    }

    private boolean load(JSONObject spec) {
        expectedUri = null;
        fallbackUris = null;
        if (!"connected".equals(phase)) {
            toast = "Keine Verbindung zu Spotify.";
            notifyListeners();
            return false;
        }
        playState = "loading";
        watchLoading();
        notifyListeners();
        if (backend != null) {
            try {
                backend.load(spec.toString());
            } catch (Exception e) {
                addLog("E " + e);
            }
        } else {
            Native.load(spec.toString());
        }
        return true;
    }

    /** Nothing reports a start that failed, so "loading" is given up on after a while. */
    private void watchLoading() {
        final int serial = ++loadSerial;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (serial == loadSerial && "loading".equals(playState)) {
                    // What is certain is whether sound is being put out at the moment.
                    playState = sinkRunning ? "playing" : hasTrack() ? "paused" : "stopped";
                    expectedUri = null;
                    fallbackUris = null;
                    toast = "Die Wiedergabe konnte nicht gestartet werden.";
                    addLog("W Keine Rückmeldung auf den Wiedergabestart");
                    notifyListeners();
                }
            }
        }, 25000);
    }

    /** Called with the track a load actually led to. */
    private void checkStart(String uri) {
        String expected = expectedUri;
        ArrayList<String> uris = fallbackUris;
        expectedUri = null;
        fallbackUris = null;
        if (expected == null || uris == null || uri.length() == 0 || uri.equals(expected)) {
            return;
        }
        // Long contexts arrive in pieces; a track beyond the first piece is not found and
        // the context starts at its beginning instead. Play the list as shown then.
        int index = uris.indexOf(expected);
        if (index >= 0) {
            addLog("I Kontext begann nicht beim gewählten Titel, spiele die Liste direkt");
            playTracks(uris, index);
        }
    }

    // ---- Requests --------------------------------------------------------------------------

    private final SparseArray<Callback> callbacks = new SparseArray<Callback>();
    private int nextRequest = 1;

    /** Asynchronous request to the engine; the callback runs on the main thread. */
    void request(String kind, String argument, Callback callback) {
        if (backend != null) {
            backend.request(kind, argument, callback);
            return;
        }
        if (!Native.LOADED) {
            callback.onResult(false, new byte[0]);
            return;
        }
        int id = nextRequest++;
        callbacks.put(id, callback);
        Native.request(id, kind, argument);
    }

    @Override
    public void onResult(final int id, final boolean ok, final byte[] data) {
        main.post(new Runnable() {
            @Override
            public void run() {
                Callback callback = callbacks.get(id);
                callbacks.remove(id);
                if (callback != null) {
                    callback.onResult(ok, data);
                }
            }
        });
    }

    // ---- Cover art -------------------------------------------------------------------------

    private final LruCache<String, Bitmap> images = new LruCache<String, Bitmap>(
            (int) Math.min(Runtime.getRuntime().maxMemory() / 8, 12 * 1024 * 1024)) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return value.getRowBytes() * value.getHeight();
        }
    };
    private final HashMap<String, ArrayList<ImageCallback>> imageWaiters =
            new HashMap<String, ArrayList<ImageCallback>>();
    private final ArrayList<String> imageQueue = new ArrayList<String>();
    private final HashSet<String> imageFailed = new HashSet<String>();
    private int imagesInFlight;

    Bitmap cachedImage(String url) {
        return url == null || url.length() == 0 ? null : images.get(url);
    }

    /** Loads an image from Spotify's image servers through the native TLS stack. */
    void loadImage(String url, ImageCallback callback) {
        if (url == null || url.length() == 0 || imageFailed.contains(url)) {
            return;
        }
        Bitmap cached = images.get(url);
        if (cached != null) {
            callback.onImage(url, cached);
            return;
        }
        ArrayList<ImageCallback> waiters = imageWaiters.get(url);
        if (waiters != null) {
            waiters.add(callback);
            return;
        }
        waiters = new ArrayList<ImageCallback>();
        waiters.add(callback);
        imageWaiters.put(url, waiters);
        imageQueue.add(url);
        pumpImages();
    }

    private void pumpImages() {
        // Newest first: what the user is looking at right now matters most.
        while (imagesInFlight < 4 && !imageQueue.isEmpty()) {
            final String url = imageQueue.remove(imageQueue.size() - 1);
            imagesInFlight++;
            request("image", url, new Callback() {
                @Override
                public void onResult(boolean ok, byte[] data) {
                    imagesInFlight--;
                    ArrayList<ImageCallback> waiters = imageWaiters.remove(url);
                    Bitmap bitmap = null;
                    if (ok) {
                        try {
                            bitmap = BitmapFactory.decodeByteArray(data, 0, data.length);
                        } catch (Throwable t) {
                            bitmap = null;
                        }
                    }
                    if (bitmap != null) {
                        images.put(url, bitmap);
                        if (waiters != null) {
                            for (ImageCallback waiter : waiters) {
                                waiter.onImage(url, bitmap);
                            }
                        }
                    } else if (ok) {
                        imageFailed.add(url);
                    }
                    pumpImages();
                }
            });
        }
        // Do not let a long fling pile up hundreds of downloads.
        while (imageQueue.size() > 40) {
            imageWaiters.remove(imageQueue.remove(0));
        }
    }

    // ---- Events from the engine ------------------------------------------------------------

    @Override
    public void onEvent(final String json) {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    handleEvent(new JSONObject(json));
                } catch (Exception e) {
                    Log.w(TAG, "event " + json, e);
                }
                notifyListeners();
            }
        });
    }

    private void handleEvent(JSONObject e) {
        String type = e.optString("type");
        if ("status".equals(type)) {
            String state = e.optString("state");
            if ("stopped".equals(state) && quitting) {
                android.os.Process.killProcess(android.os.Process.myPid());
                return;
            }
            if ("stopped".equals(state) && "fatal".equals(phase)) {
                return;
            }
            phase = state;
            phaseMessage = e.optString("msg");
            if ("connected".equals(state)) {
                user = e.optString("user");
                code = codeUrl = codeError = loginNotice = "";
            } else if ("login".equals(state)) {
                code = codeUrl = codeError = "";
                user = "";
                pages.clear();
                clearTrack();
            } else if ("offline".equals(state)) {
                active = false;
            }
        } else if ("code".equals(type)) {
            if (e.has("error")) {
                codeError = e.optString("error");
            } else {
                code = e.optString("code");
                codeUrl = e.optString("url");
                codeError = "";
            }
        } else if ("track".equals(type)) {
            trackUri = e.optString("uri");
            trackName = e.optString("name");
            trackArtists = e.optString("artists");
            trackAlbum = e.optString("album");
            coverUrl = e.optString("cover");
            durationMs = e.optInt("duration");
        } else if ("state".equals(type)) {
            playState = e.optString("state");
            setPosition(e.optInt("pos"));
            if ("loading".equals(playState)) {
                watchLoading();
            } else {
                loadSerial++;
            }
            if ("loading".equals(playState) || "playing".equals(playState)) {
                checkStart(e.optString("uri"));
            }
            if ("stopped".equals(playState) && !active) {
                clearTrack();
            }
        } else if ("pos".equals(type)) {
            setPosition(e.optInt("pos"));
        } else if ("shuffle".equals(type)) {
            shuffle = e.optBoolean("on");
        } else if ("active".equals(type)) {
            active = e.optBoolean("on");
            if (!active) {
                clearTrack();
            }
        } else if ("unavailable".equals(type)) {
            toast = "Dieser Titel ist nicht verfügbar.";
        } else if ("error".equals(type)) {
            String errorCode = e.optString("code");
            if ("premium".equals(errorCode)) {
                loginNotice = "Dieses Konto hat kein Spotify Premium. Die Wiedergabe außerhalb der"
                        + " offiziellen Apps erlaubt Spotify nur mit Premium.";
            } else if ("auth".equals(errorCode)) {
                loginNotice = "Die Anmeldung wurde von Spotify abgelehnt oder ist abgelaufen."
                        + " Bitte erneut anmelden.";
            } else {
                toast = e.optString("msg");
            }
        } else if ("fatal".equals(type)) {
            phase = "fatal";
            phaseMessage = "Interner Fehler: " + e.optString("msg");
        }
    }

    void notifyListeners() {
        if (uiListener != null) {
            uiListener.run();
        }
        if (serviceListener != null) {
            serviceListener.run();
        }
    }

    // ---- Log -------------------------------------------------------------------------------

    @Override
    public void onLog(int priority, String line) {
        // The engine writes to the system log itself.
        remember((priority >= 6 ? "E " : priority == 5 ? "W " : "I ") + line);
    }

    void addLog(String line) {
        Log.i(TAG, line);
        remember(line);
    }

    private void remember(String line) {
        synchronized (log) {
            log.add(android.text.format.DateFormat.format("kk:mm:ss", System.currentTimeMillis()) + " " + line);
            if (log.size() > 400) {
                log.remove(0);
            }
        }
    }

    String logText() {
        StringBuilder sb = new StringBuilder();
        synchronized (log) {
            for (String line : log) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    // ---- Local discovery -------------------------------------------------------------------

    @Override
    public void mdnsStart(String name, int port) {
        mdns.start(name, port, deviceId());
    }

    @Override
    public void mdnsStop() {
        mdns.stop();
    }

    // ---- Audio (called on the engine's player thread) --------------------------------------

    private static final int SAMPLE_RATE = 44100;
    private static final int BYTES_PER_SECOND = SAMPLE_RATE * 4;

    private final byte[] audioBuffer = new byte[32 * 1024];
    /** Bytes handed to the audio output since it was last started (player thread only). */
    private long audioBytes;
    private AudioTrack audioTrack;
    private volatile boolean ducked;
    private boolean pausedByFocusLoss;

    private AudioTrack ensureTrack() {
        if (audioTrack != null && audioTrack.getState() == AudioTrack.STATE_INITIALIZED) {
            return audioTrack;
        }
        if (audioTrack != null) {
            try {
                audioTrack.release();
            } catch (Throwable ignored) {
            }
            audioTrack = null;
        }
        int min = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        // Half a second of audio rides out garbage collection pauses on slow devices.
        int size = Math.max(min > 0 ? min * 2 : 0, BYTES_PER_SECOND / 2);
        try {
            AudioTrack track = new AudioTrack(AudioManager.STREAM_MUSIC, SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT, size,
                    AudioTrack.MODE_STREAM);
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                addLog("E AudioTrack konnte nicht geöffnet werden");
                return null;
            }
            audioTrack = track;
        } catch (Throwable t) {
            addLog("E AudioTrack: " + t);
        }
        return audioTrack;
    }

    @Override
    public void audioStart() {
        sinkRunning = true;
        audioBytes = 0;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        try {
            am.requestAudioFocus(this, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        } catch (Throwable t) {
            addLog("W Audiofokus: " + t);
        }
        AudioTrack track = ensureTrack();
        if (track != null) {
            try {
                applyVolume(track);
                track.play();
            } catch (Throwable t) {
                addLog("E AudioTrack.play: " + t);
            }
        }
    }

    @Override
    public void audioStop() {
        sinkRunning = false;
        addLog("I Tonausgabe: " + audioBytes * 1000L / BYTES_PER_SECOND + " ms"
                + (audioTrack == null ? " (kein Ausgabegerät)" : ""));
        AudioTrack track = audioTrack;
        if (track != null) {
            try {
                // Not pause() and flush(): what is buffered (up to half a second) belongs
                // to the song and is played out, as when the song continues afterwards.
                track.stop();
            } catch (Throwable t) {
                addLog("W AudioTrack.stop: " + t);
            }
        }
    }

    @Override
    public void audioWrite(int length) {
        AudioTrack track = audioTrack;
        int offset = 0;
        if (track != null) {
            try {
                while (offset < length) {
                    int written = track.write(audioBuffer, offset, length - offset);
                    if (written <= 0) {
                        break;
                    }
                    offset += written;
                }
                audioBytes += offset;
            } catch (Throwable t) {
                offset = 0;
            }
        }
        if (offset < length) {
            // No working output: keep real-time pace instead of racing through the song.
            SystemClock.sleep((length - offset) * 1000L / BYTES_PER_SECOND);
        }
    }

    @SuppressWarnings("deprecation")
    private void applyVolume(AudioTrack track) {
        float volume = ducked ? 0.25f : 1f;
        track.setStereoVolume(volume, volume);
    }

    @Override
    public void onAudioFocusChange(final int change) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                    ducked = true;
                } else if (change == AudioManager.AUDIOFOCUS_GAIN) {
                    ducked = false;
                    if (pausedByFocusLoss) {
                        pausedByFocusLoss = false;
                        command(Native.PLAY, 0);
                    }
                } else if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    if (isPlaying()) {
                        pausedByFocusLoss = true;
                        command(Native.PAUSE, 0);
                    }
                } else if (change == AudioManager.AUDIOFOCUS_LOSS) {
                    pausedByFocusLoss = false;
                    if (isPlaying()) {
                        command(Native.PAUSE, 0);
                    }
                }
                AudioTrack track = audioTrack;
                if (track != null) {
                    try {
                        applyVolume(track);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }
}
