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
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

@UnstableApi
public final class MainActivity extends Activity {
    private static final int BASE = 0xff101419;
    private static final int PANEL = 0xff1a2229;
    private static final int BUTTON = 0xff2a353d;
    private static final int INK = 0xfff0f3f5;
    private static final int MUTED = 0xffb0bec6;
    private static final int ACCENT = 0xffcaf574;
    private static final int IMPORT_FILES = 101;
    private static final int IMPORT_FOLDER = 102;
    private static final int IMPORT_LYRICS = 103;
    private static final int AUDIO_EFFECTS = 104;
    private static final ExecutorService DISK = Executors.newSingleThreadExecutor();

    private enum Screen { LIBRARY, PLAYLISTS, WORKOUT, PLAYER }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final LinkedHashSet<String> selected = new LinkedHashSet<>();
    private MusicStore store;
    private MusicImport importer;
    private UsbMusicImport usbImporter;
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
    private int revision;
    private List<MusicStore.Track> tracks = Collections.emptyList();
    private TracksAdapter adapter;
    private ListView trackList;
    private TextView title;
    private TextView subtitle;
    private TextView clock;
    private TextView protection;
    private TextView section;
    private TextView empty;
    private Button play;
    private Button repeat;
    private Button shuffle;
    private Button favorite;
    private Button bulk;
    private Button more;
    private SeekBar seek;
    private String favoriteTrack;
    private String lyricsImportTrack;
    private TextView syncedLyrics;
    private ScrollView lyricsScroll;
    private String lyricsTrack;
    private List<MusicImport.LyricLine> lyricLines = Collections.emptyList();
    private int lastLyricLine = -2;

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
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (connection != null) MediaController.releaseFuture(connection);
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
        int request = ++revision;
        adapter = null;
        trackList = null;
        title = subtitle = clock = protection = section = empty = null;
        play = repeat = shuffle = favorite = bulk = more = null;
        seek = null;
        dragging = false;
        favoriteTrack = null;

