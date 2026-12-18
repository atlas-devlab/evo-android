// SPDX-License-Identifier: AGPL-3.0-only
package io.github.atlasdevlab.evomusica;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;

final class LyricsPanel {
    private static final long OFFSET_STEP_MS = 500;
    private static final long OFFSET_LIMIT_MS = Long.MAX_VALUE - OFFSET_STEP_MS;
    private static final int FIELD = 0xff202b3c;
    private static final int INK = 0xfff3f7fc;
    private static final int MUTED = 0xff9caabe;
    private static final int ACCENT = 0xffaaffcc;
    private static final int ACTIVE = 0xff203a36;

    private final Activity host;
    private final SharedPreferences preferences;
    private final String offsetKey;
    private final List<MusicImport.LyricLine> timed;
    private final List<Line> lines = new ArrayList<>();
    private final Runnable importLyrics;
    private final LongConsumer seek;

    private AlertDialog dialog;
    private ListView list;
    private TextView offsetStatus;
    private Button resetOffset;
    private LyricsAdapter adapter;
    private long offsetMs;
    private long positionMs = -1;
    private int activeLine = -1;
    private boolean follow = true;

    LyricsPanel(Activity host, String trackUri, MusicImport.Lyrics lyrics, Runnable importLyrics, LongConsumer seek) {
        this.host = host;
        this.importLyrics = importLyrics;
        this.seek = seek;
        this.preferences = host.getSharedPreferences("lyrics_timing", Context.MODE_PRIVATE);
        this.offsetKey = offsetKey(trackUri);
        this.offsetMs = clampOffset(preferences.getLong(offsetKey, 0));
        this.timed = lyrics.lines();

        if (!timed.isEmpty()) {
            for (int i = 0; i < timed.size(); i++) {
                lines.add(new Line(i, timed.get(i).text()));
            }
        } else if (!lyrics.plainText().trim().isEmpty()) {
            String[] verses = lyrics.plainText().split("\n", -1);
            for (int i = 0; i < verses.length; i++) {
                lines.add(new Line(i, verses[i]));
            }
        }
    }

