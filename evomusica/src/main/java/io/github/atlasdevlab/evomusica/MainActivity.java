// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.session.MediaController;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionResult;
import androidx.media3.session.SessionToken;

import com.google.common.util.concurrent.ListenableFuture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

@UnstableApi
public final class MainActivity extends Activity {
    private static final int BASE = 0xff0b1019;
    private static final int PANEL = 0xff161e2c;
    private static final int BUTTON = 0xff202b3c;
    private static final int TRIM = 0xff273347;
    private static final int INK = 0xfff3f7fc;
    private static final int MUTED = 0xff9caabe;
    private static final int ACCENT = 0xffaaffcc;
    private static final int ACCENT_SOFT = 0xff203a36;
    private static final int[] PLAYLIST_COLORS = {0xffaaffcc, 0xffc7b5ff, 0xffffb891, 0xffa9d8ff, 0xffffbbd5};
    private static final String APPEARANCE = "appearance";
    private static final String VISUAL_EFFECTS = "visual_effects";
    private static final String VISUAL_STYLE = "visual_style";
    private static final int IMPORT_FILES = 101;
    private static final int IMPORT_FOLDER = 102;
    private static final int IMPORT_LYRICS = 103;
    private static final int AUDIO_EFFECTS = 104;
    private static final ExecutorService DISK = Executors.newSingleThreadExecutor();

    private enum Screen {
        LIBRARY("Brani", EvoIcon.Kind.LIBRARY), PLAYLISTS("Playlist", EvoIcon.Kind.PLAYLIST),
        WORKOUT("Sport", EvoIcon.Kind.SPORT), PLAYER("Player", EvoIcon.Kind.DISC);

        final String label;
        final EvoIcon.Kind icon;

        Screen(String label, EvoIcon.Kind icon) {
            this.label = label;
            this.icon = icon;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedHashSet<String> selected = new LinkedHashSet<>();
    private MusicStore store;
    private MusicImport importer;
    private UsbMusicImport usbImporter;
    private AlbumArtworkLoader artworkLoader;
    private ListenableFuture<MediaController> connection;
    private MediaController controller;
    private Bundle status = Bundle.EMPTY;
    private Screen screen = Screen.LIBRARY;
    private long openedPlaylist = -1;
    private String playlistName = "";
    private boolean selecting;
    private boolean favorites;
    private boolean visible;
    private boolean dragging;
    private boolean statusPending;
    private boolean importing;
    private boolean visualEffects;
    private PlaybackArtView.Style visualStyle;
    private int revision;
    private List<MusicStore.Track> tracks = Collections.emptyList();
    private TracksAdapter adapter;
    private ListView trackList;
    private TextView title;
    private TextView subtitle;
    private TextView clock;
    private TextView totalTime;
    private TextView protection;
    private TextView section;
    private TextView empty;
    private ImageButton play;
    private Button repeat;
    private Button shuffle;
    private Button favorite;
    private Button bulk;
    private Button more;
    private SeekBar seek;
    private ProgressBar miniProgress;
    private PlaybackArtView artwork;
    private String artworkTrack;
    private byte[] artworkData;
    private String favoriteTrack;
    private String lyricsImportTrack;
    private LyricsPanel lyricsPanel;
    private String lyricsTrack;
    private int lyricsRequest;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            if (!visible) return;
            refreshPlayer();
            if (screen == Screen.PLAYER || screen == Screen.WORKOUT) refreshStatus();
            main.postDelayed(this, 650);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        store = new MusicStore(getApplicationContext());
        importer = new MusicImport(getApplicationContext(), store);
        usbImporter = new UsbMusicImport(getApplicationContext(), importer);
        artworkLoader = new AlbumArtworkLoader(this);
        var appearance = getSharedPreferences(APPEARANCE, MODE_PRIVATE);
        visualEffects = appearance.getBoolean(VISUAL_EFFECTS, true);
        try {
            visualStyle = PlaybackArtView.Style.valueOf(
                    appearance.getString(VISUAL_STYLE, PlaybackArtView.Style.VINYL.name()));
        } catch (IllegalArgumentException unknown) {
            visualStyle = PlaybackArtView.Style.VINYL;
        }
        if (state != null) {
            screen = Screen.valueOf(state.getString("screen", Screen.LIBRARY.name()));
            openedPlaylist = state.getLong("playlist", -1);
            playlistName = state.getString("playlistName", "");
            favorites = state.getBoolean("favorites");
            lyricsImportTrack = state.getString("lyricsImportTrack");
        }
        showScreen();
        receiveUsbMusic();
        SessionToken token = new SessionToken(this, new ComponentName(this, PlaybackService.class));
        connection = new MediaController.Builder(this, token).buildAsync();
        connection.addListener(() -> {
            if (isDestroyed()) return;
            try {
                controller = connection.get();
                controller.addListener(new Player.Listener() {
                    @Override public void onEvents(Player player, Player.Events events) {
                        refreshPlayer();
                        if (events.contains(Player.EVENT_MEDIA_ITEM_TRANSITION)) refreshStatus();
                    }

                    @Override public void onPlayerError(PlaybackException error) {
                        tell("Impossibile riprodurre questo file. Controlla il formato o importa di nuovo il brano.");
                    }
                });
                refreshPlayer();
                refreshStatus();
            } catch (Exception error) {
                tell("Lettore non disponibile. Riapri EvoMusica.");
            }
        }, this::runOnUiThread);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        receiveUsbMusic();
    }

    private void receiveUsbMusic() {
        load(usbImporter::importReadyBatches, added -> {
            if (added <= 0) return;
            if (visible) tell(added == 1 ? "1 brano importato via USB" : added + " brani importati via USB");
            if (screen != Screen.LIBRARY || adapter == null) return;
            int request = revision;
            load(favorites ? store::favorites : store::tracks, result -> {
                if (revision == request) bindTracks(result, adapter.defaultEmpty);
            });
        });
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        main.removeCallbacks(ticker);
        main.post(ticker);
    }

    @Override protected void onStop() {
        visible = false;
        main.removeCallbacks(ticker);
        if (artwork != null) artwork.setPlaying(false);
        artworkTrack = null;
        artworkData = null;
        artworkLoader.load(null, null, ignored -> {});
        super.onStop();
    }

    @Override protected void onDestroy() {
        closeLyrics();
        if (connection != null) MediaController.releaseFuture(connection);
        artworkLoader.close();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("screen", screen.name());
        state.putLong("playlist", openedPlaylist);
        state.putString("playlistName", playlistName);
        state.putBoolean("favorites", favorites);
        state.putString("lyricsImportTrack", lyricsImportTrack);
    }

    @Override public void onBackPressed() {
        if (selecting) {
            resetSelection();
            showScreen();
        } else if (screen == Screen.PLAYLISTS && openedPlaylist >= 0) {
            openedPlaylist = -1;
            showScreen();
        } else if (screen != Screen.LIBRARY) {
            navigate(Screen.LIBRARY);
        } else {
            super.onBackPressed();
        }
    }

    private void navigate(Screen target) {
        resetSelection();
        if (target != screen) openedPlaylist = -1;
        screen = target;
        showScreen();
    }