        LinearLayout root = column();
        root.setBackgroundColor(BASE);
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
        pad(header, 20, 10, 14, 6);
        TextView name = text(screen == Screen.LIBRARY ? "EvoMusica" : switch (screen) {
            case PLAYLISTS -> openedPlaylist >= 0 ? playlistName : "Playlist";
            case WORKOUT -> "Allenamento";
            case PLAYER -> "In riproduzione";
            default -> "EvoMusica";
        }, 28, INK, true);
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
        pad(body, 16, 0, 16, 0);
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
        LinearLayout nav = row();
        pad(nav, 8, 3, 8, 5);
        nav.setBackgroundColor(PANEL);
        addTab(nav, "Brani", Screen.LIBRARY);
        addTab(nav, "Playlist", Screen.PLAYLISTS);
        addTab(nav, "Sport", Screen.WORKOUT);
        addTab(nav, "Player", Screen.PLAYER);
        root.addView(nav, full());
    }

    private void addTab(LinearLayout nav, String label, Screen target) {
        Button tab = button(label, screen == target, () -> navigate(target));
        tab.setSelected(screen == target);
        tab.setTextSize(13);
        tab.setPadding(dp(3), 0, dp(3), 0);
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

        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        search.setTextSize(16);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setHint("Cerca titolo, artista o album");
        search.setBackground(round(PANEL, 14));
        pad(search, 14, 9, 14, 9);
        LinearLayout.LayoutParams searchLayout = full();
        searchLayout.setMargins(dp(2), dp(6), dp(2), dp(4));
        body.addView(search, searchLayout);
        setupTracks(body);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                adapter.filter(s.toString());
                updateSelectionControls();
            }
            @Override public void afterTextChanged(Editable s) {}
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
        setupTracks(body);
        long id = openedPlaylist;
        load(() -> store.playlistTracks(id), result -> {
            if (revision == request) bindTracks(result, "Seleziona i brani dalla libreria per riempire la playlist.");
        });
    }

    private void showPlaylists(LinearLayout body, int request) {
        ListView list = new ListView(this);
        list.setDivider(null);
        body.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView placeholder = text("Caricamento…", 16, MUTED, false);
        pad(placeholder, 10, 18, 10, 12);
        body.addView(placeholder, full());
        list.setEmptyView(placeholder);
        load(store::playlists, playlists -> {
            if (revision != request) return;
            placeholder.setText(R.string.playlists_empty);
            list.setAdapter(new BaseAdapter() {
                @Override public int getCount() { return playlists.size(); }
                @Override public Object getItem(int position) { return playlists.get(position); }
                @Override public long getItemId(int position) { return playlists.get(position).id(); }
                @Override public View getView(int position, View recycled, ViewGroup parent) {
                    MusicStore.Playlist item = playlists.get(position);
                    TrackRow cell = recycled instanceof TrackRow row ? row : new TrackRow();
                    cell.bind("♫", item.name(), item.trackCount() + " brani", "›");
                    return cell;
                }
            });
            list.setOnItemClickListener((parent, view, position, id) -> {
                MusicStore.Playlist item = playlists.get(position);
                openedPlaylist = item.id();
                playlistName = item.name();
                showScreen();
            });
        });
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
        if (result != RESULT_OK || data == null) return;
        if (request == IMPORT_LYRICS) {
            String uri = lyricsImportTrack;
            lyricsImportTrack = null;
            if (uri == null || data.getData() == null) return;
            load(() -> {
                store.saveLyrics(uri, importer.readLyrics(data.getData()));
                return uri;
            }, saved -> showLyrics(saved));
        } else if (request == IMPORT_FILES || request == IMPORT_FOLDER) {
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
        LinearLayout mini = row();
        mini.setGravity(Gravity.CENTER_VERTICAL);
        mini.setBackground(round(PANEL, 16));
        pad(mini, 14, 5, 6, 5);
        LinearLayout meta = column();
        meta.setOnClickListener(v -> navigate(Screen.PLAYER));
        meta.setFocusable(true);
        title = singleLine(text("Nessun brano", 16, INK, true));
        subtitle = singleLine(text("Apri il lettore", 13, MUTED, false));
        meta.addView(title);
        meta.addView(subtitle);
        mini.addView(meta, weight());
        play = button("Play", true, this::togglePlay);
        mini.addView(play);
        LinearLayout.LayoutParams layout = full();
        layout.setMargins(dp(10), dp(3), dp(10), dp(5));
        root.addView(mini, layout);
    }

    private void showPlayer(LinearLayout body, boolean workout) {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        body.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        LinearLayout column = column();
        pad(column, 0, 3, 0, 12);
        scroll.addView(column, new ScrollView.LayoutParams(-1, -2));

        LinearLayout hero = column();
        pad(hero, 16, 15, 16, 12);
        hero.setBackground(round(PANEL, 20));
        title = text("Nessun brano", workout ? 27 : 24, INK, true);
        title.setMaxLines(2);
        title.setEllipsize(TextUtils.TruncateAt.END);
        subtitle = singleLine(text("Scegli un brano dalla libreria", 15, MUTED, false));
        hero.addView(title, full());
        hero.addView(subtitle, full());
        seek = new SeekBar(this);
        seek.setMax(1000);
        seek.setContentDescription("Posizione nel brano");
        seek.setProgressTintList(ColorStateList.valueOf(ACCENT));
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
        hero.addView(seek, new LinearLayout.LayoutParams(-1, dp(39)));
        clock = text("0:00 / 0:00", 13, MUTED, false);
        hero.addView(clock, full());
        LinearLayout transport = row();
        transport.addView(button("‹ Indietro", false, () -> {
            if (connected()) controller.seekToPrevious();
        }), spacedWeight());
        play = button("Riproduci", true, this::togglePlay);
        transport.addView(play, spacedWeight());
        transport.addView(button("Avanti ›", false, () -> {
            if (connected()) controller.seekToNext();
        }), spacedWeight());
        hero.addView(transport, full());
        column.addView(hero, full());

        if (workout) {
            column.addView(label("Allenati con la tua musica"), full());
            column.addView(button("Brani consigliati", true, this::recommendWorkout), full());
            column.addView(button("Imposta timer", false, this::chooseTimer), full());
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
        }

        protection = text("", 15, MUTED, false);
        pad(protection, 14, 12, 14, 12);
        protection.setBackground(round(PANEL, 14));
        LinearLayout.LayoutParams safetyLayout = full();
        safetyLayout.topMargin = dp(10);
        column.addView(protection, safetyLayout);
        column.addView(button("Protezione udito", false, this::showHearingDetails), full());
    }

    private void updateClock(long position, long duration) {
        if (clock != null) clock.setText(getString(R.string.playback_clock, time(position), time(duration)));
    }

    private long duration() {
        if (controller == null) return 0L;
        long duration = controller.getDuration();
        return duration == C.TIME_UNSET ? 0L : Math.max(0L, duration);
    }

    private void refreshPlayer() {
        if (controller == null || title == null) return;
        MediaItem current = controller.getCurrentMediaItem();
        MediaMetadata metadata = current == null ? MediaMetadata.EMPTY : current.mediaMetadata;
        letText(title, metadata.title == null ? "Nessun brano" : metadata.title);
        letText(subtitle, metadata.artist == null ? "Scegli un brano dalla libreria" : metadata.artist);
        if (play != null) {
            boolean shortLabel = screen == Screen.LIBRARY || screen == Screen.PLAYLISTS;
            letText(play, controller.getPlayWhenReady() ? "Pausa" : shortLabel ? "Play" : "Riproduci");
            play.setEnabled(current != null);
        }
        if (seek != null && !dragging) {
            long duration = duration();
            long position = controller.getCurrentPosition();
            seek.setEnabled(duration > 0);
            seek.setProgress(duration == 0 ? 0 : (int) Math.min(1000, position * 1000 / duration));
            updateClock(position, duration);
        }
        if (repeat != null) letText(repeat, switch (controller.getRepeatMode()) {
            case Player.REPEAT_MODE_ONE -> "Ripeti · 1";
            case Player.REPEAT_MODE_ALL -> "Ripeti · tutti";
            case Player.REPEAT_MODE_OFF -> "Ripeti · off";
            default -> "Ripeti · off";
        });
        if (shuffle != null) letText(shuffle, controller.getShuffleModeEnabled() ? "Casuale · on" : "Casuale · off");
        if (favorite != null) syncFavorite(currentUri());
        updateLyrics();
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
        letText(protection, header + "\nUscita · " + audioOutput()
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
                .setMessage("Il limite Android si adatta all'uscita audio. Usa al massimo metà dei livelli "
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
        load(() -> MusicImport.parseLyrics(store.lyrics(uri)), lyrics -> {
            ScrollView scroll = new ScrollView(this);
            TextView detail = text(lyrics.plainText().trim().isEmpty()
                    ? "Importa un file .lrc sincronizzato o un file .txt per questo brano."
                    : lyrics.plainText(), 17, INK, false);
            detail.setLineSpacing(dp(7), 1f);
            pad(detail, 22, 8, 22, 12);
            scroll.addView(detail);
            AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Testo del brano").setView(scroll)
                    .setNegativeButton("Chiudi", null)
                    .setNeutralButton("Importa testo", (d, which) -> {
                        lyricsImportTrack = uri;
                        launchPicker(MusicImport.lyricsIntent(), IMPORT_LYRICS);
                    }).create();
            if (!lyrics.lines().isEmpty()) {
                lyricsTrack = uri;
                lyricLines = lyrics.lines();
                syncedLyrics = detail;
                lyricsScroll = scroll;
                lastLyricLine = -2;
                dialog.setOnDismissListener(ignored -> {
                    syncedLyrics = null;
                    lyricsScroll = null;
                    lyricLines = Collections.emptyList();
                    lyricsTrack = null;
                });
                updateLyrics();
            }
            dialog.show();
        });
    }

    private void updateLyrics() {
        if (syncedLyrics == null || !lyricsTrack.equals(currentUri())) return;
        long position = controller.getCurrentPosition();
        int current = -1;
        int low = 0;
        int high = lyricLines.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            if (lyricLines.get(middle).timeMs() <= position) {
                current = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        if (current == lastLyricLine) return;
        lastLyricLine = current;
        android.text.SpannableStringBuilder lyrics = new android.text.SpannableStringBuilder();
        int activeOffset = 0;
        for (int i = 0; i < lyricLines.size(); i++) {
            int start = lyrics.length();
            lyrics.append(lyricLines.get(i).text()).append('\n');
            if (i == current) {
                activeOffset = start;
                lyrics.setSpan(new android.text.style.ForegroundColorSpan(ACCENT), start,
                        lyrics.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        syncedLyrics.setText(lyrics);
        int offset = activeOffset;
        syncedLyrics.post(() -> {
            if (syncedLyrics != null && lyricsScroll != null && syncedLyrics.getLayout() != null) {
                android.text.Layout layout = syncedLyrics.getLayout();
                lyricsScroll.smoothScrollTo(0, Math.max(0, layout.getLineTop(layout.getLineForOffset(offset)) - dp(65)));
            }
        });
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
            String mark = selecting ? selected.contains(track.uri()) ? "✓" : "○" : "♪";
            cell.bind(mark, track.title(), artist, hint);
            return cell;
        }
    }

    private final class TrackRow extends LinearLayout {
        private final TextView badge;
        private final TextView primary;
        private final TextView secondary;
        private final TextView detail;

        TrackRow() {
            super(MainActivity.this);
            setGravity(Gravity.CENTER_VERTICAL);
            setMinimumHeight(dp(64));
            pad(this, 5, 5, 9, 5);
            badge = text("", 21, ACCENT, true);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(round(PANEL, 11));
            addView(badge, new LinearLayout.LayoutParams(dp(42), dp(42)));
            LinearLayout copy = column();
            pad(copy, 12, 0, 8, 0);
            primary = singleLine(text("", 16, INK, true));
            secondary = singleLine(text("", 13, MUTED, false));
            copy.addView(primary, full());
            copy.addView(secondary, full());
            addView(copy, weight());
            detail = text("", 13, MUTED, false);
            addView(detail);
        }

        void bind(String mark, String title, String subtitle, String duration) {
            badge.setText(mark);
            primary.setText(title);
            secondary.setText(subtitle);
            detail.setText(duration);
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
        result.setBackground(new android.graphics.drawable.RippleDrawable(
                ColorStateList.valueOf(primary ? 0x30000000 : 0x3affffff),
                round(primary ? ACCENT : BUTTON, 12), round(Color.WHITE, 12)));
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
