package org.spotbridge;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.StateListDrawable;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;

public class MainActivity extends Activity {
    private static final int BG = 0xFF121212;
    private static final int SURFACE = 0xFF1F1F1F;
    private static final int PRESSED = 0xFF333333;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int SUBTLE = 0xFFB3B3B3;
    private static final int ACCENT = 0xFF35C27A;

    /** 1 January 2026; a clock before this breaks secure connections. */
    private static final long BUILD_EPOCH_MS = 1767225600000L;

    // ---- Model -----------------------------------------------------------------------------

    static final class Item {
        static final int HEADER = 0, TRACK = 1, ALBUM = 2, ARTIST = 3, PLAYLIST = 4, LIKED = 5;

        int type;
        String uri = "";
        String title = "";
        String sub = "";
        String cover = "";
        /** Metadata is fetched lazily, when the row scrolls into view. */
        boolean loaded = true;
        boolean requested;

        Item(int type, String uri, String title, String sub) {
            this.type = type;
            this.uri = uri;
            this.title = title;
            this.sub = sub;
        }
    }

    static final class Page {
        String title;
        /** What the tracks on this page are played within; null: the page's own track list. */
        String contextUri;
        final ArrayList<Item> items = new ArrayList<Item>();
        boolean loading;
        boolean search;
        String error;
        int scrollIndex;
        int scrollTop;

        Page(String title) {
            this.title = title;
        }
    }

    private Core core;
    private float density;
    private boolean resumed;
    private boolean seeking;
    private final Handler handler = new Handler();