    void show() {
        if (isShowing() || host.isFinishing() || host.isDestroyed()) {
            return;
        }

        LinearLayout content = new LinearLayout(host);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setFocusableInTouchMode(true);
        content.setPadding(dp(18), 0, dp(18), 0);

        if (lines.isEmpty()) {
            TextView guidance = text("Importa un file TXT o LRC per questo brano.", 16, MUTED);
            guidance.setPadding(0, dp(12), 0, dp(12));
            content.addView(guidance);
        } else {
            EditText search = searchField();
            content.addView(search);
            if (!timed.isEmpty()) addTimingControls(content);
            addLyricsList(content);
            search.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence value, int start, int count, int after) { }

                @Override public void onTextChanged(CharSequence value, int start, int before, int count) {
                    if (adapter != null) {
                        adapter.filter(value.toString());
                        if (adapter.query.isEmpty()) scrollToActive(false);
                        else list.setSelection(0);
                    }
                }

                @Override public void afterTextChanged(Editable value) { }
            });
        }

        AlertDialog shown = new AlertDialog.Builder(host)
                .setTitle("Testo del brano")
                .setView(content)
                .setNegativeButton("Chiudi", null)
                .setNeutralButton("Importa testo", (clicked, action) -> {
                    dismiss();
                    importLyrics.run();
                })
                .create();
        dialog = shown;
        shown.setOnDismissListener(closed -> clearViews(shown));
        Window window = shown.getWindow();
        if (window != null) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        content.requestFocus();
        shown.show();
        scrollToActive(false);
    }

    boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }

    void dismiss() {
        if (dialog != null) {
            AlertDialog current = dialog;
            clearViews(current);
            current.dismiss();
        }
    }

    void updatePosition(long ms) {
        positionMs = ms;
        int next = LyricTimeline.activeLine(timed, positionMs, offsetMs);
        if (next != activeLine) {
            activeLine = next;
            if (adapter != null) adapter.notifyDataSetChanged();
            scrollToActive(true);
        }
    }

    private EditText searchField() {
        EditText search = new EditText(host);
        search.setHint("Cerca nel testo");
        search.setSingleLine(true);
        search.setTextColor(INK);
        search.setHintTextColor(MUTED);
        search.setInputType(InputType.TYPE_CLASS_TEXT);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);
        search.setTextSize(15);
        search.setMinHeight(dp(48));
        search.setPadding(dp(12), 0, dp(12), 0);
        search.setBackground(round(FIELD));
        return search;
    }

    private void addTimingControls(LinearLayout content) {
        LinearLayout summary = row();
        Switch followControl = new Switch(host);
        followControl.setText("Segui");
        followControl.setTextColor(INK);
        followControl.setMinHeight(dp(48));
        followControl.setSwitchPadding(dp(8));
        followControl.setChecked(follow);
        followControl.setOnCheckedChangeListener((control, enabled) -> {
            follow = enabled;
            if (enabled) scrollToActive(false);
        });
        summary.addView(followControl);
        offsetStatus = text("", 13, MUTED);
        offsetStatus.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        offsetStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        summary.addView(offsetStatus, new LinearLayout.LayoutParams(0, -2, 1));
        content.addView(summary);

        LinearLayout offsets = row();
        addOffsetButton(offsets, "−0,5 s", "Anticipa il testo di mezzo secondo", () -> setOffset(offsetMs - OFFSET_STEP_MS));
        resetOffset = addOffsetButton(offsets, "Azzera", "Azzera lo scostamento del testo", () -> setOffset(0));
        addOffsetButton(offsets, "+0,5 s", "Ritarda il testo di mezzo secondo", () -> setOffset(offsetMs + OFFSET_STEP_MS));
        content.addView(offsets);
        renderOffset();
    }

    private Button addOffsetButton(LinearLayout row, String label, String description, Runnable action) {
        Button button = new Button(host);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(13);
        button.setContentDescription(description);
        button.setMinHeight(dp(48));
        button.setMinimumHeight(dp(48));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(2), 0, dp(2), 0);
        button.setOnClickListener(v -> action.run());
        row.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
        return button;
    }

    private void addLyricsList(LinearLayout content) {
        int screenHeight = host.getResources().getConfiguration().screenHeightDp;
        int height = dp(Math.min(330, Math.max(110, screenHeight / 2)));
        FrameLayout results = new FrameLayout(host) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                int available = MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED
                        ? height : Math.min(height, MeasureSpec.getSize(heightSpec));
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.EXACTLY));
            }
        };
        TextView empty = text("Nessun risultato", 16, MUTED);
        empty.setGravity(Gravity.CENTER);
        empty.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        list = new ListView(host);
        list.setDivider(null);
        list.setPadding(0, dp(5), 0, dp(3));
        list.setClipToPadding(false);
        results.addView(list, new FrameLayout.LayoutParams(-1, -1));
        results.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        adapter = new LyricsAdapter();
        list.setEmptyView(empty);
        list.setAdapter(adapter);
        if (!timed.isEmpty()) {
            list.setOnItemClickListener((parent, child, index, id) -> {
                Line line = adapter.getItem(index);
                long timestamp = LyricTimeline.effectiveTime(timed.get(line.index()).timeMs(), offsetMs);
                seek.accept(timestamp);
                updatePosition(timestamp);
            });
        }
        content.addView(results, new LinearLayout.LayoutParams(-1, -2));
    }

    private void setOffset(long value) {
        if (!isShowing()) return;
        offsetMs = clampOffset(value);
        SharedPreferences.Editor change = preferences.edit();
        if (offsetMs == 0) {
            change.remove(offsetKey);
        } else {
            change.putLong(offsetKey, offsetMs);
        }
        change.apply();
        renderOffset();
        activeLine = LyricTimeline.activeLine(timed, positionMs, offsetMs);
        adapter.notifyDataSetChanged();
        scrollToActive(false);
    }

    private void renderOffset() {
        String delta = offsetMs == 0 ? "0,0 s" : String.format(Locale.ITALY, "%+.1f s", offsetMs / 1000d);
        offsetStatus.setText("Offset " + delta);
        resetOffset.setEnabled(offsetMs != 0);
    }

    private void scrollToActive(boolean animate) {
        ListView target = list;
        if (target == null || !follow || activeLine < 0 || !adapter.query.isEmpty()) {
            return;
        }
        int targetLine = activeLine;
        target.post(() -> {
            if (list != target || !isShowing() || !follow || targetLine != activeLine || !adapter.query.isEmpty()) {
                return;
            }
            int inset = target.getHeight() / 4;
            if (animate) {
                target.smoothScrollToPositionFromTop(targetLine, inset, 180);
            } else {
                target.setSelectionFromTop(targetLine, inset);
            }
        });
    }

    private void clearViews(AlertDialog owner) {
        if (dialog == owner) {
            dialog = null;
            list = null;
            adapter = null;
            offsetStatus = null;
            resetOffset = null;
        }
    }

    private final class LyricsAdapter extends BaseAdapter {
        private List<Line> shown = lines;
        private String query = "";

        void filter(String search) {
            String key = LyricTimeline.searchKey(search);
            if (query.equals(key)) return;
            query = key;
            if (key.isEmpty()) {
                shown = lines;
            } else {
                List<Line> matches = new ArrayList<>();
                for (Line line : lines) {
                    if (line.searchKey().contains(key)) matches.add(line);
                }
                shown = matches;
            }
            notifyDataSetChanged();
        }

        @Override public int getCount() { return shown.size(); }
        @Override public Line getItem(int index) { return shown.get(index); }
        @Override public long getItemId(int index) { return getItem(index).index(); }
        @Override public boolean hasStableIds() { return true; }

        @Override public View getView(int index, View recycled, ViewGroup parent) {
            Line line = getItem(index);
            LyricRow row = recycled instanceof LyricRow existing ? existing : new LyricRow();
            row.bind(line);
            return row;
        }
    }

    private final class LyricRow extends LinearLayout {
        private final TextView timestamp;
        private final TextView verse;
        private final GradientDrawable highlight = round(ACTIVE);

        LyricRow() {
            super(host);
            setGravity(Gravity.TOP);
            setPadding(dp(8), dp(8), dp(8), dp(8));
            timestamp = text("", 12, MUTED);
            timestamp.setTypeface(Typeface.MONOSPACE);
            timestamp.setPadding(0, dp(3), dp(9), 0);
            timestamp.setMinWidth(dp(53));
            timestamp.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(timestamp, new LinearLayout.LayoutParams(-2, -2));
            verse = text("", 17, INK);
            verse.setLineSpacing(dp(2), 1f);
            addView(verse, new LinearLayout.LayoutParams(0, -2, 1));
            if (!timed.isEmpty()) setMinimumHeight(dp(48));
        }

        void bind(Line line) {
            boolean synced = !timed.isEmpty();
            boolean active = synced && line.index() == activeLine;
            timestamp.setVisibility(synced ? View.VISIBLE : View.GONE);
            if (synced) {
                String label = time(LyricTimeline.effectiveTime(timed.get(line.index()).timeMs(), offsetMs));
                timestamp.setText(label);
                timestamp.setTextColor(active ? ACCENT : MUTED);
                verse.setContentDescription("Vai a " + label + " " + line.text());
            } else {
                verse.setContentDescription(null);
            }
            verse.setText(line.text());
            verse.setTextColor(active ? ACCENT : INK);
            verse.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            setSelected(active);
            setBackground(active ? highlight : null);
        }
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return row;
    }

    private TextView text(String value, int size, int color) {
        TextView text = new TextView(host);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        return text;
    }

    private GradientDrawable round(int fill) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(10));
        return background;
    }

    private int dp(int value) {
        return Math.round(value * host.getResources().getDisplayMetrics().density);
    }

    private static String time(long millis) {
        long seconds = millis / 1000;
        return String.format(Locale.ITALY, "%d:%02d,%d", seconds / 60, seconds % 60, millis % 1000 / 100);
    }

    private static long clampOffset(long offset) {
        return Math.max(-OFFSET_LIMIT_MS, Math.min(OFFSET_LIMIT_MS, offset));
    }

    private static String offsetKey(String trackUri) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(trackUri.getBytes(StandardCharsets.UTF_8));
            return android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new AssertionError(unavailable);
        }
    }

    private record Line(int index, String text, String searchKey) {
        Line(int index, String text) { this(index, text, LyricTimeline.searchKey(text)); }
    }
}
