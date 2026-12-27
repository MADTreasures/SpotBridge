package org.spotbridge;

/** The native core (librespot). See native/src/android.rs. */
final class Native {
    /** Called from native threads, never from the main thread. */
    interface Listener {
        void onEvent(String json);

        void onResult(int id, boolean ok, byte[] data);

        void mdnsStart(String name, int port);

        void mdnsStop();

        void audioStart();

        void audioStop();

        /** {@code len} bytes of 16 bit stereo PCM are waiting in the shared audio buffer. */
        void audioWrite(int len);

        void onLog(int priority, String line);
    }

    static final int PLAY = 1, PAUSE = 2, PLAY_PAUSE = 3, NEXT = 4, PREV = 5, SEEK = 6,
            SHUFFLE = 7, REPEAT = 8, LOGOUT = 9, SHUTDOWN = 10, TEST_TONE = 11;

    static final boolean LOADED;
    static final String LOAD_ERROR;

    static {
        boolean ok = false;
        String error = null;
        try {
            System.loadLibrary("spotbridge");
            ok = true;
        } catch (Throwable t) {
            error = String.valueOf(t);
        }
        LOADED = ok;
        LOAD_ERROR = error;
    }

    static native boolean start(String filesDir, String cacheDir, String deviceName,
            String deviceId, int bitrate, Listener listener, byte[] audioBuffer);

    static native void command(int command, int argument);

    static native void load(String json);

    static native void request(int id, String kind, String argument);

    private Native() {
    }
}