    private void showScreen() {
        hideKeyboard();
        int request = ++revision;
        adapter = null;
        trackList = null;
        title = subtitle = clock = totalTime = protection = section = empty = null;
        repeat = shuffle = favorite = bulk = more = null;
        play = null;
        seek = null;
        miniProgress = null;
        artwork = null;
        artworkTrack = null;
        artworkData = null;
        artworkLoader.load(null, null, ignored -> {});
        dragging = false;
        favoriteTrack = null;

        LinearLayout root = column();
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xff111a28, BASE, BASE}));
        root.setFocusableInTouchMode(true);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            view.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(root);
        root.requestApplyInsets();
        root.requestFocus();

        LinearLayout header = row();
        header.setGravity(Gravity.CENTER_VERTICAL);
        pad(header, 20, 9, 17, 7);
        TextView name = text(screen == Screen.LIBRARY ? "EvoMusica" : switch (screen) {
            case PLAYLISTS -> openedPlaylist >= 0 ? playlistName : "Playlist";
            case WORKOUT -> "Allenamento";
            case PLAYER -> "In riproduzione";
            default -> "EvoMusica";
        }, screen == Screen.PLAYER ? 24 : 30, INK, true);
        name.setAccessibilityHeading(true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(name, weight());
        if (screen == Screen.LIBRARY) {
            header.addView(button("Importa", true, this::showImportOptions));
        } else if (screen == Screen.PLAYLISTS) {
            String label = openedPlaylist >= 0 ? "Gestisci" : "Nuova";
            header.addView(button(label, true,
                    openedPlaylist >= 0 ? this::managePlaylist : () -> createPlaylist(Collections.emptyList())));
        } else if (screen == Screen.PLAYER) {
            header.addView(button("Audio", false, this::showAudio));
        }
        root.addView(header, full());

        LinearLayout body = column();
        pad(body, 18, 0, 18, 0);
        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        switch (screen) {
            case LIBRARY -> showLibrary(body, request);
            case PLAYLISTS -> {
                if (openedPlaylist < 0) showPlaylists(body, request);
                else showPlaylist(body, request);
            }
            case PLAYER -> showPlayer(body, false);
            case WORKOUT -> showPlayer(body, true);
        }
        if (screen == Screen.LIBRARY || screen == Screen.PLAYLISTS) addMiniPlayer(root);
        addNavigation(root);
        refreshPlayer();
        renderStatus();
    }

    private void addNavigation(LinearLayout root) {
        View divider = new View(this);
        divider.setBackgroundColor(TRIM);
        root.addView(divider, new LinearLayout.LayoutParams(-1, dp(1)));
        LinearLayout nav = row();
        pad(nav, 12, 4, 12, 5);
        nav.setBackgroundColor(BASE);
        for (Screen target : Screen.values()) addTab(nav, target);
        root.addView(nav, full());
    }

    private void addTab(LinearLayout nav, Screen target) {
        boolean active = screen == target;
        int tint = active ? ACCENT : MUTED;
        LinearLayout tab = column();
        tab.setGravity(Gravity.CENTER);
        tab.setMinimumHeight(dp(53));
        pad(tab, 3, 4, 3, 4);
        tab.setBackground(ripple(active ? ACCENT_SOFT : Color.TRANSPARENT, 15, false));
        tab.setSelected(active);
        tab.setFocusable(true);
        tab.setContentDescription(target.label);
        tab.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(Button.class.getName());
            }
        });
        tab.setOnClickListener(v -> navigate(target));
        ImageView glyph = iconView(target.icon, 20, tint);
        tab.addView(glyph, new LinearLayout.LayoutParams(dp(20), dp(20)));
        TextView caption = text(target.label, 12, tint, active);
        caption.setGravity(Gravity.CENTER);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        tab.addView(caption, full());
        nav.addView(tab, spacedWeight());
    }

    private void showLibrary(LinearLayout body, int request) {
        LinearLayout filters = row();
        filters.addView(button("Tutti", !favorites, () -> {
            favorites = false;
            resetSelection();
            showScreen();
        }), spacedWeight());
        filters.addView(button("Preferiti", favorites, () -> {
            favorites = true;
            resetSelection();
            showScreen();
        }), spacedWeight());
        body.addView(filters, full());

        EditText search = addSearch(body, "Cerca titolo, artista o album");
        setupTracks(body);
        watchSearch(search, query -> {
            if (revision != request) return;
            adapter.filter(query);
            updateSelectionControls();
        });
        load(favorites ? store::favorites : store::tracks, result -> {
            if (revision == request) bindTracks(result, favorites
                    ? "Tocca Preferito nel lettore per ritrovare qui un brano."
                    : "Importa file audio da Download, dalla scheda SD o da una cartella.");
        });
    }

    private void showPlaylist(LinearLayout body, int request) {
        body.addView(button("‹ Tutte le playlist", false, () -> {
            openedPlaylist = -1;
            resetSelection();
            showScreen();
        }), full());
        LinearLayout playback = row();
        Button ordered = button("Riproduci tutto", true, () -> playTracks(tracks, 0, false));
        Button mix = button("Casuale", false, () -> {
            if (!tracks.isEmpty()) playTracks(tracks, ThreadLocalRandom.current().nextInt(tracks.size()), true);
        });
        ordered.setEnabled(false);
        mix.setEnabled(false);
        playback.addView(ordered, spacedWeight());
        playback.addView(mix, spacedWeight());
        body.addView(playback, full());
        setupTracks(body);
        long id = openedPlaylist;
        load(() -> store.playlistTracks(id), result -> {
            if (revision != request) return;
            bindTracks(result, "Seleziona i brani dalla libreria per riempire la playlist.");
            ordered.setEnabled(!result.isEmpty());
            mix.setEnabled(!result.isEmpty());
        });
    }

    private void showPlaylists(LinearLayout body, int request) {
        EditText search = addSearch(body, "Cerca playlist");
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setSelector(ripple(Color.TRANSPARENT, 13, false));
        body.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView placeholder = text("Caricamento…", 16, MUTED, false);
        pad(placeholder, 10, 18, 10, 12);
        body.addView(placeholder, full());
        list.setEmptyView(placeholder);
        load(store::playlists, playlists -> {
            if (revision != request) return;
            PlaylistsAdapter playlistAdapter = new PlaylistsAdapter(playlists, placeholder);
            list.setAdapter(playlistAdapter);
            playlistAdapter.filter(search.getText().toString());
            watchSearch(search, playlistAdapter::filter);
            list.setOnItemClickListener((parent, view, position, id) -> {
                MusicStore.Playlist item = playlistAdapter.getItem(position);
                openedPlaylist = item.id();
                playlistName = item.name();
                showScreen();
            });
        });
    }

    private EditText addSearch(LinearLayout body, String hint) {
        LinearLayout field = row();
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setBackground(stroked(PANEL, 15, TRIM));
        pad(field, 13, 0, 5, 0);
        field.addView(iconView(EvoIcon.Kind.SEARCH, 20, MUTED), new LinearLayout.LayoutParams(dp(20), dp(20)));
        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        search.setTextSize(15);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setOnEditorActionListener((view, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            hideKeyboard();
            return true;
        });
        search.setHint(hint);
        search.setBackgroundColor(Color.TRANSPARENT);
        search.setMinimumHeight(dp(47));
        pad(search, 9, 0, 8, 0);
        field.addView(search, weight());
        LinearLayout.LayoutParams layout = full();
        layout.setMargins(dp(2), dp(6), dp(2), dp(6));
        body.addView(field, layout);
        return search;
    }

    private void watchSearch(EditText field, Consumer<String> query) {
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { query.accept(s.toString()); }
            @Override public void afterTextChanged(Editable s) {}
        });
    }

    private void hideKeyboard() {
        View window = getWindow().getDecorView();
        InputMethodManager keyboard = getSystemService(InputMethodManager.class);
        if (keyboard != null && window.getWindowToken() != null) {
            keyboard.hideSoftInputFromWindow(window.getWindowToken(), 0);
        }
    }

    private void setupTracks(LinearLayout body) {
        LinearLayout toolbar = row();
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        section = text("Brani", 15, MUTED, true);
        section.setSingleLine(true);
        toolbar.addView(section, weight());
        more = button("Tutti", false, this::selectVisible);
        toolbar.addView(more);
        bulk = button("Seleziona", false, this::bulkAction);
        toolbar.addView(bulk);
        body.addView(toolbar, full());

        trackList = new ListView(this);
        trackList.setDivider(null);
        trackList.setSelector(ripple(Color.TRANSPARENT, 13, false));
        trackList.setClipToPadding(false);
        trackList.setPadding(0, 0, 0, dp(5));
        adapter = new TracksAdapter();
        tracks = Collections.emptyList();
        trackList.setAdapter(adapter);
        body.addView(trackList, new LinearLayout.LayoutParams(-1, 0, 1));
        empty = text("Caricamento…", 17, MUTED, false);
        pad(empty, 8, 16, 8, 14);
        body.addView(empty, full());
        trackList.setEmptyView(empty);
        trackList.setOnItemClickListener((parent, view, position, id) -> {
            MusicStore.Track track = adapter.getItem(position);
            if (selecting) toggleSelection(track.uri());
            else playTracks(adapter.shown, position, controller != null && controller.getShuffleModeEnabled());
        });
        trackList.setOnItemLongClickListener((parent, view, position, id) -> {
            selecting = true;
            toggleSelection(adapter.getItem(position).uri());
            return true;
        });
        updateSelectionControls();
    }

    private void bindTracks(List<MusicStore.Track> result, String placeholder) {
        tracks = result;
        adapter.defaultEmpty = placeholder;
        adapter.filter(adapter.query);
        updateSelectionControls();
    }

    private void selectVisible() {
        if (adapter == null) return;
        for (MusicStore.Track track : adapter.shown) selected.add(track.uri());
        adapter.notifyDataSetChanged();
        updateSelectionControls();
    }

    private void toggleSelection(String uri) {
        if (!selected.add(uri)) selected.remove(uri);
        adapter.notifyDataSetChanged();
        updateSelectionControls();
    }

    private void resetSelection() {
        selecting = false;
        selected.clear();
    }

    private void updateSelectionControls() {
        if (bulk == null) return;
        more.setVisibility(selecting ? View.VISIBLE : View.GONE);
        bulk.setEnabled(!tracks.isEmpty() || selecting);
        section.setText(selecting ? selected.size() + " selezionati" : adapter.getCount() + " brani");
        bulk.setText(selecting ? (selected.isEmpty() ? "Annulla" : "Azioni") : "Seleziona");
    }

    private void bulkAction() {
        if (!selecting) {
            selecting = true;
            updateSelectionControls();
            adapter.notifyDataSetChanged();
            return;
        }
        if (selected.isEmpty()) {
            resetSelection();
            updateSelectionControls();
            adapter.notifyDataSetChanged();
            return;
        }
        List<String> uris = new ArrayList<>(selected);
        long source = openedPlaylist;
        String[] options = source >= 0
                ? new String[]{"Aggiungi alla coda", "Aggiungi a una playlist", "Rimuovi da questa playlist", "Annulla selezione"}
                : new String[]{"Aggiungi alla coda", "Aggiungi a una playlist", "Annulla selezione"};
        new AlertDialog.Builder(this).setTitle(uris.size() + " brani selezionati")
                .setItems(options, (dialog, choice) -> {
                    switch (choice) {
                        case 0 -> {
                            if (!connected()) return;
                            LinkedHashSet<String> chosen = new LinkedHashSet<>(uris);
                            List<MusicStore.Track> items = tracks.stream().filter(t -> chosen.contains(t.uri()))
                                    .collect(java.util.stream.Collectors.toList());
                            controller.addMediaItems(toItems(items));
                            if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
                            tell(items.size() + " brani aggiunti alla coda");
                            finishSelection();
                        }
                        case 1 -> choosePlaylist(uris);
                        case 2 -> {
                            if (source < 0) finishSelection();
                            else load(() -> {
                                for (String uri : uris) store.removeTrack(source, uri);
                                return uris.size();
                            }, count -> finishSelection());
                        }
                        default -> finishSelection();
                    }
                }).show();
    }

    private void finishSelection() {
        resetSelection();
        showScreen();
    }

    private void choosePlaylist(List<String> uris) {
        load(store::playlists, playlists -> {
            String[] options = new String[playlists.size() + 1];
            options[0] = "Crea una playlist";
            for (int i = 0; i < playlists.size(); i++) options[i + 1] = playlists.get(i).name();
            new AlertDialog.Builder(this).setTitle("Aggiungi a playlist")
                    .setItems(options, (dialog, choice) -> {
                        if (choice == 0) createPlaylist(uris);
                        else load(() -> {
                            store.appendTracks(playlists.get(choice - 1).id(), uris);
                            return playlists.get(choice - 1).name();
                        }, name -> {
                            tell("Playlist aggiornata · " + name);
                            finishSelection();
                        });
                    }).show();
        });
    }

    private void createPlaylist(List<String> uris) {
        askName("Nuova playlist", "", name -> load(() -> {
            long id = store.createPlaylist(name);
            if (!uris.isEmpty()) store.appendTracks(id, uris);
            return id;
        }, id -> {
            tell("Playlist creata · " + name);
            resetSelection();
            screen = Screen.PLAYLISTS;
            openedPlaylist = id;
            playlistName = name;
            showScreen();
        }));
    }

    private void managePlaylist() {
        long id = openedPlaylist;
        new AlertDialog.Builder(this).setTitle(playlistName)
                .setItems(new String[]{"Riproduci tutti", "Riproduci in ordine casuale", "Rinomina", "Elimina playlist"}, (dialog, choice) -> {
                    switch (choice) {
                        case 0 -> playTracks(tracks, 0, false);
                        case 1 -> playTracks(tracks, (int) (Math.random() * tracks.size()), true);
                        case 2 -> askName("Rinomina playlist", playlistName, name -> load(() -> {
                            store.renamePlaylist(id, name);
                            return name;
                        }, updated -> {
                            playlistName = updated;
                            showScreen();
                        }));
                        case 3 -> new AlertDialog.Builder(this).setTitle("Eliminare la playlist?")
                                .setMessage("I file audio restano nella tua libreria.")
                                .setNegativeButton("Annulla", null)
                                .setPositiveButton("Elimina", (confirm, which) -> load(() -> {
                                    store.deletePlaylist(id);
                                    return true;
                                }, deleted -> {
                                    openedPlaylist = -1;
                                    finishSelection();
                                })).show();
                        default -> { }
                    }
                }).show();
    }

    private void askName(String label, String previous, Consumer<String> callback) {
        EditText name = new EditText(this);
        name.setSingleLine();
        name.setHint("Nome");
        name.setText(previous);
        name.setSelection(previous.length());
        LinearLayout frame = column();
        pad(frame, 22, 8, 22, 0);
        frame.addView(name, full());
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(label).setView(frame)
                .setNegativeButton("Annulla", null).setPositiveButton("Salva", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String value = name.getText().toString().trim();
                    if (value.isEmpty()) name.setError("Inserisci un nome");
                    else {
                        dialog.dismiss();
                        callback.accept(value);
                    }
                }));
        dialog.show();
    }

    private void showImportOptions() {
        if (importing) {
            tell("Importazione in corso…");
            return;
        }
        new AlertDialog.Builder(this).setTitle("Importa musica")
                .setItems(new String[]{"Seleziona file audio", "Seleziona un’intera cartella"}, (dialog, choice) -> {
                    if (choice == 0) launchPicker(MusicImport.filesIntent(), IMPORT_FILES);
                    else launchPicker(MusicImport.folderIntent(), IMPORT_FOLDER);
                }).show();
    }

    private void launchPicker(Intent intent, int request) {
        try {
            startActivityForResult(intent, request);
        } catch (android.content.ActivityNotFoundException error) {
            tell("Il selettore file di Android non è disponibile.");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == IMPORT_LYRICS) {
            String uri = lyricsImportTrack;
            lyricsImportTrack = null;
            if (result != RESULT_OK || data == null || uri == null || data.getData() == null) return;
            load(() -> {
                store.saveLyrics(uri, importer.readLyrics(data.getData()));
                return uri;
            }, this::showLyrics);
        } else if (result == RESULT_OK && data != null && (request == IMPORT_FILES || request == IMPORT_FOLDER)) {
            importing = true;
            tell("Importazione in corso…");
            List<Uri> uris = MusicImport.resultUris(data);
            load(() -> request == IMPORT_FILES ? importer.importFiles(uris, data.getFlags())
                    : importer.importFolder(data.getData(), data.getFlags()), count -> {
                importing = false;
                tell(count > 0 ? count + " nuovi brani importati" : "Nessun nuovo brano trovato.");
                if (screen == Screen.LIBRARY) showScreen();
            }, () -> importing = false);
        }
    }

    private void addMiniPlayer(LinearLayout root) {
        LinearLayout shell = column();
        shell.setBackground(stroked(PANEL, 18, TRIM));
        LinearLayout mini = row();
        mini.setGravity(Gravity.CENTER_VERTICAL);
        pad(mini, 8, 6, 7, 5);
        artwork = new PlaybackArtView(this);
        artwork.setEffectsEnabled(false);
        mini.addView(artwork, new LinearLayout.LayoutParams(dp(42), dp(42)));
        LinearLayout meta = column();
        pad(meta, 11, 3, 5, 3);
        meta.setOnClickListener(v -> navigate(Screen.PLAYER));
        meta.setFocusable(true);
        title = singleLine(text("Nessun brano", 16, INK, true));
        subtitle = singleLine(text("Apri il lettore", 12, MUTED, false));
        meta.addView(title);
        meta.addView(subtitle);
        mini.addView(meta, weight());
        play = iconButton(EvoIcon.Kind.PLAY, "Riproduci", true, 48, 22, this::togglePlay);
        play.setEnabled(false);
        mini.addView(play);
        shell.addView(mini, full());
        miniProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        miniProgress.setMax(1000);
        miniProgress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        miniProgress.setProgressBackgroundTintList(ColorStateList.valueOf(TRIM));
        miniProgress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams rail = new LinearLayout.LayoutParams(-1, dp(2));
        rail.setMargins(dp(10), 0, dp(10), dp(4));
        shell.addView(miniProgress, rail);
        LinearLayout.LayoutParams layout = full();
        layout.setMargins(dp(12), dp(4), dp(12), dp(7));
        root.addView(shell, layout);
    }

    private void showPlayer(LinearLayout body, boolean workout) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        body.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout column = column();
        pad(column, 0, 3, 0, 12);
        scroll.addView(column, new ScrollView.LayoutParams(-1, -2));

        LinearLayout hero = column();
        pad(hero, 16, 13, 16, 12);
        hero.setBackground(stroked(PANEL, 23, TRIM));
        if (!workout) {
            artwork = new PlaybackArtView(this);
            artwork.setEffectStyle(visualStyle);
            artwork.setEffectsEnabled(visualEffects);
            android.content.res.Configuration config = getResources().getConfiguration();
            int size = Math.max(100, Math.min(290, Math.min(config.screenWidthDp - 72, config.screenHeightDp - 160)));
            LinearLayout.LayoutParams cover = new LinearLayout.LayoutParams(dp(size), dp(size));
            cover.gravity = Gravity.CENTER_HORIZONTAL;
            cover.bottomMargin = dp(15);
            hero.addView(artwork, cover);
        }
        title = text("Nessun brano", workout ? 29 : 26, INK, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        subtitle = singleLine(text("Scegli un brano dalla libreria", 15, MUTED, false));
        pad(subtitle, 0, 3, 0, 0);
        hero.addView(title, full());
        hero.addView(subtitle, full());
        seek = new SeekBar(this);
        seek.setMax(1000);
        seek.setContentDescription("Posizione nel brano");
        seek.setProgressTintList(ColorStateList.valueOf(ACCENT));
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(TRIM));
        seek.setThumbTintList(ColorStateList.valueOf(ACCENT));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (fromUser && duration() > 0) updateClock(duration() * progress / 1000, duration());
            }
            @Override public void onStopTrackingTouch(SeekBar bar) {
                if (duration() > 0) controller.seekTo(duration() * bar.getProgress() / 1000);
                dragging = false;
            }
        });
        hero.addView(seek, new LinearLayout.LayoutParams(-1, dp(32)));
        LinearLayout times = row();
        pad(times, 4, 0, 4, 0);
        clock = text("0:00", 12, MUTED, false);
        clock.setTypeface(Typeface.MONOSPACE);
        totalTime = text("—:—", 12, MUTED, false);
        totalTime.setTypeface(Typeface.MONOSPACE);
        totalTime.setGravity(Gravity.END);
        times.addView(clock, weight());
        times.addView(totalTime, weight());
        hero.addView(times, full());

        LinearLayout transport = row();
        transport.setGravity(Gravity.CENTER);
        pad(transport, 0, 8, 0, 0);
        transport.addView(iconButton(EvoIcon.Kind.PREVIOUS, "Brano precedente", false, 52, 23, () -> {
            if (connected()) controller.seekToPrevious();
        }));
        int playSize = workout ? 76 : 66;
        play = iconButton(EvoIcon.Kind.PLAY, "Riproduci", true, playSize, 27, this::togglePlay);
        play.setEnabled(false);
        LinearLayout.LayoutParams primary = new LinearLayout.LayoutParams(dp(playSize), dp(playSize));
        primary.setMargins(dp(14), 0, dp(14), 0);
        transport.addView(play, primary);
        transport.addView(iconButton(EvoIcon.Kind.NEXT, "Brano successivo", false, 52, 23, () -> {
            if (connected()) controller.seekToNext();
        }));
        hero.addView(transport, full());
        column.addView(hero, full());

        if (workout) {
            column.addView(label("Allenamento"), full());
            LinearLayout routine = row();
            routine.addView(button("Brani consigliati", true, this::recommendWorkout), spacedWeight());
            routine.addView(button("Imposta timer", false, this::chooseTimer), spacedWeight());
            column.addView(routine, full());
        } else {
            LinearLayout actions = row();
            shuffle = button("Casuale", false, () -> {
                if (connected()) controller.setShuffleModeEnabled(!controller.getShuffleModeEnabled());
            });
            repeat = button("Ripeti", false, () -> {
                if (connected()) controller.setRepeatMode((controller.getRepeatMode() + 1) % 3);
            });
            actions.addView(shuffle, spacedWeight());
            actions.addView(repeat, spacedWeight());
            column.addView(actions, full());
            LinearLayout details = row();
            favorite = button("☆ Preferito", false, this::toggleFavorite);
            details.addView(favorite, spacedWeight());
            details.addView(button("Testo", false, () -> {
                String uri = currentUri();
                if (uri == null) tell("Seleziona un brano");
                else showLyrics(uri);
            }), spacedWeight());
            details.addView(button("Coda", false, this::showQueue), spacedWeight());
            column.addView(details, full());
            column.addView(label("Loop di un passaggio"), full());
            LinearLayout loop = row();
            loop.addView(button("Segna A", false, () -> send(PlaybackService.CMD_SET_A, Bundle.EMPTY, true)), spacedWeight());
            loop.addView(button("Segna B", false, () -> send(PlaybackService.CMD_SET_B, Bundle.EMPTY, true)), spacedWeight());
            loop.addView(button("Azzera", false, () -> send(PlaybackService.CMD_CLEAR_LOOP, Bundle.EMPTY, true)), spacedWeight());
            column.addView(loop, full());
            Button effects = button(effectsLabel(), false, () -> {});
            effects.setOnClickListener(v -> showVisualEffects(effects));
            LinearLayout.LayoutParams effectsLayout = full();
            effectsLayout.topMargin = dp(6);
            column.addView(effects, effectsLayout);
        }

        protection = text("", 15, MUTED, false);
        pad(protection, 14, 12, 14, 12);
        protection.setBackground(stroked(PANEL, 15, TRIM));
        LinearLayout.LayoutParams safetyLayout = full();
        safetyLayout.topMargin = dp(10);
        column.addView(protection, safetyLayout);
        column.addView(button("Protezione udito", false, this::showHearingDetails), full());
    }

    private String effectsLabel() {
        return "Effetti visivi · " + (visualEffects ? styleLabel(visualStyle) : "Spenti");
    }

    private static String styleLabel(PlaybackArtView.Style style) {
        return switch (style) {
            case VINYL -> "Vinile";
            case AMBIENT -> "Aurora";
            case PULSE -> "Impulso";
        };
    }

    private void showVisualEffects(Button effects) {
        PlaybackArtView.Style[] styles = PlaybackArtView.Style.values();
        String[] choices = new String[styles.length + 1];
        choices[0] = "Spenti";
        for (int i = 0; i < styles.length; i++) choices[i + 1] = styleLabel(styles[i]);
        new AlertDialog.Builder(this).setTitle("Effetti visivi")
                .setSingleChoiceItems(choices, visualEffects ? visualStyle.ordinal() + 1 : 0, (dialog, option) -> {
                    visualEffects = option > 0;
                    if (visualEffects) visualStyle = styles[option - 1];
                    getSharedPreferences(APPEARANCE, MODE_PRIVATE).edit()
                            .putBoolean(VISUAL_EFFECTS, visualEffects).putString(VISUAL_STYLE, visualStyle.name()).apply();
                    if (artwork != null) {
                        artwork.setEffectStyle(visualStyle);
                        artwork.setEffectsEnabled(visualEffects);
                    }
                    effects.setText(effectsLabel());
                    dialog.dismiss();
                }).setNegativeButton("Chiudi", null).show();
    }

    private void updateClock(long position, long duration) {
        letText(clock, time(position));
        letText(totalTime, duration > 0 ? time(duration) : "—:—");
    }

    private long duration() {
        if (controller == null) return 0L;
        long duration = controller.getDuration();
        return duration == C.TIME_UNSET ? 0L : Math.max(0L, duration);
    }

    private void refreshPlayer() {
        if (controller == null) return;
        updateLyrics();
        if (title == null) return;
        MediaItem current = controller.getCurrentMediaItem();
        MediaMetadata metadata = current == null ? MediaMetadata.EMPTY : current.mediaMetadata;
        letText(title, TextUtils.isEmpty(metadata.title) ? "Nessun brano" : metadata.title);
        CharSequence artist = TextUtils.isEmpty(metadata.artist) ? metadata.albumTitle : metadata.artist;
        letText(subtitle, TextUtils.isEmpty(artist) ? (current == null ? "Scegli un brano dalla libreria" : "Artista sconosciuto") : artist);
        if (play != null) {
            boolean pause = controller.getPlayWhenReady();
            String description = pause ? "Pausa" : "Riproduci";
            if (!TextUtils.equals(play.getContentDescription(), description)) {
                int size = miniProgress != null ? 22 : 27;
                play.setImageDrawable(new EvoIcon(pause ? EvoIcon.Kind.PAUSE : EvoIcon.Kind.PLAY, BASE, dp(size)));
                play.setContentDescription(description);
                play.setTooltipText(description);
            }
            play.setEnabled(current != null);
        }
        long length = duration();
        long position = controller.getCurrentPosition();
        int progress = length == 0 ? 0 : (int) Math.min(1000, position * 1000 / length);
        if (miniProgress != null) miniProgress.setProgress(progress);
        if (seek != null && !dragging) {
            seek.setEnabled(length > 0);
            seek.setProgress(progress);
            updateClock(position, length);
        }
        if (repeat != null) letText(repeat, switch (controller.getRepeatMode()) {
            case Player.REPEAT_MODE_ONE -> "Ripeti · 1";
            case Player.REPEAT_MODE_ALL -> "Ripeti · tutti";
            case Player.REPEAT_MODE_OFF -> "Ripeti · off";
            default -> "Ripeti · off";
        });
        if (shuffle != null) letText(shuffle, controller.getShuffleModeEnabled() ? "Casuale · on" : "Casuale · off");
        if (favorite != null) syncFavorite(currentUri());
        updateArtwork(current == null ? null : current.mediaId, metadata.artworkData);
    }

    private void updateArtwork(String uri, byte[] preferred) {
        if (!visible || artwork == null) return;
        artwork.setPlaying(screen == Screen.PLAYER && controller.isPlaying());
        boolean newTrack = !Objects.equals(uri, artworkTrack);
        if (!newTrack && artworkData == preferred) return;
        if (newTrack) artwork.setArtwork(null);
        artworkTrack = uri;
        artworkData = preferred;
        PlaybackArtView target = artwork;
        artworkLoader.load(uri, preferred, bitmap -> {
            if (artwork == target) target.setArtwork(bitmap);
        });
    }

    private void syncFavorite(String uri) {
        favorite.setEnabled(uri != null);
        if (uri == null) {
            favoriteTrack = null;
            letText(favorite, "☆ Preferito");
            return;
        }
        if (uri.equals(favoriteTrack)) return;
        favoriteTrack = uri;
        load(() -> store.track(uri), track -> {
            if (favorite != null && uri.equals(currentUri())) {
                letText(favorite, track != null && track.favorite() ? "★ Preferito" : "☆ Preferito");
            }
        });
    }

    private void toggleFavorite() {
        String uri = currentUri();
        if (uri != null) load(() -> store.toggleFavorite(uri), liked -> {
            if (favorite != null && uri.equals(currentUri())) letText(favorite, liked ? "★ Preferito" : "☆ Preferito");
        });
    }

    private String currentUri() {
        MediaItem item = controller == null ? null : controller.getCurrentMediaItem();
        return item == null ? null : item.mediaId;
    }

    private void showQueue() {
        if (!connected()) return;
        int count = controller.getMediaItemCount();
        if (count == 0) {
            tell("La coda è vuota");
            return;
        }
        String[] items = new String[count];
        for (int i = 0; i < count; i++) {
            MediaItem item = controller.getMediaItemAt(i);
            items[i] = item.mediaMetadata.title == null ? "Brano " + (i + 1) : item.mediaMetadata.title.toString();
        }
        new AlertDialog.Builder(this).setTitle("Coda · " + count + " brani")
                .setSingleChoiceItems(items, controller.getCurrentMediaItemIndex(), (dialog, item) -> {
                    controller.seekToDefaultPosition(item);
                    if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
                    controller.play();
                    dialog.dismiss();
                }).setNegativeButton("Chiudi", null).show();
    }

    private void togglePlay() {
        if (!connected()) return;
        if (controller.getMediaItemCount() == 0) {
            navigate(Screen.LIBRARY);
        } else if (controller.getPlayWhenReady()) {
            controller.pause();
        } else {
            if (controller.getPlaybackState() == Player.STATE_IDLE) controller.prepare();
            if (controller.getPlaybackState() == Player.STATE_ENDED) controller.seekToDefaultPosition();
            controller.play();
        }
    }

    private void playTracks(List<MusicStore.Track> source, int index, boolean random) {
        if (source.isEmpty()) {
            tell("Non ci sono brani da riprodurre");
            return;
        }
        if (!connected()) return;
        controller.setShuffleModeEnabled(random);
        controller.setMediaItems(toItems(source), index, 0);
        controller.prepare();
        controller.play();
        if (screen != Screen.WORKOUT) navigate(Screen.PLAYER);
    }

    private List<MediaItem> toItems(List<MusicStore.Track> list) {
        List<MediaItem> items = new ArrayList<>(list.size());
        for (MusicStore.Track track : list) {
            MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                    .setTitle(track.title()).setArtist(track.artist()).setAlbumTitle(track.album())
                    .setIsPlayable(true).setIsBrowsable(false);
            if (track.artworkUri() != null) metadata.setArtworkUri(Uri.parse(track.artworkUri()));
            items.add(new MediaItem.Builder().setMediaId(track.uri())
                    .setUri(track.uri()).setMediaMetadata(metadata.build()).build());
        }
        return items;
    }

    private void recommendWorkout() {
        load(() -> store.recommended(true), result -> {
            if (result.isEmpty()) {
                tell("Importa prima almeno un brano");
                return;
            }
            String[] titles = result.stream().map(MusicStore.Track::title).toArray(String[]::new);
            new AlertDialog.Builder(this).setTitle("Consigliati per lo sport")
                    .setItems(titles, (dialog, index) -> startWorkout(result, index))
                    .setNegativeButton("Chiudi", null)
                    .setNeutralButton("Salva playlist", (dialog, ignored) -> {
                        List<String> uris = new ArrayList<>(result.size());
                        for (MusicStore.Track track : result) uris.add(track.uri());
                        createPlaylist(uris);
                    })
                    .setPositiveButton("Avvia 30 min", (dialog, ignored) -> startWorkout(result, 0))
                    .show();
        });
    }

    private void startWorkout(List<MusicStore.Track> recommended, int index) {
        if (!connected()) return;
        sendWorkout(30);
        playTracks(recommended, index, false);
    }

    private void chooseTimer() {
        String[] choices = {"15 minuti", "30 minuti", "45 minuti", "60 minuti", "Disattiva"};
        int[] minutes = {15, 30, 45, 60, 0};
        new AlertDialog.Builder(this).setTitle("Metti in pausa dopo…")
                .setPositiveButton("Chiudi", null)
                .setItems(choices, (dialog, which) -> sendWorkout(minutes[which])).show();
    }

    private void sendWorkout(int minutes) {
        Bundle args = new Bundle();
        args.putInt(PlaybackService.WORKOUT_MINUTES, minutes);
        send(PlaybackService.CMD_WORKOUT, args, true);
    }

    private boolean connected() {
        if (controller != null) return true;
        tell("Attendi il collegamento al lettore");
        return false;
    }

    private void refreshStatus() {
        if (controller == null || statusPending) return;
        statusPending = true;
        send(PlaybackService.CMD_GET_STATUS, Bundle.EMPTY, false);
    }

    private void send(String action, Bundle args, boolean feedback) {
        if (!connected()) return;
        ListenableFuture<SessionResult> result = controller.sendCustomCommand(new SessionCommand(action, Bundle.EMPTY), args);
        result.addListener(() -> {
            if (action.equals(PlaybackService.CMD_GET_STATUS)) statusPending = false;
            if (isDestroyed()) return;
            try {
                SessionResult reply = result.get();
                if (reply.resultCode == SessionResult.RESULT_SUCCESS) {
                    status = reply.extras;
                    renderStatus();
                } else if (feedback) {
                    tell(action.equals(PlaybackService.CMD_SET_B)
                            ? "Segna A, poi spostati in avanti di almeno un secondo e segna B."
                            : "Comando non disponibile per questo brano.");
                }
            } catch (Exception error) {
                if (feedback) tell("Comando non disponibile");
            }
        }, this::runOnUiThread);
    }

    private void renderStatus() {
        if (protection == null) return;
        long week = status.getLong(PlaybackService.STATUS_WEEK_LISTEN_MS);
        long timer = status.getLong(PlaybackService.STATUS_WORKOUT_REMAINING_MS, -1);
        long a = status.getLong(PlaybackService.STATUS_A_MS, -1);
        long b = status.getLong(PlaybackService.STATUS_B_MS, -1);
        int limit = status.getInt(PlaybackService.STATUS_VOLUME_LIMIT_STEP, -1);
        int maximum = status.getInt(PlaybackService.STATUS_VOLUME_MAX_STEP);
        int current = status.getInt(PlaybackService.STATUS_VOLUME_CURRENT_STEP, -1);
        int gain = status.getInt(PlaybackService.STATUS_GAIN_PERCENT, 50);
        boolean protectedAudio = status.getBoolean(PlaybackService.STATUS_PROTECTION_ENABLED, true);
        float db = status.getFloat(PlaybackService.STATUS_ANDROID_ATTENUATION_DB, Float.NaN);
        String header = screen == Screen.WORKOUT
                ? "Timer · " + (timer >= 0 ? time(timer) : "spento")
                : "Loop A–B · " + (a < 0 ? "spento" : time(a) + " → " + (b < 0 ? "segna B" : time(b)));
        String steps = current >= 0 && maximum > 0 ? current + "/" + maximum : "—";
        String cap = limit < 0 ? "" : " · obiettivo " + limit + "/" + maximum;
        if (status.getBoolean(PlaybackService.STATUS_VOLUME_ADJUSTMENT_UNAVAILABLE)) {
            cap += " · regolazione non disponibile";
        }
        String attenuation = Float.isFinite(db) ? String.format(Locale.ITALIAN, " · Android %.1f dB relativi", db) : "";
        ListeningProfile profile = currentProfile();
        String profileState = profile != ListeningProfile.NATURAL
                && !status.getBoolean(PlaybackService.STATUS_LISTENING_PROFILE_ACTIVE)
                ? " · equalizzatore non attivo" : "";
        letText(protection, header + "\nUscita · " + audioOutput()
                + "\nProfilo · " + profileLabel(profile) + profileState
                + "\nProtezione udito · " + (protectedAudio ? "Attiva" : "Spenta")
                + "\nVolume Android " + steps + cap
                + "\nGuadagno del lettore max " + gain + "%" + attenuation
                + "\nAscolto negli ultimi 7 giorni · " + (week / 3_600_000) + " h "
                + (week / 60_000 % 60) + " min");
    }

    private String audioOutput() {
        String name = switch (status.getString(PlaybackService.STATUS_OUTPUT_TYPE, "UNKNOWN")) {
            case "SPEAKER" -> "Altoparlante";
            case "BLUETOOTH" -> "Bluetooth";
            case "WIRED" -> "Jack audio";
            case "USB" -> "Audio USB";
            default -> "Uscita generica";
        };
        if (!status.getBoolean(PlaybackService.STATUS_OUTPUT_REPORTED) && !name.equals("Uscita generica")) {
            return name + " (stima)";
        }
        return name;
    }

    private void showHearingDetails() {
        new AlertDialog.Builder(this).setTitle("Protezione udito")
                .setMessage("Con la protezione attiva, EvoMusica adatta il limite del volume all'uscita "
                        + "audio. Usa al massimo metà dei livelli "
                        + "disponibili con l'altoparlante e il 40% con jack, Bluetooth, audio USB o uscite generiche. "
                        + "Con una curva Android utilizzabile, abbassa ancora il limite se serve a stare almeno "
                        + "12 dB sotto il massimo di quell'uscita. Il guadagno interno del lettore resta al massimo al 50%.\n\n"
                        + "I dB mostrati sono relativi alla curva di volume Android. Il contatore indica il tempo "
                        + "di riproduzione in EvoMusica. La pressione all'orecchio e la dose OMS/ITU richiedono "
                        + "una misura acustica calibrata.")
                .setNegativeButton("Chiudi", null).setPositiveButton("Impostazioni audio", (dialog, which) -> showAudio())
                .show();
    }

    private void showAudio() {
        if (!connected()) return;
        if (!status.containsKey(PlaybackService.STATUS_PROTECTION_ENABLED)) {
            refreshStatus();
            tell("Attendi il caricamento delle impostazioni audio");
            return;
        }
        ListeningProfile previousProfile = currentProfile();
        boolean previousProtection = status.getBoolean(PlaybackService.STATUS_PROTECTION_ENABLED, true);
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = column();
        pad(content, 22, 8, 22, 12);
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        content.addView(text("Profilo d’ascolto", 16, INK, true), full());
        RadioGroup profiles = new RadioGroup(this);
        ListeningProfile[] options = ListeningProfile.values();
        int[] optionIds = new int[options.length];
        for (int i = 0; i < options.length; i++) {
            RadioButton radio = new RadioButton(this);
            optionIds[i] = View.generateViewId();
            radio.setId(optionIds[i]);
            radio.setText(profileLabel(options[i]));
            radio.setMinHeight(dp(48));
            profiles.addView(radio);
        }
        profiles.check(optionIds[previousProfile.ordinal()]);
        content.addView(profiles, full());
        TextView profileHint = text(profileDescription(previousProfile), 14, MUTED, false);
        pad(profileHint, 0, 0, 0, 12);
        content.addView(profileHint, full());
        profiles.setOnCheckedChangeListener((group, id) -> {
            for (int i = 0; i < optionIds.length; i++) {
                if (optionIds[i] == id) profileHint.setText(profileDescription(options[i]));
            }
        });

        Switch hearing = new Switch(this);
        hearing.setText("Protezione udito");
        hearing.setTextSize(16);
        hearing.setMinHeight(dp(48));
        hearing.setChecked(previousProtection);
        content.addView(hearing, full());
        TextView hearingHint = text("Disattivandola durante l’ascolto, la musica va in pausa.", 14, MUTED, false);
        pad(hearingHint, 0, 0, 0, 10);
        content.addView(hearingHint, full());
        content.addView(button("Audio di Android", false, this::showSystemAudio), full());

        new AlertDialog.Builder(this).setTitle("Audio").setView(scroll)
                .setNegativeButton("Annulla", null).setPositiveButton("Applica", (dialog, which) -> {
                    if (hearing.isChecked() != previousProtection) {
                        Bundle input = new Bundle();
                        input.putBoolean(PlaybackService.PROTECTION_ENABLED, hearing.isChecked());
                        send(PlaybackService.CMD_SET_PROTECTION, input, true);
                    }
                    for (int i = 0; i < optionIds.length; i++) {
                        if (optionIds[i] != profiles.getCheckedRadioButtonId() || options[i] == previousProfile) continue;
                        Bundle input = new Bundle();
                        input.putString(PlaybackService.PROFILE_NAME, options[i].name());
                        send(PlaybackService.CMD_SET_LISTENING_PROFILE, input, true);
                        break;
                    }
                }).show();
    }

    private ListeningProfile currentProfile() {
        ListeningProfile profile = ListeningProfile.parse(status.getString(PlaybackService.STATUS_LISTENING_PROFILE));
        return profile == null ? ListeningProfile.NATURAL : profile;
    }

    private static String profileLabel(ListeningProfile profile) {
        return switch (profile) {
            case NATURAL -> "Naturale";
            case VOICE -> "Voce";
            case SOUNDTRACK -> "Colonne sonore";
            case SPORT -> "Sport";
        };
    }

    private static String profileDescription(ListeningProfile profile) {
        return switch (profile) {
            case NATURAL -> "Segue il suono impostato in Android.";
            case VOICE -> "Mette in risalto le frequenze delle voci.";
            case SOUNDTRACK -> "Lascia più spazio ai bassi e agli strumenti brillanti.";
            case SPORT -> "Dà risalto al ritmo e attenua bassi profondi e acuti.";
        };
    }

    private void showSystemAudio() {
        int sessionId = status.getInt(PlaybackService.STATUS_AUDIO_SESSION_ID, 0);
        if (sessionId > 0) {
            Intent effects = new Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
                    .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, sessionId)
                    .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, getPackageName())
                    .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
            try {
                startActivityForResult(effects, AUDIO_EFFECTS);
                return;
            } catch (android.content.ActivityNotFoundException | SecurityException ignored) {
                // MIUI versions expose different audio settings.
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_SOUND_SETTINGS));
        } catch (android.content.ActivityNotFoundException error) {
            tell("Apri Suoni e vibrazione dalle impostazioni Android.");
        }
    }

    private void showLyrics(String uri) {
        if (isFinishing()) return;
        int request = ++lyricsRequest;
        load(() -> MusicImport.parseLyrics(store.lyrics(uri)), lyrics -> {
            if (request != lyricsRequest || !uri.equals(currentUri()) || !visible) return;
            closeLyrics();
            lyricsTrack = uri;
            lyricsPanel = new LyricsPanel(this, uri, lyrics, () -> {
                lyricsImportTrack = uri;
                launchPicker(MusicImport.lyricsIntent(), IMPORT_LYRICS);
            }, position -> {
                if (!uri.equals(currentUri()) || !controller.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM)) return;
                long length = duration();
                controller.seekTo(length > 0 ? Math.min(position, length - 1) : position);
            });
            lyricsPanel.show();
            updateLyrics();
        });
    }

    private void updateLyrics() {
        if (lyricsPanel == null) return;
        if (!lyricsPanel.isShowing() || !Objects.equals(lyricsTrack, currentUri())) closeLyrics();
        else lyricsPanel.updatePosition(controller.getCurrentPosition());
    }

    private void closeLyrics() {
        if (lyricsPanel != null) lyricsPanel.dismiss();
        lyricsPanel = null;
        lyricsTrack = null;
    }

    private final class TracksAdapter extends BaseAdapter {
        private List<MusicStore.Track> shown = Collections.emptyList();
        private String query = "";
        private String defaultEmpty = "Caricamento…";

        void filter(String filter) {
            query = filter;
            String normalized = filter.trim().toLowerCase(Locale.ROOT);
            if (normalized.isEmpty()) shown = tracks;
            else shown = tracks.stream().filter(track -> (track.title() + " " + track.artist() + " " + track.album())
                    .toLowerCase(Locale.ROOT).contains(normalized)).collect(java.util.stream.Collectors.toList());
            empty.setText(normalized.isEmpty() ? defaultEmpty : "Nessun brano corrispondente.");
            notifyDataSetChanged();
        }

        @Override public int getCount() { return shown.size(); }
        @Override public MusicStore.Track getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View recycled, ViewGroup parent) {
            MusicStore.Track track = getItem(position);
            TrackRow cell = recycled instanceof TrackRow row ? row : new TrackRow();
            String artist = track.artist() == null || track.artist().trim().isEmpty() ? "Artista sconosciuto" : track.artist();
            String hint = track.durationMs() > 0 ? time(track.durationMs()) : "";
            if (track.favorite()) hint = "★ " + hint;
            boolean checked = selecting && selected.contains(track.uri());
            EvoIcon.Kind icon = checked ? EvoIcon.Kind.CHECK : EvoIcon.Kind.DISC;
            cell.bind(icon, checked || !selecting ? ACCENT : MUTED, track.title(), artist, hint, false, checked);
            return cell;
        }
    }

    private final class PlaylistsAdapter extends BaseAdapter {
        private final List<MusicStore.Playlist> playlists;
        private final TextView emptyView;
        private List<MusicStore.Playlist> shown;

        PlaylistsAdapter(List<MusicStore.Playlist> playlists, TextView emptyView) {
            this.playlists = playlists;
            this.shown = playlists;
            this.emptyView = emptyView;
        }

        void filter(String query) {
            String pattern = query.trim().toLowerCase(Locale.ROOT);
            shown = pattern.isEmpty() ? playlists : playlists.stream()
                    .filter(item -> item.name().toLowerCase(Locale.ROOT).contains(pattern))
                    .collect(java.util.stream.Collectors.toList());
            emptyView.setText(pattern.isEmpty() ? getString(R.string.playlists_empty) : "Nessuna playlist corrispondente.");
            notifyDataSetChanged();
        }

        @Override public int getCount() { return shown.size(); }
        @Override public MusicStore.Playlist getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return getItem(position).id(); }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            MusicStore.Playlist item = getItem(position);
            TrackRow cell = recycled instanceof TrackRow row ? row : new TrackRow();
            String family = item.name().split("[ -]", 2)[0].toLowerCase(Locale.ROOT);
            int accent = PLAYLIST_COLORS[Math.floorMod(family.hashCode(), PLAYLIST_COLORS.length)];
            String count = item.trackCount() == 1 ? "1 brano" : item.trackCount() + " brani";
            cell.bind(EvoIcon.Kind.PLAYLIST, accent, item.name(), count, "", true, false);
            return cell;
        }
    }

    private final class TrackRow extends LinearLayout {
        private final ImageView badge;
        private final TextView primary;
        private final TextView secondary;
        private final TextView detail;
        private final ImageView chevron;

        TrackRow() {
            super(MainActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(dp(64));
            pad(this, 6, 6, 9, 6);
            badge = iconView(EvoIcon.Kind.DISC, 22, ACCENT);
            pad(badge, 12, 12, 12, 12);
            addView(badge, new LinearLayout.LayoutParams(dp(46), dp(46)));
            LinearLayout copy = column();
            pad(copy, 12, 0, 8, 0);
            primary = text("", 16, INK, true);
            primary.setEllipsize(TextUtils.TruncateAt.END);
            secondary = singleLine(text("", 13, MUTED, false));
            pad(secondary, 0, 2, 0, 0);
            copy.addView(primary, full());
            copy.addView(secondary, full());
            addView(copy, weight());
            detail = text("", 13, MUTED, false);
            addView(detail);
            chevron = iconView(EvoIcon.Kind.CHEVRON, 17, MUTED);
            addView(chevron, new LinearLayout.LayoutParams(dp(17), dp(17)));
        }

        void bind(EvoIcon.Kind mark, int accent, String title, String subtitle, String duration,
                  boolean playlist, boolean checked) {
            badge.setImageDrawable(new EvoIcon(mark, accent, dp(22)));
            if (playlist) {
                GradientDrawable tile = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                        new int[]{androidx.core.graphics.ColorUtils.blendARGB(PANEL, accent, 0.26f), PANEL});
                tile.setCornerRadius(dp(13));
                badge.setBackground(tile);
            } else {
                badge.setBackground(round(checked ? ACCENT_SOFT : PANEL, 13));
            }
            setBackground(checked ? round(0xff192f30, 13) : null);
            setActivated(checked);
            primary.setMaxLines(playlist ? 2 : 1);
            primary.setText(title);
            secondary.setText(subtitle);
            detail.setText(duration);
            detail.setVisibility(playlist || duration.isEmpty() ? View.GONE : View.VISIBLE);
            chevron.setVisibility(playlist ? View.VISIBLE : View.GONE);
        }
    }

    private <T> void load(Callable<T> operation, Consumer<T> success) {
        load(operation, success, () -> {});
    }

    private <T> void load(Callable<T> operation, Consumer<T> success, Runnable failure) {
        DISK.execute(() -> {
            try {
                T result = operation.call();
                runOnUiThread(() -> {
                    if (!isDestroyed() && !isFinishing()) success.accept(result);
                });
            } catch (Exception error) {
                android.util.Log.w("EvoMusica", "Operazione locale interrotta", error);
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    failure.run();
                    tell("Operazione non riuscita. Controlla il file o riprova.");
                });
            }
        });
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void pad(View view, int left, int top, int right, int bottom) {
        view.setPadding(dp(left), dp(top), dp(right), dp(bottom));
    }

    private LinearLayout row() { return new LinearLayout(this); }

    private LinearLayout column() {
        LinearLayout result = new LinearLayout(this);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    private LinearLayout.LayoutParams full() { return new LinearLayout.LayoutParams(-1, -2); }

    private LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, -2, 1); }

    private LinearLayout.LayoutParams spacedWeight() {
        LinearLayout.LayoutParams result = weight();
        result.setMargins(dp(2), dp(2), dp(2), dp(2));
        return result;
    }

    private GradientDrawable round(int fill, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private GradientDrawable stroked(int fill, int radius, int stroke) {
        GradientDrawable background = round(fill, radius);
        background.setStroke(dp(1), stroke);
        return background;
    }

    private RippleDrawable ripple(int fill, int radius, boolean primary) {
        return new RippleDrawable(ColorStateList.valueOf(primary ? 0x30000000 : 0x32aaffcc),
                round(fill, radius), round(Color.WHITE, radius));
    }

    private ImageView iconView(EvoIcon.Kind icon, int size, int tint) {
        ImageView view = new ImageView(this);
        view.setImageDrawable(new EvoIcon(icon, tint, dp(size)));
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return view;
    }

    private ImageButton iconButton(EvoIcon.Kind icon, String label, boolean primary, int diameter,
                                   int glyphSize, Runnable action) {
        ImageButton control = new ImageButton(this);
        control.setImageDrawable(new EvoIcon(icon, primary ? BASE : INK, dp(glyphSize)));
        control.setScaleType(ImageView.ScaleType.CENTER);
        control.setContentDescription(label);
        control.setTooltipText(label);
        control.setBackground(ripple(primary ? ACCENT : BUTTON, diameter, primary));
        control.setLayoutParams(new LinearLayout.LayoutParams(dp(diameter), dp(diameter)));
        control.setStateListAnimator(null);
        pad(control, 0, 0, 0, 0);
        control.setOnClickListener(v -> action.run());
        return control;
    }

    private TextView label(String content) {
        TextView heading = text(content, 16, INK, true);
        pad(heading, 4, 12, 4, 4);
        return heading;
    }

    private TextView text(String content, int size, int color, boolean bold) {
        TextView result = new TextView(this);
        result.setText(content);
        result.setTextSize(size);
        result.setTextColor(color);
        if (bold) result.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return result;
    }

    private TextView singleLine(TextView text) {
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
        return text;
    }

    private Button button(String label, boolean primary, Runnable action) {
        Button result = new Button(this);
        result.setText(label);
        result.setAllCaps(false);
        result.setTextSize(14);
        result.setMinWidth(0);
        result.setMinimumWidth(0);
        result.setMinHeight(dp(48));
        result.setMinimumHeight(dp(48));
        result.setStateListAnimator(null);
        result.setTextColor(new ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{primary ? 0xff44543c : 0xff89979f, primary ? BASE : INK}));
        result.setBackground(ripple(primary ? ACCENT : BUTTON, 13, primary));
        pad(result, 8, 0, 8, 0);
        result.setOnClickListener(v -> action.run());
        return result;
    }

    private static void letText(TextView view, CharSequence content) {
        if (view != null && !TextUtils.equals(view.getText(), content)) view.setText(content);
    }

    private void tell(String message) { Toast.makeText(this, message, Toast.LENGTH_SHORT).show(); }

    private static String time(long millis) {
        long seconds = Math.max(0, millis) / 1000;
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }
}
