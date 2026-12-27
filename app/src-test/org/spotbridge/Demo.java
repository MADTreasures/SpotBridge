package org.spotbridge;

import android.graphics.Bitmap;
import android.os.Handler;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;

/**
 * Canned data for exercising the user interface without a Spotify account. Only part of
 * test builds (see build.sh); started with
 * {@code adb shell am start -n org.spotbridge/.MainActivity --ez demo true}.
 */
final class Demo implements Core.Backend {
    private final Core core;
    private final Handler handler = new Handler();
    private int track = 1;
    private boolean playing;

    static void install(Core core) {
        Demo demo = new Demo(core);
        core.backend = demo;
        core.onEvent("{\"type\":\"status\",\"state\":\"connected\",\"user\":\"demo\"}");
    }

    private Demo(Core core) {
        this.core = core;
    }

    private void emitTrack() {
        core.onEvent("{\"type\":\"track\",\"uri\":\"spotify:track:t" + track + "\",\"name\":\"Ein ziemlich langer Titelname Nummer "
                + track + " (Remastered)\",\"artists\":\"Künstlerin " + track + ", Gast\",\"album\":\"Album\","
                + "\"duration\":215000,\"cover\":\"https://i.scdn.co/image/big" + track + "\"}");
        core.onEvent("{\"type\":\"active\",\"on\":true}");
        emitState(0);
    }

    private void emitState(int pos) {
        core.onEvent("{\"type\":\"state\",\"state\":\"" + (playing ? "playing" : "paused") + "\",\"pos\":" + pos + "}");
    }

    @Override
    public void command(int command, int argument) {
        if (command == Native.PLAY_PAUSE) {
            playing = !playing;
            emitState(core.position());
        } else if (command == Native.NEXT || command == Native.PREV) {
            track += command == Native.NEXT ? 1 : -1;
            emitTrack();
        } else if (command == Native.SHUFFLE) {
            core.onEvent("{\"type\":\"shuffle\",\"on\":" + (argument != 0) + "}");
        } else if (command == Native.SEEK) {
            core.onEvent("{\"type\":\"pos\",\"pos\":" + argument + "}");
        } else if (command == Native.LOGOUT) {
            core.onEvent("{\"type\":\"status\",\"state\":\"login\"}");
            core.onEvent("{\"type\":\"code\",\"code\":\"XK4T9Q\",\"url\":\"https://spotify.com/pair\"}");
        }
    }

    @Override
    public void load(String spec) throws Exception {
        JSONObject o = new JSONObject(spec);
        String uri = o.optString("track", "spotify:track:t" + (o.optInt("index") + 1));
        track = Integer.parseInt(uri.replaceAll("\\D", ""));
        playing = true;
        emitTrack();
    }

    @Override
    public void request(final String kind, final String argument, final Core.Callback callback) {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    callback.onResult(true, answer(kind, argument));
                } catch (Exception e) {
                    callback.onResult(false, String.valueOf(e).getBytes());
                }
            }
        }, "image".equals(kind) ? 150 : 400);
    }

    private static JSONArray uris(String kind, int count) {
        JSONArray a = new JSONArray();
        for (int i = 1; i <= count; i++) {
            a.put("spotify:" + kind + ":" + kind.charAt(0) + i);
        }
        return a;
    }

    private byte[] answer(String kind, String argument) throws Exception {
        JSONObject o = new JSONObject();
        if ("image".equals(kind)) {
            int seed = argument.hashCode();
            Bitmap bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.RGB_565);
            bitmap.eraseColor(0xFF000000 | (seed & 0x7F7F7F) | 0x303030);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            return out.toByteArray();
        } else if ("rootlist".equals(kind)) {
            JSONArray items = new JSONArray();
            for (int i = 1; i <= 30; i++) {
                items.put(new JSONObject().put("uri", "spotify:playlist:p" + i)
                        .put("name", i == 3 ? "" : "Meine Playlist " + i)
                        .put("owner", i % 4 == 0 ? "freundin" : "demo").put("length", i * 7));
            }
            o.put("items", items);
        } else if ("playlist".equals(kind) || "album".equals(kind) || "liked".equals(kind)) {
            o.put("name", "liked".equals(kind) ? "" : "Geladener Name").put("uris", uris("track", 300));
        } else if ("artist".equals(kind)) {
            o.put("name", "Künstlerin").put("top", uris("track", 10)).put("albums", uris("album", 6))
                    .put("singles", uris("album", 3));
        } else if ("tracks".equals(kind) || "albums".equals(kind)) {
            JSONArray items = new JSONArray();
            for (String uri : argument.split(",")) {
                String n = uri.replaceAll("\\D", "");
                JSONObject item = new JSONObject().put("uri", uri);
                if ("13".equals(n)) {
                    item.put("missing", true);
                } else {
                    item.put("name", ("tracks".equals(kind) ? "Titel " : "Album ") + n)
                            .put("artists", "Künstlerin " + n).put("year", 1990 + Integer.parseInt(n))
                            .put("cover", "https://i.scdn.co/image/c" + n);
                }
                items.put(item);
            }
            o.put("items", items);
        } else if ("search".equals(kind)) {
            if (argument.startsWith("fehler")) {
                throw new Exception("Service unavailable { 429 }");
            }
            for (String section : new String[] {"tracks", "artists", "albums", "playlists"}) {
                JSONArray items = new JSONArray();
                String type = section.substring(0, section.length() - 1);
                for (int i = 1; i <= ("tracks".equals(section) ? 8 : 3); i++) {
                    items.put(new JSONObject().put("uri", "spotify:" + type + ":" + type.charAt(0) + i)
                            .put("name", argument + " " + type + " " + i).put("artists", "Jemand")
                            .put("owner", "demo").put("cover", "https://i.scdn.co/image/s" + i));
                }
                o.put(section, items);
            }
        }
        return o.toString().getBytes("UTF-8");
    }
}