    private TextView titleView;
    private ImageButton backButton;
    private ImageButton searchButton;
    private ScrollView loginView;
    private TextView loginIntro;
    private TextView codeView;
    private TextView loginRest;
    private ListView listView;
    private TextView messageView;
    private LinearLayout playerBar;
    private ImageView coverView;
    private TextView trackTitle;
    private TextView trackSub;
    private TextView timeView;
    private SeekBar seekBar;
    private ImageButton playButton;
    private ImageButton shuffleButton;
    private Icon shuffleIcon;
    private PageAdapter adapter;
    private Page shownPage;
    private boolean shownReady;
    private String shownCover = "";

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (resumed) {
                updateProgress();
                handler.postDelayed(this, 500);
            }
        }
    };

    // ---- Lifecycle -------------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        density = getResources().getDisplayMetrics().density;
        core = Core.get(this);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        if (getIntent() != null && getIntent().getBooleanExtra("demo", false)) {
            // Test builds only: the class is not part of the released app.
            try {
                Class.forName("org.spotbridge.Demo").getDeclaredMethod("install", Core.class)
                        .invoke(null, core);
            } catch (Throwable ignored) {
            }
        }
        buildUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (core.isQuitting()) {
            finish();
            return;
        }
        core.uiListener = new Runnable() {
            @Override
            public void run() {
                refresh();
            }
        };
        PlayerService.start(this);
        core.start();
        refresh();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        resumed = false;
        core.uiListener = null;
        rememberScroll();
        super.onPause();
    }

    @Override
    public void onBackPressed() {
        if ("connected".equals(core.phase) && core.pages.size() > 1) {
            core.pages.remove(core.pages.size() - 1);
            refresh();
        } else {
            moveTaskToBack(true);
        }
    }

    // ---- Views -----------------------------------------------------------------------------

    private int dp(float value) {
        return Math.round(value * density);
    }

    private TextView text(float sp, int color) {
        TextView view = new TextView(this);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(color);
        return view;
    }

    private TextView singleLine(float sp, int color) {
        TextView view = text(sp, color);
        view.setSingleLine(true);
        view.setEllipsize(TextUtils.TruncateAt.END);
        return view;
    }

    @SuppressWarnings("deprecation")
    private ImageButton iconButton(Icon icon, int sizeDp, View.OnClickListener listener) {
        ImageButton button = new ImageButton(this);
        button.setImageDrawable(icon);
        button.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int pad = dp(sizeDp * 0.22f);
        button.setPadding(pad, pad, pad, pad);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[] {android.R.attr.state_pressed}, new ColorDrawable(PRESSED));
        background.addState(new int[0], new ColorDrawable(Color.TRANSPARENT));
        button.setBackgroundDrawable(background);
        button.setOnClickListener(listener);
        button.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return button;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackgroundColor(SURFACE);
        backButton = iconButton(new Icon(Icon.BACK, TEXT), 52, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onBackPressed();
            }
        });
        header.addView(backButton);
        titleView = singleLine(20, TEXT);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setPadding(dp(12), 0, dp(8), 0);
        header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        searchButton = iconButton(new Icon(Icon.SEARCH, TEXT), 52, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askSearch();
            }
        });
        header.addView(searchButton);
        header.addView(iconButton(new Icon(Icon.MENU, TEXT), 52, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showMenu();
            }
        }));
        root.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        // Content
        FrameLayout content = new FrameLayout(this);

        listView = new ListView(this);
        listView.setCacheColorHint(BG);
        listView.setDivider(new ColorDrawable(0xFF242424));
        listView.setDividerHeight(1);
        adapter = new PageAdapter();
        listView.setAdapter(adapter);
        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                onItemClicked(position);
            }
        });
        content.addView(listView);

        messageView = text(17, SUBTLE);
        messageView.setGravity(Gravity.CENTER);
        messageView.setPadding(dp(32), dp(32), dp(32), dp(32));
        content.addView(messageView);

        loginView = new ScrollView(this);
        LinearLayout login = new LinearLayout(this);
        login.setOrientation(LinearLayout.VERTICAL);
        login.setPadding(dp(28), dp(24), dp(28), dp(24));
        loginIntro = text(17, TEXT);
        loginIntro.setLineSpacing(dp(4), 1f);
        login.addView(loginIntro);
        codeView = text(46, ACCENT);
        codeView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        codeView.setGravity(Gravity.CENTER);
        codeView.setPadding(0, dp(18), 0, dp(18));
        login.addView(codeView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        loginRest = text(16, SUBTLE);
        loginRest.setLineSpacing(dp(4), 1f);
        login.addView(loginRest);
        loginView.addView(login);
        content.addView(loginView);

        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // Player bar
        playerBar = new LinearLayout(this);
        playerBar.setOrientation(LinearLayout.VERTICAL);
        playerBar.setBackgroundColor(SURFACE);

        seekBar = new SeekBar(this);
        seekBar.setPadding(dp(16), dp(6), dp(16), dp(2));
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser) {
                    timeView.setText(time(progress) + " / " + time(core.durationMs));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                seeking = false;
                core.seek(bar.getProgress());
            }
        });
        playerBar.addView(seekBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(4), dp(4), dp(8));

        coverView = new ImageView(this);
        coverView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        row.addView(coverView, new LinearLayout.LayoutParams(dp(60), dp(60)));

        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(12), 0, dp(4), 0);
        trackTitle = singleLine(17, TEXT);
        trackTitle.setTypeface(Typeface.DEFAULT_BOLD);
        trackSub = singleLine(14, SUBTLE);
        timeView = singleLine(12, SUBTLE);
        texts.addView(trackTitle);
        texts.addView(trackSub);
        texts.addView(timeView);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        shuffleIcon = new Icon(Icon.SHUFFLE, SUBTLE);
        shuffleButton = iconButton(shuffleIcon, 48, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.command(Native.SHUFFLE, core.shuffle ? 0 : 1);
            }
        });
        row.addView(shuffleButton);
        row.addView(iconButton(new Icon(Icon.PREV, TEXT), 56, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.command(Native.PREV, 0);
            }
        }));
        playButton = iconButton(new Icon(Icon.PLAY, TEXT), 64, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.command(Native.PLAY_PAUSE, 0);
            }
        });
        row.addView(playButton);
        row.addView(iconButton(new Icon(Icon.NEXT, TEXT), 56, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.command(Native.NEXT, 0);
            }
        }));
        playerBar.addView(row);
        root.addView(playerBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    // ---- Rendering -------------------------------------------------------------------------

    private Page currentPage() {
        return core.pages.isEmpty() ? null : (Page) core.pages.get(core.pages.size() - 1);
    }

    private void show(View visible) {
        listView.setVisibility(visible == listView ? View.VISIBLE : View.GONE);
        messageView.setVisibility(visible == messageView ? View.VISIBLE : View.GONE);
        loginView.setVisibility(visible == loginView ? View.VISIBLE : View.GONE);
    }

    private String clockWarning() {
        if (System.currentTimeMillis() < BUILD_EPOCH_MS) {
            return "\n\nAchtung: Datum und Uhrzeit dieses Geräts sind falsch eingestellt. Bitte in den"
                    + " Android-Einstellungen korrigieren – sonst schlagen sichere Verbindungen fehl.";
        }
        return "";
    }

    private void refresh() {
        if (core.toast != null) {
            Toast.makeText(this, core.toast, Toast.LENGTH_LONG).show();
            core.toast = null;
        }

        String phase = core.phase;
        boolean browsing = false;

        if ("fatal".equals(phase)) {
            titleView.setText("SpotBridge");
            messageView.setText(core.phaseMessage + "\n\nDetails stehen im Menü unter „Diagnose“.");
            show(messageView);
        } else if ("login".equals(phase)) {
            titleView.setText("Anmelden");
            renderLogin();
            show(loginView);
        } else if ("connected".equals(phase) || !core.pages.isEmpty()) {
            if (core.pages.isEmpty()) {
                openHome();
            }
            browsing = true;
            renderPage();
        } else {
            titleView.setText("SpotBridge");
            String message = "stopped".equals(phase) ? "Beendet."
                    : "offline".equals(phase)
                            ? "Keine Verbindung zu Spotify.\nNeuer Versuch läuft …\n\n" + core.phaseMessage
                            : "Verbinde mit Spotify …";
            messageView.setText(message + clockWarning());
            show(messageView);
        }

        backButton.setVisibility(browsing && core.pages.size() > 1 ? View.VISIBLE : View.GONE);
        searchButton.setVisibility(browsing ? View.VISIBLE : View.GONE);
        renderPlayer();
    }

    private void renderLogin() {
        StringBuilder intro = new StringBuilder();
        if (core.loginNotice.length() > 0) {
            intro.append(core.loginNotice).append("\n\n");
        }
        intro.append("So meldest du dich an:\n\n")
                .append("1.  Öffne auf deinem Handy oder Computer die Seite\n      spotify.com/pair\n")
                .append("2.  Melde dich dort bei Spotify an und gib diesen Code ein:");
        loginIntro.setText(intro);

        if (core.code.length() > 0) {
            codeView.setText(core.code);
        } else {
            codeView.setText("· · ·");
        }

        StringBuilder rest = new StringBuilder();
        if (core.codeError.length() > 0) {
            rest.append("Der Code konnte nicht abgerufen werden (").append(core.codeError)
                    .append("). Besteht eine Internetverbindung? Neuer Versuch läuft …\n\n");
        }
        rest.append("Das Tablet meldet sich danach von selbst an und bleibt angemeldet.\n\n")
                .append("Alternative ohne Code: Öffne die Spotify-App auf einem Gerät im selben WLAN,")
                .append(" tippe dort auf das Geräte-Symbol und wähle „").append(core.deviceName())
                .append("“.\n\n")
                .append("Voraussetzung ist ein Spotify-Premium-Konto. Dein Passwort wird in dieser App")
                .append(" nie eingegeben; sie spricht ausschließlich mit den Servern von Spotify.")
                .append(clockWarning());
        loginRest.setText(rest);
    }

    private void renderPage() {
        Page page = currentPage();
        boolean ready = page.error == null && !page.loading && !page.items.isEmpty();
        boolean position = page != shownPage || (ready && !shownReady);
        shownPage = page;
        shownReady = ready;
        adapter.notifyDataSetChanged();
        if (position) {
            // Also once the entries of a new page have arrived: until then the list is empty.
            listView.setSelectionFromTop(page.scrollIndex, page.scrollTop);
        }

        String title = page.title;
        if ("offline".equals(core.phase) || "connecting".equals(core.phase)) {
            title = "Verbinde neu …";
        }
        titleView.setText(title);

        if (page.error != null) {
            messageView.setText(page.error);
            show(messageView);
        } else if (page.loading) {
            messageView.setText("Lade …");
            show(messageView);
        } else if (page.items.isEmpty()) {
            messageView.setText("Nichts gefunden.");
            show(messageView);
        } else {
            show(listView);
        }
    }

    private void renderPlayer() {
        boolean visible = core.hasTrack() && !"login".equals(core.phase);
        playerBar.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) {
            return;
        }
        trackTitle.setText(core.trackName);
        trackSub.setText(core.trackArtists);
        playButton.setImageDrawable(new Icon(core.isPlaying() || "loading".equals(core.playState)
                ? Icon.PAUSE : Icon.PLAY, TEXT));
        shuffleIcon.setColor(core.shuffle ? ACCENT : SUBTLE);
        shuffleButton.invalidate();

        if (!core.coverUrl.equals(shownCover)) {
            shownCover = core.coverUrl;
            coverView.setImageDrawable(new Icon(Icon.NOTE, SUBTLE, 0xFF2A2A2A));
            final String wanted = shownCover;
            core.loadImage(wanted, new Core.ImageCallback() {
                @Override
                public void onImage(String url, Bitmap bitmap) {
                    if (wanted.equals(shownCover)) {
                        coverView.setImageBitmap(bitmap);
                    }
                }
            });
        }
        updateProgress();
    }

    private void updateProgress() {
        if (playerBar.getVisibility() != View.VISIBLE || seeking) {
            return;
        }
        int duration = Math.max(core.durationMs, 1);
        int position = core.position();
        if (seekBar.getMax() != duration) {
            seekBar.setMax(duration);
        }
        seekBar.setProgress(position);
        timeView.setText(time(position) + " / " + time(core.durationMs));
    }

    private static String time(int ms) {
        int seconds = Math.max(ms, 0) / 1000;
        int s = seconds % 60;
        return (seconds / 60) + ":" + (s < 10 ? "0" : "") + s;
    }

    // ---- Navigation ------------------------------------------------------------------------

    private void rememberScroll() {
        Page page = currentPage();
        if (page != null && page == shownPage && shownReady && listView.getChildCount() > 0) {
            page.scrollIndex = listView.getFirstVisiblePosition();
            page.scrollTop = listView.getChildAt(0).getTop();
        }
    }

    private Page push(String title) {
        rememberScroll();
        Page page = new Page(title);
        page.loading = true;
        core.pages.add(page);
        refresh();
        return page;
    }

    private void done(Page page) {
        page.loading = false;
        if (page == currentPage()) {
            refresh();
        }
    }

    private void fail(Page page, byte[] data) {
        page.error = "Das hat nicht geklappt.\n\n" + text(data);
        done(page);
    }

    private static String text(byte[] data) {
        try {
            return new String(data, "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private void openHome() {
        final Page page = new Page("Deine Bibliothek");
        page.loading = true;
        core.pages.add(page);
        core.request("rootlist", "", new Core.Callback() {
            @Override
            public void onResult(boolean ok, byte[] data) {
                page.items.add(new Item(Item.LIKED, "liked", "Lieblingssongs", "Deine gespeicherten Titel"));
                if (ok) {
                    try {
                        JSONArray items = new JSONObject(text(data)).getJSONArray("items");
                        if (items.length() > 0) {
                            page.items.add(new Item(Item.HEADER, "", "Playlists", ""));
                        }
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject o = items.getJSONObject(i);
                            String name = o.optString("name");
                            int length = o.optInt("length", -1);
                            String sub = length >= 0 ? length + " Titel" : "";
                            String owner = o.optString("owner");
                            if (owner.length() > 0 && !owner.equals(core.user)) {
                                sub = sub.length() > 0 ? sub + " · " + owner : owner;
                            }
                            page.items.add(new Item(Item.PLAYLIST, o.optString("uri"),
                                    name.length() > 0 ? name : "Playlist " + (i + 1), sub));
                        }
                    } catch (Exception e) {
                        core.addLog("W Bibliothek: " + e);
                    }
                } else {
                    page.items.add(new Item(Item.HEADER, "",
                            "Playlists konnten nicht geladen werden – über die Suche geht es trotzdem.", ""));
                }
                done(page);
            }
        });
    }

    /** Fills a page with not yet loaded entries of one type. */
    private void addLazy(Page page, int type, JSONArray uris, int max) {
        int n = uris == null ? 0 : Math.min(uris.length(), max);
        for (int i = 0; i < n; i++) {
            Item item = new Item(type, uris.optString(i), "…", "");
            item.loaded = false;
            page.items.add(item);
        }
    }

    private void openTrackList(String title, final String kind, final String uri, String contextUri) {
        final Page page = push(title);
        page.contextUri = contextUri;
        core.request(kind, uri, new Core.Callback() {
            @Override
            public void onResult(boolean ok, byte[] data) {
                if (!ok) {
                    fail(page, data);
                    return;
                }
                try {
                    JSONObject o = new JSONObject(text(data));
                    String name = o.optString("name");
                    if (name.length() > 0) {
                        page.title = name;
                    }
                    addLazy(page, Item.TRACK, o.optJSONArray("uris"), 5000);
                } catch (Exception e) {
                    page.error = "Unerwartete Antwort.";
                }
                done(page);
            }
        });
    }

    private void openArtist(String title, final String uri) {
        final Page page = push(title);
        page.contextUri = uri;
        core.request("artist", uri, new Core.Callback() {
            @Override
            public void onResult(boolean ok, byte[] data) {
                if (!ok) {
                    fail(page, data);
                    return;
                }
                try {
                    JSONObject o = new JSONObject(text(data));
                    section(page, "Beliebte Titel", Item.TRACK, o.optJSONArray("top"), 10);
                    section(page, "Alben", Item.ALBUM, o.optJSONArray("albums"), 40);
                    section(page, "Singles und EPs", Item.ALBUM, o.optJSONArray("singles"), 30);
                } catch (Exception e) {
                    page.error = "Unerwartete Antwort.";
                }
                done(page);
            }
        });
    }

    private void section(Page page, String title, int type, JSONArray uris, int max) {
        if (uris != null && uris.length() > 0) {
            page.items.add(new Item(Item.HEADER, "", title, ""));
            addLazy(page, type, uris, max);
        }
    }

    private void openSearch(final String query) {
        // One search page at a time: replace a search that is already on top.
        Page top = currentPage();
        if (top != null && top.search && core.pages.size() > 1) {
            core.pages.remove(core.pages.size() - 1);
        }
        final Page page = push("Suche: " + query);
        page.search = true;
        core.request("search", query, new Core.Callback() {
            @Override
            public void onResult(boolean ok, byte[] data) {
                if (!ok) {
                    fail(page, data);
                    return;
                }
                try {
                    JSONObject o = new JSONObject(text(data));
                    results(page, "Titel", Item.TRACK, o.optJSONArray("tracks"));
                    results(page, "Künstler", Item.ARTIST, o.optJSONArray("artists"));
                    results(page, "Alben", Item.ALBUM, o.optJSONArray("albums"));
                    results(page, "Playlists", Item.PLAYLIST, o.optJSONArray("playlists"));
                } catch (Exception e) {
                    page.error = "Unerwartete Antwort.";
                }
                done(page);
            }
        });
    }

    private void results(Page page, String title, int type, JSONArray list) {
        if (list == null || list.length() == 0) {
            return;
        }
        page.items.add(new Item(Item.HEADER, "", title, ""));
        for (int i = 0; i < list.length(); i++) {
            JSONObject o = list.optJSONObject(i);
            if (o == null) {
                continue;
            }
            String sub = type == Item.PLAYLIST ? o.optString("owner") : o.optString("artists");
            Item item = new Item(type, o.optString("uri"), o.optString("name"), clean(sub));
            item.cover = o.optString("cover");
            page.items.add(item);
        }
    }

    private static String clean(String s) {
        return s == null || "null".equals(s) ? "" : s;
    }

    private void onItemClicked(int position) {
        Page page = currentPage();
        if (page == null || position < 0 || position >= page.items.size()) {
            return;
        }
        Item item = page.items.get(position);
        switch (item.type) {
            case Item.TRACK: {
                ArrayList<String> uris = new ArrayList<String>();
                int index = 0;
                for (Item other : page.items) {
                    if (other.type == Item.TRACK) {
                        if (other == item) {
                            index = uris.size();
                        }
                        uris.add(other.uri);
                    }
                }
                // The saved songs are a context that Spotify hands out page by page, so
                // they are played as the list shown here, like search results.
                if (page.contextUri != null && !"liked".equals(page.contextUri)) {
                    core.playContext(page.contextUri, item.uri, uris);
                } else {
                    core.playTracks(uris, index);
                }
                break;
            }
            case Item.LIKED:
                openTrackList("Lieblingssongs", "liked", "", "liked");
                break;
            case Item.PLAYLIST:
                openTrackList(item.title, "playlist", item.uri, item.uri);
                break;
            case Item.ALBUM:
                if (item.loaded) {
                    openTrackList(item.title, "album", item.uri, item.uri);
                }
                break;
            case Item.ARTIST:
                openArtist(item.title, item.uri);
                break;
            default:
                break;
        }
    }

    /** Loads the metadata of the unloaded rows around {@code position} in one request. */
    private void loadChunk(final Page page, int position) {
        final int type = page.items.get(position).type;
        final ArrayList<Item> chunk = new ArrayList<Item>();
        StringBuilder uris = new StringBuilder();
        for (int i = position; i < page.items.size() && chunk.size() < 40; i++) {
            Item item = page.items.get(i);
            if (item.type != type) {
                break;
            }
            if (!item.loaded && !item.requested) {
                item.requested = true;
                chunk.add(item);
                uris.append(uris.length() > 0 ? "," : "").append(item.uri);
            }
        }
        if (chunk.isEmpty()) {
            return;
        }
        core.request(type == Item.ALBUM ? "albums" : "tracks", uris.toString(), new Core.Callback() {
            @Override
            public void onResult(boolean ok, byte[] data) {
                HashMap<String, JSONObject> byUri = new HashMap<String, JSONObject>();
                if (ok) {
                    try {
                        JSONArray items = new JSONObject(text(data)).getJSONArray("items");
                        for (int i = 0; i < items.length(); i++) {
                            JSONObject o = items.getJSONObject(i);
                            byUri.put(o.optString("uri"), o);
                        }
                    } catch (Exception e) {
                        core.addLog("W Metadaten: " + e);
                    }
                }
                for (Item item : chunk) {
                    JSONObject o = byUri.get(item.uri);
                    item.loaded = true;
                    if (o == null || o.optBoolean("missing")) {
                        item.title = "(nicht verfügbar)";
                        continue;
                    }
                    item.title = o.optString("name");
                    item.cover = o.optString("cover");
                    if (type == Item.ALBUM) {
                        int year = o.optInt("year");
                        item.sub = year > 0 ? o.optString("artists") + " · " + year : o.optString("artists");
                    } else {
                        item.sub = o.optString("artists");
                    }
                }
                if (page == currentPage()) {
                    adapter.notifyDataSetChanged();
                }
            }
        });
    }

    // ---- Dialogs ---------------------------------------------------------------------------

    private void askSearch() {
        final EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        input.setHint("Titel, Künstler, Album …");
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Suche")
                .setView(input)
                .setNegativeButton("Abbrechen", null)
                .setPositiveButton("Suchen", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        startSearch(input);
                    }
                })
                .create();
        input.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
                if (actionId == EditorInfo.IME_ACTION_SEARCH
                        || (event != null && event.getAction() == KeyEvent.ACTION_DOWN
                                && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                    startSearch(input);
                    dialog.dismiss();
                    return true;
                }
                return false;
            }
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        }
        dialog.show();
    }

    private void startSearch(EditText input) {
        String query = input.getText().toString().trim();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
        }
        if (query.length() > 0 && "connected".equals(core.phase)) {
            openSearch(query);
        }
    }

    private void showMenu() {
        final boolean loggedIn = "connected".equals(core.phase) || "offline".equals(core.phase)
                || "connecting".equals(core.phase);
        final ArrayList<String> labels = new ArrayList<String>();
        if (loggedIn) {
            labels.add("Abmelden" + (core.user.length() > 0 ? " (" + core.user + ")" : ""));
        }
        labels.add("Audioqualität");
        labels.add("Diagnose");
        labels.add("Über SpotBridge");
        labels.add("Beenden");
        new AlertDialog.Builder(this)
                .setItems(labels.toArray(new String[labels.size()]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String label = labels.get(which);
                        if (label.startsWith("Abmelden")) {
                            confirmLogout();
                        } else if (label.startsWith("Audio")) {
                            chooseQuality();
                        } else if (label.startsWith("Diagnose")) {
                            showDiagnosis();
                        } else if (label.startsWith("Über")) {
                            showText("Über SpotBridge", ABOUT, false);
                        } else {
                            core.quit();
                            stopService(new android.content.Intent(MainActivity.this, PlayerService.class));
                            finish();
                        }
                    }
                })
                .show();
    }

    private void confirmLogout() {
        new AlertDialog.Builder(this)
                .setMessage("Wirklich abmelden? Die gespeicherte Anmeldung wird von diesem Gerät gelöscht.")
                .setNegativeButton("Abbrechen", null)
                .setPositiveButton("Abmelden", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        core.logout();
                    }
                })
                .show();
    }

    private void chooseQuality() {
        final int[] rates = {96, 160, 320};
        int current = 1;
        for (int i = 0; i < rates.length; i++) {
            if (rates[i] == core.bitrate()) {
                current = i;
            }
        }
        new AlertDialog.Builder(this)
                .setTitle("Audioqualität")
                .setSingleChoiceItems(new String[] {"Niedrig (96 kbit/s)", "Normal (160 kbit/s)",
                        "Hoch (320 kbit/s)"}, current, new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                core.prefs.edit().putInt("bitrate", rates[which]).commit();
                                d.dismiss();
                                Toast.makeText(MainActivity.this,
                                        "Gilt nach „Beenden“ und erneutem Start der App.",
                                        Toast.LENGTH_LONG).show();
                            }
                        })
                .setNegativeButton("Abbrechen", null)
                .show();
    }

    private void showDiagnosis() {
        ScrollView scroll = new ScrollView(this);
        TextView view = text(12, TEXT);
        view.setTypeface(Typeface.MONOSPACE);
        view.setPadding(dp(16), dp(12), dp(16), dp(12));
        view.setText(core.logText());
        view.setTextIsSelectable(true);
        scroll.addView(view);
        new AlertDialog.Builder(this).setTitle("Diagnose").setView(scroll)
                .setNeutralButton("Testton", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        core.testTone();
                    }
                })
                .setPositiveButton("Schließen", null).show();
    }

    private void showText(String title, String body, boolean mono) {
        ScrollView scroll = new ScrollView(this);
        TextView view = text(mono ? 12 : 15, TEXT);
        if (mono) {
            view.setTypeface(Typeface.MONOSPACE);
        }
        view.setPadding(dp(16), dp(12), dp(16), dp(12));
        view.setText(body);
        view.setTextIsSelectable(true);
        scroll.addView(view);
        new AlertDialog.Builder(this).setTitle(title).setView(scroll)
                .setPositiveButton("Schließen", null).show();
    }

    private static final String ABOUT = "SpotBridge 1.0.0\n\n"
            + "Ein schlanker Spotify-Player für ältere Android-Geräte.\n\n"
            + "• Spricht ausschließlich mit den Servern von Spotify. Keine Werbung, keine Statistik,"
            + " keine Dienste Dritter.\n"
            + "• Dein Passwort wird nie in dieser App eingegeben. Gespeichert wird nur der"
            + " Anmeldeschlüssel, den Spotify für dieses Gerät ausstellt.\n"
            + "• Benötigt Spotify Premium.\n\n"
            + "Basiert auf der freien Bibliothek librespot (MIT-Lizenz) sowie JmDNS (Apache-Lizenz 2.0)."
            + " SpotBridge ist kein Produkt von Spotify und steht in keiner Verbindung zu Spotify AB.";

    // ---- List ------------------------------------------------------------------------------

    private static final class Row {
        ImageView icon;
        TextView title;
        TextView sub;
        String cover = "";
    }

    private final class PageAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return shownPage == null ? 0 : shownPage.items.size();
        }

        @Override
        public Object getItem(int position) {
            return shownPage.items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public int getViewTypeCount() {
            return 2;
        }

        @Override
        public int getItemViewType(int position) {
            return shownPage.items.get(position).type == Item.HEADER ? 0 : 1;
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int position) {
            return shownPage.items.get(position).type != Item.HEADER;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            final Page page = shownPage;
            Item item = page.items.get(position);

            if (item.type == Item.HEADER) {
                TextView header = (TextView) convertView;
                if (header == null) {
                    header = text(15, SUBTLE);
                    header.setTypeface(Typeface.DEFAULT_BOLD);
                    header.setPadding(dp(16), dp(20), dp(16), dp(8));
                }
                header.setText(item.title);
                return header;
            }

            if (!item.loaded && !item.requested) {
                loadChunk(page, position);
            }

            LinearLayout view = (LinearLayout) convertView;
            final Row row;
            if (view == null) {
                view = new LinearLayout(MainActivity.this);
                view.setOrientation(LinearLayout.HORIZONTAL);
                view.setGravity(Gravity.CENTER_VERTICAL);
                view.setPadding(dp(12), dp(8), dp(12), dp(8));
                view.setMinimumHeight(dp(64));
                row = new Row();
                row.icon = new ImageView(MainActivity.this);
                row.icon.setScaleType(ImageView.ScaleType.CENTER_CROP);
                view.addView(row.icon, new LinearLayout.LayoutParams(dp(48), dp(48)));
                LinearLayout texts = new LinearLayout(MainActivity.this);
                texts.setOrientation(LinearLayout.VERTICAL);
                texts.setPadding(dp(14), 0, 0, 0);
                row.title = singleLine(17, TEXT);
                row.sub = singleLine(14, SUBTLE);
                texts.addView(row.title);
                texts.addView(row.sub);
                view.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                view.setTag(row);
            } else {
                row = (Row) view.getTag();
            }

            row.title.setText(item.title);
            row.title.setTextColor(item.type == Item.TRACK && item.uri.equals(core.trackUri) ? ACCENT : TEXT);
            row.sub.setText(item.sub);
            row.sub.setVisibility(item.sub.length() > 0 ? View.VISIBLE : View.GONE);

            final String cover = item.cover == null ? "" : item.cover;
            row.cover = cover;
            Bitmap cached = core.cachedImage(cover);
            if (cached != null) {
                row.icon.setImageBitmap(cached);
            } else {
                int glyph = item.type == Item.LIKED ? Icon.HEART
                        : item.type == Item.ARTIST ? Icon.PERSON
                                : item.type == Item.ALBUM ? Icon.DISC : Icon.NOTE;
                row.icon.setImageDrawable(new Icon(glyph, item.type == Item.LIKED ? ACCENT : SUBTLE, 0xFF2A2A2A));
                if (cover.length() > 0) {
                    core.loadImage(cover, new Core.ImageCallback() {
                        @Override
                        public void onImage(String url, Bitmap bitmap) {
                            if (url.equals(row.cover)) {
                                row.icon.setImageBitmap(bitmap);
                            }
                        }
                    });
                }
            }
            return view;
        }
    }
}
