package io.github.hhaouala.videosegmenter;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private static final int OPEN_VIDEO = 1;
    private static final int MAX_SEGMENTS = 32;
    private static final int BACKGROUND = 0xff0f141b;
    private static final int PANEL = 0xff161d27;
    private static final int LINE = 0xff2c3849;
    private static final int ACTION = 0xff263141;
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;
    private static final int AMBER = 0xffffb84f;
    private static final int[] COLORS = {0xff2dd4bf, 0xffa78bfa, 0xfffb7185, 0xff60a5fa, 0xffa3e635, 0xfff8ae6d};
    private static final Pattern TIME = Pattern.compile("^([0-9]+):([0-5][0-9]):([0-5][0-9])[.,]([0-9]{3})$");

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ArrayList<Clip> clips = new ArrayList<>();
    private VideoEngine engine;
    private VideoEngine.Source source;
    private VideoEngine.Timeline videoIndex;
    private Clip selected;
    private int sequence;
    private long position;
    private Long stopAt;
    private boolean busy;
    private boolean binding;
    private boolean proxyAttempted;
    private boolean autoPrepared;
    private boolean autoExact;
    private LinearLayout root;
    private LinearLayout cutPage;
    private MergePanel mergePanel;
    private CompressionPanel compressionPanel;
    private final Button[] tabButtons = new Button[3];
    private LinearLayout content;
    LinearLayout rows;
    private LinearLayout inspector;
    private LinearLayout cursorControls;
    private FrameLayout monitor;
    private PreviewView preview;
    private TimelineView timeline;
    private SeekBar seekBar;
    private EditText[] fields;
    private TextView sourceName, sourceDetails, positionText, totalText, emptyPreview, cursorSegment, emptySegments, status;
    private Button open, play, readClip, add, split, export, markStart, markEnd;
    private final ArrayList<Button> jumpButtons = new ArrayList<>();
    private AlertDialog progress;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (preview.isPlaying()) {
                if (!preview.isSeeking()) {
                    long now = preview.currentTime();
                    if (stopAt != null && now >= stopAt) {
                        long end = stopAt;
                        pause();
                        seek(end);
                        return;
                    }
                    position = Math.min(now, duration());
                    paintPosition();
                }
                handler.postDelayed(this, 24);
            }
        }
    };

    private static final class Clip {
        final int id;
        long start;
        long end;
        Clip(int id, long start, long end) { this.id = id; this.start = start; this.end = end; }
        int color() { return COLORS[(id - 1) % COLORS.length]; }
        boolean draft() { return end == start; }
    }

    private record Project(VideoEngine.Source source, JSONArray clips, int selected, long position, boolean autoPrepared, boolean autoExact) {}
    private record Result(Uri uri, String name, long duration) {}
    interface Job<T> { T run() throws Exception; }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        engine = new VideoEngine(getApplicationInfo().nativeLibraryDir);
        buildScreen();
        update();
        if (CompressionService.OPEN_COMPRESSION.equals(getIntent().getAction())) showTab(2, tabButtons);
        restore();
    }

    private void buildScreen() {
        root = column();
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            android.graphics.Insets keyboard = insets.getInsets(WindowInsets.Type.ime());
            root.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, keyboard.bottom));
            return insets;
        });

        LinearLayout header = row();
        header.setPadding(dp(16), dp(6), dp(16), dp(6));
        TextView title = label("Video Segmenter", 20, TEXT, false);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        header.addView(title, weight());
        open = button("Ouvrir", false, this::chooseVideo);
        open.setContentDescription("Ouvrir une vidéo");
        header.addView(open);
        LinearLayout tabs = row();
        tabButtons[0] = button("Découper", true, () -> showTab(0, tabButtons));
        tabButtons[1] = button("Fusionner", false, () -> showTab(1, tabButtons));
        tabButtons[2] = button("Compresser", false, () -> showTab(2, tabButtons));
        tabButtons[0].setSelected(true);
        for (Button tab : tabButtons) tabs.addView(tab, weight());
        tabs.setPadding(dp(12), dp(6), dp(12), dp(2));
        root.addView(tabs, full());
        cutPage = column();
        root.addView(cutPage, new LinearLayout.LayoutParams(-1, 0, 1));
        cutPage.addView(header, full());

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        content = column();
        content.setPadding(dp(12), dp(6), dp(12), dp(12));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));
        cutPage.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout player = panel();
        LinearLayout fileInfo = column();
        sourceName = label("Aperçu", 14, TEXT, false);
        sourceName.setMaxLines(1);
        sourceName.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sourceDetails = label("", 11, MUTED, true);
        fileInfo.addView(sourceName);
        fileInfo.addView(sourceDetails);
        player.addView(fileInfo, full());
        monitor = new FrameLayout(this);
        preview = new PreviewView(this);
        preview.setContentDescription("Aperçu vidéo");
        preview.setListener(new PreviewView.Listener() {
            @Override public void ready() { emptyPreview.setVisibility(View.GONE); updateControls(); }
            @Override public void failed() { fallbackPreview(); }
            @Override public void ended() {
                if (stopAt != null) {
                    long end = stopAt;
                    pause();
                    seek(end);
                } else {
                    position = duration();
                    pause();
                    paintPosition();
                }
            }
        });
        monitor.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        emptyPreview = label("Ouvrir une vidéo", 15, AMBER, false);
        emptyPreview.setGravity(Gravity.CENTER);
        emptyPreview.setOnClickListener(v -> chooseVideo());
        monitor.addView(emptyPreview, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout.LayoutParams monitorParams = new LinearLayout.LayoutParams(-1, dp(200));
        monitorParams.topMargin = dp(8);
        player.addView(monitor, monitorParams);
        seekBar = new SeekBar(this);
        seekBar.setContentDescription("Parcourir la vidéo");
        seekBar.setPadding(dp(3), 0, dp(3), 0);
        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onStartTrackingTouch(SeekBar bar) { pause(); }
            @Override public void onStopTrackingTouch(SeekBar bar) { save(); }
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                if (fromUser && duration() > 0) seek(Math.round(value * (double) duration() / bar.getMax()));
            }
        });
        seekBar.setMax(100000);
        player.addView(seekBar, new LinearLayout.LayoutParams(-1, dp(27)));
        LinearLayout transport = row();
        positionText = label("", 12, AMBER, true);
        transport.addView(positionText, weight());
        Button back = button("−1 s", false, () -> jump(-1000));
        back.setContentDescription("Reculer d’une seconde");
        play = button("▶", false, this::togglePlayback);
        Button ahead = button("+1 s", false, () -> jump(1000));
        ahead.setContentDescription("Avancer d’une seconde");
        transport.addView(back);
        transport.addView(play);
        transport.addView(ahead);
        player.addView(transport);
        jumpButtons.add(back);
        jumpButtons.add(ahead);

        LinearLayout jumps = row();
        addJump(jumps, "−1 min", "Reculer d’une minute", -60_000);
        addJump(jumps, "−10 s", "Reculer de 10 secondes", -10_000);
        addJump(jumps, "−5 s", "Reculer de 5 secondes", -5_000);
        addJump(jumps, "+5 s", "Avancer de 5 secondes", 5_000);
        addJump(jumps, "+10 s", "Avancer de 10 secondes", 10_000);
        addJump(jumps, "+1 min", "Avancer d’une minute", 60_000);
        player.addView(jumps, full());

        cursorControls = column();
        cursorSegment = label("", 14, TEXT, false);
        cursorControls.addView(cursorSegment, full());
        LinearLayout marks = row();
        markStart = button("Définir le début", false, () -> markAtCursor(true));
        markEnd = button("Définir la fin", false, () -> markAtCursor(false));
        marks.addView(markStart, weight());
        marks.addView(markEnd, weight());
        cursorControls.addView(marks, full());
        player.addView(cursorControls, full());
        addPanel(player);

        LinearLayout track = panel();
        LinearLayout trackHeader = row();
        trackHeader.addView(label("Timeline", 16, TEXT, false), weight());
        add = button("+ Ajouter", false, this::addAtCursor);
        add.setContentDescription("Ajouter un segment au curseur");
        split = button("Découper en 29 s", false, this::confirmAutoSplit);
        LinearLayout.LayoutParams splitLayout = new LinearLayout.LayoutParams(-2, -2);
        splitLayout.setMarginEnd(dp(6));
        trackHeader.addView(split, splitLayout);
        trackHeader.addView(add);
        track.addView(trackHeader);
        timeline = new TimelineView(this);
        timeline.setListener(new TimelineView.Listener() {
            @Override public void seek(long value) { if (!busy) { pause(); MainActivity.this.seek(value); } }
            @Override public void select(int id) { if (!busy) selectClip(id); }
            @Override public void adjust(boolean start, long at) { if (!busy) changeBound(start ? 0 : 1, at, null, false); }
            @Override public void create(long start, long end) { if (!busy) addClip(start, end); }
            @Override public void released() { save(); rebuildRows(); }
        });
        track.addView(timeline, full());
        track.addView(label("Glissez pour créer un segment ou ajuster ses poignées.", 11, MUTED, false));
        addPanel(track);

        inspector = panel();
        LinearLayout detailHeader = row();
        detailHeader.addView(label("Bornes du segment", 16, TEXT, false), weight());
        readClip = button("▶ Lire le segment", false, this::readSelection);
        detailHeader.addView(readClip);
        inspector.addView(detailHeader);
        fields = new EditText[3];
        for (int i = 0; i < fields.length; i++) inspector.addView(boundRow(i));
        addPanel(inspector);

        LinearLayout list = panel();
        list.addView(label("Segments", 16, TEXT, false));
        emptySegments = label("Ajoutez un segment pour commencer.", 13, MUTED, false);
        list.addView(emptySegments);
        rows = column();
        list.addView(rows, full());
        addPanel(list);

        status = label("", 12, MUTED, false);
        content.addView(status, full());
        LinearLayout footer = row();
        footer.setBackgroundColor(PANEL);
        footer.setPadding(dp(16), dp(7), dp(16), dp(7));
        LinearLayout durationBox = column();
        durationBox.addView(label("Durée de sortie", 12, MUTED, false));
        totalText = label(format(0), 16, AMBER, true);
        durationBox.addView(totalText);
        footer.addView(durationBox, weight());
        export = button("Exporter", true, this::chooseMode);
        footer.addView(export);
        cutPage.addView(footer, full());
        mergePanel = new MergePanel(this, engine);
        mergePanel.setVisibility(View.GONE);
        root.addView(mergePanel, new LinearLayout.LayoutParams(-1, 0, 1));
        compressionPanel = new CompressionPanel(this, engine);
        compressionPanel.setVisibility(View.GONE);
        root.addView(compressionPanel, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
        sizePreview();
    }

    private LinearLayout boundRow(int bound) {
        String[] names = {"Début", "Fin", "Durée"};
        LinearLayout line = row();
        TextView caption = label(names[bound], 13, MUTED, false);
        line.addView(caption, weight());
        Button minus = button("−", false, () -> adjust(bound, -1));
        minus.setContentDescription(names[bound] + " − 1 ms");
        line.addView(minus);
        EditText field = new EditText(this);
        fields[bound] = field;
        field.setId(View.generateViewId());
        caption.setLabelFor(field.getId());
        field.setSingleLine();
        field.setSelectAllOnFocus(true);
        field.setTextSize(15);
        field.setGravity(Gravity.CENTER);
        field.setTypeface(Typeface.MONOSPACE);
        field.setTextColor(TEXT);
        field.setHintTextColor(MUTED);
        field.setContentDescription(names[bound] + " (HH:MM:SS.mmm)");
        field.setHint(bound == 0 ? "00:00:00.000" : "À définir");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE);
        field.setBackground(background(BACKGROUND, LINE, 7));
        field.setPadding(dp(4), 0, dp(4), 0);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(145), dp(42));
        params.setMargins(dp(4), 0, dp(4), 0);
        line.addView(field, params);
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (binding || selected == null || busy) return;
                Long parsed = parseTime(s.toString());
                if (parsed == null) return;
                long requested = bound == 2 ? selected.start + parsed : parsed;
                boolean valid = bound == 0
                        ? requested < (selected.draft() ? duration() : selected.end)
                        : requested > selected.start && requested <= duration();
                if (valid) changeBound(bound == 0 ? 0 : 1, requested, field, true);
            }
        });
        field.setOnFocusChangeListener((view, focused) -> { if (!focused) bindFields(null); });
        field.setOnEditorActionListener((view, action, event) -> {
            if (action == EditorInfo.IME_ACTION_DONE || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(field.getWindowToken(), 0);
                field.clearFocus();
                return true;
            }
            return false;
        });
        Button plus = button("+", false, () -> adjust(bound, 1));
        plus.setContentDescription(names[bound] + " + 1 ms");
        line.addView(plus);
        return line;
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (CompressionService.OPEN_COMPRESSION.equals(intent.getAction())) showTab(2, tabButtons);
    }

    private void showTab(int page, Button[] tabs) {
        if (busy) return;
        pause();
        mergePanel.pause();
        compressionPanel.pause();
        cutPage.setVisibility(page == 0 ? View.VISIBLE : View.GONE);
        mergePanel.setVisibility(page == 1 ? View.VISIBLE : View.GONE);
        compressionPanel.setVisibility(page == 2 ? View.VISIBLE : View.GONE);
        for (int i = 0; i < tabs.length; i++) {
            boolean active = i == page;
            tabs[i].setSelected(active);
            tabs[i].setTextColor(active ? 0xff211608 : TEXT);
            tabs[i].setBackground(background(active ? AMBER : ACTION, LINE, 7));
        }
    }

    private void chooseVideo() {
        if (busy) return;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "video/*", "application/octet-stream", "application/x-matroska"
        });
        startActivityForResult(intent, OPEN_VIDEO);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CompressionPanel.PICK_VIDEO) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) compressionPanel.selection(data.getData());
            return;
        }
        if (requestCode == MergePanel.PICK_VIDEOS) {
            if (resultCode == RESULT_OK && data != null) mergePanel.selection(data);
            return;
        }
        if (requestCode != OPEN_VIDEO || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        pause();
        Uri uri = data.getData();
        startJob("Ouverture de la vidéo…", () -> importSource(uri, new File(getFilesDir(), "projects")), imported -> {
            VideoEngine.Source old = source;
            preview.close();
            source = imported;
            videoIndex = null;
            autoPrepared = autoExact = false;
            clips.clear();
            sequence = 0;
            selected = null;
            position = 0;
            openPreview();
            save();
            if (old != null) worker.execute(() -> deleteTree(old.file().getParentFile()));
            update();
        });
    }

    VideoEngine.Source importSource(Uri uri, File storage) throws Exception {
        return importSource(uri, storage, engine);
    }

    VideoEngine.Source importSource(Uri uri, File storage, VideoEngine importer) throws Exception {
        String name = null;
        try (Cursor metadata = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (metadata != null && metadata.moveToFirst()) name = metadata.getString(0);
        }
        if (name == null || name.isBlank()) throw new IOException("Le nom de la vidéo est indisponible.");
        name = name.replace('/', '_').replace('\\', '_');
        String extension = VideoEngine.extension(name);
        File folder = new File(storage, UUID.randomUUID().toString());
        if (!folder.mkdirs()) throw new IOException("Impossible de préparer le stockage de ce projet.");
        File file = new File(folder, "source" + extension);
        try {
            try (InputStream input = getContentResolver().openInputStream(uri)) {
                if (input == null) throw new IOException("Impossible de lire la vidéo.");
                try (OutputStream output = Files.newOutputStream(file.toPath())) {
                    transfer(input, output, importer);
                }
            }
            return importer.probe(file, name);
        } catch (Exception error) {
            deleteTree(folder);
            throw error;
        }
    }

    private void openPreview() {
        File proxy = new File(source.file().getParentFile(), "apercu.mp4");
        proxyAttempted = proxy.isFile();
        emptyPreview.setText("Chargement de l’aperçu…");
        emptyPreview.setVisibility(View.VISIBLE);
        preview.open(proxyAttempted ? proxy : source.file(), position);
    }

    private void fallbackPreview() {
        if (source == null || isDestroyed()) return;
        if (busy) {
            handler.postDelayed(this::fallbackPreview, 350);
            return;
        }
        if (proxyAttempted) {
            emptyPreview.setText("Aperçu indisponible");
            emptyPreview.setVisibility(View.VISIBLE);
            updateControls();
            return;
        }
        proxyAttempted = true;
        VideoEngine.Source original = source;
        startJob("Préparation d’un aperçu compatible…", () -> {
            File proxy = new File(original.file().getParentFile(), "apercu.mp4");
            try {
                engine.preview(original, proxy);
                return proxy;
            } catch (Exception error) {
                Files.deleteIfExists(proxy.toPath());
                throw error;
            }
        }, proxy -> preview.open(proxy, position));
    }

    private android.widget.RadioGroup choices(String[] options, int chosen, java.util.function.IntConsumer onChange) {
        android.widget.RadioGroup group = new android.widget.RadioGroup(this);
        for (int i = 0; i < options.length; i++) {
            android.widget.RadioButton item = new android.widget.RadioButton(this);
            item.setId(View.generateViewId());
            item.setText(options[i]);
            final int choice = i;
            item.setOnClickListener(v -> onChange.accept(choice));
            group.addView(item);
            if (i == chosen) group.check(item.getId());
        }
        return group;
    }

    private String modeDescription(boolean exact) {
        if (!exact) return "L’export sans réencodage conserve la vidéo et l’audio. Les bornes suivent les images clés.";
        return "Vidéo réencodée sans perte de pixels. Les codecs et l’extension restent identiques."
                + (source.hasAac() ? " L’audio AAC est réencodé." : "");
    }

    private void chooseMode() {
        if (busy || source == null || clips.isEmpty()) return;
        for (Clip clip : clips) {
            if (clip.draft()) {
                selectClip(clip.id);
                Toast.makeText(this, "Définissez la fin du segment " + (clips.indexOf(clip) + 1) + " avant d’exporter.",
                        Toast.LENGTH_LONG).show();
                return;
            }
        }
        pause();
        String[] modes = source.canBeExact()
                ? new String[]{"Sans réencodage", "Précis à l’image"}
                : new String[]{"Sans réencodage"};
        boolean[] exact = {source.canBeExact() && autoExact};
        boolean[] separate = {autoPrepared};
        LinearLayout inside = column();
        inside.setPadding(dp(20), 0, dp(20), 0);
        inside.addView(choices(new String[]{"Un seul montage", "Un fichier par segment (29 s max.)"},
                separate[0] ? 1 : 0, value -> separate[0] = value == 1));
        TextView help = label(modeDescription(exact[0]), 14, TEXT, false);
        inside.addView(choices(modes, exact[0] ? 1 : 0, value -> {
            exact[0] = value == 1;
            help.setText(modeDescription(exact[0]));
        }));
        inside.addView(help, full());
        if (!source.canBeExact()) inside.addView(label("Le mode précis est indisponible pour les codecs de cette vidéo.", 12, MUTED, false));
        new AlertDialog.Builder(this).setTitle("Exporter les segments").setView(inside)
                .setNegativeButton("Annuler", null)
                .setPositiveButton("Vérifier les bornes", (dialog, which) -> planExport(exact[0], separate[0])).show();
    }

    private void planExport(boolean exact, boolean separate) {
        ArrayList<VideoEngine.Range> requested = new ArrayList<>();
        for (Clip clip : clips) requested.add(new VideoEngine.Range(clip.start, clip.end));
        startJob("Analyse des bornes…", () -> {
            if (videoIndex == null) videoIndex = engine.index(source);
            if (exact && !separate && requested.size() > MAX_SEGMENTS) {
                throw new IOException("Pour plus de 32 segments en mode précis, choisissez un fichier par segment.");
            }
            List<VideoEngine.Range> planned = VideoEngine.plan(source, videoIndex, requested, exact);
            if (separate) VideoEngine.validatePartLengths(planned);
            return planned;
        }, planned -> {
            StringBuilder details = new StringBuilder();
            if (separate) details.append(planned.size()).append(" fichiers dans Téléchargements / Video Segmenter\n\n");
            long sum = 0;
            for (int i = 0; i < planned.size(); i++) {
                VideoEngine.Range range = planned.get(i);
                sum += range.end() - range.start();
                details.append("Segment ").append(i + 1).append("  ·  ")
                        .append(format(range.start())).append(" → ").append(format(range.end())).append('\n');
                if (!range.equals(requested.get(i))) {
                    details.append("Sélection  ").append(format(requested.get(i).start()))
                            .append(" → ").append(format(requested.get(i).end())).append('\n');
                }
            }
            details.append("\nDurée prévue  ").append(format(sum));
            new AlertDialog.Builder(this).setTitle(exact ? "Coupes à l’image" : "Bornes de l’export sans réencodage")
                    .setMessage(details).setNegativeButton("Annuler", null)
                    .setPositiveButton("Exporter", (dialog, which) -> {
                        if (separate) renderParts(planned, exact);
                        else renderVideo(planned, exact);
                    }).show();
        });
    }

    private void renderParts(List<VideoEngine.Range> ranges, boolean exact) {
        VideoEngine.Source original = source;
        startJob("Export des segments…", () -> {
            File folder = Files.createTempDirectory(getCacheDir().toPath(), "parts-").toFile();
            ArrayList<Uri> saved = new ArrayList<>();
            String extension = original.extension();
            String basename = original.name().substring(0, original.name().length() - extension.length());
            int width = Math.max(3, Integer.toString(ranges.size()).length());
            String batch = SegmentExports.newBatch();
            long lastPublication = 0;
            try {
                VideoEngine.CopyParts parts = exact ? null : engine.splitForCopy(original, videoIndex, ranges, folder);
                // Android's media pickers can use newest first, independently of the filename.
                for (int i = ranges.size() - 1; i >= 0; i--) {
                    engine.checkCancelled();
                    File output = new File(folder, "output" + extension);
                    List<VideoEngine.Range> one = List.of(ranges.get(i));
                    if (exact) engine.exact(original, one, output);
                    else engine.assembleCopy(original, parts, one, folder, output);
                    engine.verifyPartLength(output, i + 1);
                    engine.verifyExport(original, output);
                    String name = String.format(Locale.ROOT, "%0" + width + "d-", i + 1) + basename + extension;
                    long remaining = 1000 - (android.os.SystemClock.elapsedRealtime() - lastPublication);
                    if (lastPublication != 0 && remaining > 0) Thread.sleep(remaining);
                    engine.checkCancelled();
                    saved.add(saveDownload(output, name, SegmentExports.ROOT + batch));
                    lastPublication = android.os.SystemClock.elapsedRealtime();
                    Files.delete(output.toPath());
                }
                return saved.size();
            } catch (Exception error) {
                for (Uri uri : saved) getContentResolver().delete(uri, null, null);
                throw error;
            } finally {
                deleteTree(folder);
            }
        }, count -> {
            String message = count + (count == 1 ? " fichier enregistré" : " fichiers enregistrés")
                    + " dans le dossier du lot, sous Téléchargements / Video Segmenter.";
            status.setText(message);
            new AlertDialog.Builder(this).setTitle("Export terminé").setMessage(message)
                    .setPositiveButton("Fermer", null).show();
        });
    }

    private void renderVideo(List<VideoEngine.Range> ranges, boolean exact) {
        VideoEngine.Source original = source;
        startJob("Assemblage des segments…", () -> {
            File folder = Files.createTempDirectory(getCacheDir().toPath(), "export-").toFile();
            File output = new File(folder, "montage" + original.extension());
            try {
                if (exact) engine.exact(original, ranges, output);
                else engine.copy(original, videoIndex, ranges, folder, output);
                VideoEngine.Source rendered = engine.verifyExport(original, output);
                String name = original.name().substring(0, original.name().length() - original.extension().length())
                        + "-montage" + original.extension();
                return new Result(saveDownload(output, name), name, rendered.duration());
            } finally {
                deleteTree(folder);
            }
        }, result -> {
            status.setText("Export enregistré dans Téléchargements.");
            new AlertDialog.Builder(this).setTitle("Montage enregistré")
                    .setMessage(result.name + "\nDurée du fichier  " + format(result.duration))
                    .setNegativeButton("Fermer", null)
                    .setPositiveButton("Ouvrir", (dialog, which) -> {
                        Intent openFile = new Intent(Intent.ACTION_VIEW).setDataAndType(result.uri, mime(result.name));
                        openFile.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        try { startActivity(openFile); }
                        catch (android.content.ActivityNotFoundException error) {
                            Toast.makeText(this, "Ouvrez le fichier depuis Téléchargements.", Toast.LENGTH_LONG).show();
                        }
                    }).show();
        });
    }

    Uri saveDownload(File output, String name) throws Exception {
        return saveDownload(output, name, "Download/Video Segmenter");
    }

    private Uri saveDownload(File output, String name, String path) throws Exception {
        ContentValues metadata = new ContentValues();
        metadata.put(MediaStore.Downloads.DISPLAY_NAME, name);
        metadata.put(MediaStore.Downloads.MIME_TYPE, mime(name));
        metadata.put(MediaStore.Downloads.RELATIVE_PATH, path);
        metadata.put(MediaStore.Downloads.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, metadata);
        if (uri == null) throw new IOException("Impossible d’enregistrer le montage dans Téléchargements.");
        try {
            try (InputStream input = Files.newInputStream(output.toPath());
                 OutputStream destination = getContentResolver().openOutputStream(uri)) {
                if (destination == null) throw new IOException("Le fichier de destination est indisponible.");
                transfer(input, destination, engine);
            }
            engine.checkCancelled();
            metadata.clear();
            metadata.put(MediaStore.Downloads.IS_PENDING, 0);
            if (getContentResolver().update(uri, metadata, null, null) != 1) {
                throw new IOException("Impossible de finaliser le montage dans Téléchargements.");
            }
            return uri;
        } catch (Exception error) {
            getContentResolver().delete(uri, null, null);
            throw error;
        }
    }

    private static String mime(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mov")) return "video/quicktime";
        if (lower.endsWith(".mkv")) return "video/x-matroska";
        if (lower.endsWith(".webm")) return "video/webm";
        if (lower.endsWith(".avi")) return "video/x-msvideo";
        return "video/mp4";
    }

    interface JobProgress {
        void update(String message, int percent);
    }

    interface TrackedJob<T> {
        T run(JobProgress progress) throws Exception;
    }

    <T> void startJob(String message, Job<T> action, Consumer<T> done) {
        startJob(message, false, progress -> action.run(), done);
    }

    <T> void startTrackedJob(String message, TrackedJob<T> action, Consumer<T> done) {
        startJob(message, true, action, done);
    }

    private <T> void startJob(String message, boolean tracked, TrackedJob<T> action, Consumer<T> done) {
        if (busy || isFinishing() || isDestroyed()) return;
        busy = true;
        status.setText("");
        engine.resetCancellation();
        updateControls();
        LinearLayout display = tracked ? column() : row();
        display.setPadding(dp(20), dp(12), dp(20), dp(12));
        TextView explanation = label(message, 14, TEXT, false);
        ProgressBar bar = tracked ? new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
                : new ProgressBar(this);
        if (tracked) {
            bar.setIndeterminate(false);
            bar.setMax(100);
            display.addView(explanation, full());
            display.addView(bar, full());
        } else {
            display.addView(bar, new LinearLayout.LayoutParams(dp(26), dp(26)));
            explanation.setPadding(dp(14), 0, 0, 0);
            display.addView(explanation, weight());
        }
        progress = new AlertDialog.Builder(this).setTitle("Video Segmenter").setView(display)
                .setNegativeButton("Annuler", null).setCancelable(false).create();
        progress.show();
        progress.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(view -> {
            view.setEnabled(false);
            explanation.setText("Annulation…");
            engine.cancel();
        });

        AlertDialog jobDialog = progress;
        JobProgress report = (stage, percent) -> runOnUiThread(() -> {
            if (progress != jobDialog || !jobDialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled()) return;
            explanation.setText(stage + " · " + percent + " %");
            bar.setProgress(percent);
        });
        worker.execute(() -> {
            try {
                T value = action.run(report);
                runOnUiThread(() -> { if (finishJob()) done.accept(value); });
            } catch (Exception error) {
                Log.w("VideoSegmenter", message + " " + error.getClass().getSimpleName());
                runOnUiThread(() -> {
                    if (!finishJob()) return;
                    String explanationText = error.getLocalizedMessage();
                    if (explanationText == null || explanationText.isBlank()) explanationText = "Le traitement vidéo a échoué.";
                    explanationText = explanationText.replace(getFilesDir().getAbsolutePath(), "[source]")
                            .replace(getCacheDir().getAbsolutePath(), "[cache]");
                    if (explanationText.length() > 900) explanationText = explanationText.substring(0, 900);
                    status.setText(explanationText);
                    new AlertDialog.Builder(this).setTitle("Traitement interrompu")
                            .setMessage(explanationText).setPositiveButton("Fermer", null).show();
                });
            }
        });
    }

    private boolean finishJob() {
        if (isDestroyed() || isFinishing()) return false;
        progress.dismiss();
        progress = null;
        busy = false;
        updateControls();
        return true;
    }

    private static void transfer(InputStream input, OutputStream output, VideoEngine controller) throws Exception {
        byte[] buffer = new byte[128 * 1024];
        int length;
        while ((length = input.read(buffer)) != -1) {
            controller.checkCancelled();
            output.write(buffer, 0, length);
        }
    }

    private void restore() {
        String saved = getPreferences(MODE_PRIVATE).getString("project", "");
        if (saved.isEmpty()) return;
        startJob("Restauration du projet…", () -> {
            JSONObject data = new JSONObject(saved);
            File file = new File(getFilesDir(), data.getString("file"));
            if (!file.isFile()) throw new IOException("La source du dernier projet n’est plus disponible.");
            return new Project(engine.probe(file, data.getString("name")), data.getJSONArray("clips"),
                    data.optInt("selected"), data.optLong("position"), data.optBoolean("autoPrepared"), data.optBoolean("autoExact"));
        }, project -> {
            source = project.source;
            autoPrepared = project.autoPrepared;
            autoExact = project.autoExact;
            position = Math.min(source.duration(), project.position);
            for (int i = 0; i < project.clips.length(); i++) {
                JSONObject item = project.clips.optJSONObject(i);
                if (item == null) continue;
                Clip clip = new Clip(item.optInt("id"), item.optLong("start"), item.optLong("end"));
                if (clip.id < 1 || clip.start < 0 || clip.end < clip.start || clip.end > source.duration()) continue;
                clips.add(clip);
                sequence = Math.max(sequence, clip.id);
                if (clip.id == project.selected) selected = clip;
            }
            openPreview();
            update();
        });
    }

    private void save() {
        if (source == null) return;
        try {
            JSONArray array = new JSONArray();
            for (Clip clip : clips) array.put(new JSONObject().put("id", clip.id).put("start", clip.start).put("end", clip.end));
            JSONObject project = new JSONObject()
                    .put("file", getFilesDir().toPath().relativize(source.file().toPath()).toString())
                    .put("name", source.name()).put("clips", array).put("position", position)
                    .put("autoPrepared", autoPrepared).put("autoExact", autoExact)
                    .put("selected", selected == null ? 0 : selected.id);
            getPreferences(MODE_PRIVATE).edit().putString("project", project.toString()).apply();
        } catch (Exception error) {
            Log.w("VideoSegmenter", "Échec de l’enregistrement du projet", error);
        }
    }

    static void deleteTree(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteTree(child);
        if (file.exists() && !file.delete()) Log.w("VideoSegmenter", "Un fichier temporaire n’a pas été supprimé.");
    }

    private long duration() { return source == null ? 0 : source.duration(); }

    private void pause() {
        stopAt = null;
        handler.removeCallbacks(tick);
        preview.pause();
        updateControls();
    }

    private void seek(long requested) {
        position = Math.min(duration(), Math.max(0, requested));
        preview.seek(position);
        paintPosition();
    }

    private void addJump(LinearLayout row, String text, String description, long milliseconds) {
        Button jump = button(text, false, () -> jump(milliseconds));
        jump.setContentDescription(description);
        jump.setTextSize(11);
        jump.setPadding(dp(2), 0, dp(2), 0);
        jumpButtons.add(jump);
        row.addView(jump, weight());
    }

    private long cursorPosition() {
        return preview.isPlaying() && !preview.isSeeking() ? Math.min(duration(), preview.currentTime()) : position;
    }

    private void jump(long milliseconds) {
        if (busy || source == null) return;
        long cursor = cursorPosition();
        pause();
        seek(cursor + milliseconds);
    }

    private void markAtCursor(boolean start) {
        if (busy || selected == null) return;
        long cursor = cursorPosition();
        if (start && cursor >= (selected.draft() ? duration() : selected.end)) {
            String message = selected.draft()
                    ? "Placez le curseur avant la fin de la vidéo."
                    : "Le début doit précéder la fin du segment.";
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!start && cursor <= selected.start) {
            Toast.makeText(this, "La fin doit suivre le début du segment.", Toast.LENGTH_SHORT).show();
            return;
        }
        changeBound(start ? 0 : 1, cursor, null, true);
    }

    private void togglePlayback() {
        if (busy || !preview.ready()) return;
        if (preview.isPlaying()) { pause(); return; }
        if (position == duration()) seek(0);
        preview.play();
        updateControls();
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private void readSelection() {
        if (selected == null || selected.draft() || busy || !preview.ready()) return;
        pause();
        stopAt = selected.end;
        seek(selected.start);
        preview.play();
        updateControls();
        handler.post(tick);
    }

    private void confirmAutoSplit() {
        if (busy || source == null) return;
        if (clips.isEmpty()) {
            autoSplit();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Remplacer les segments ?")
                .setMessage("La découpe automatique couvre toute la vidéo et remplace les segments sélectionnés.")
                .setNegativeButton("Annuler", null)
                .setPositiveButton("Découper en 29 s", (dialog, which) -> autoSplit()).show();
    }

    private void autoSplit() {
        pause();
        startJob("Découpe automatique en segments de 29 s maximum…", () -> {
            if (videoIndex == null) videoIndex = engine.index(source);
            return VideoEngine.autoSplit(source, videoIndex);
        }, result -> {
            clips.clear();
            sequence = 0;
            for (VideoEngine.Range range : result.ranges()) clips.add(new Clip(++sequence, range.start(), range.end()));
            autoPrepared = true;
            autoExact = result.exact();
            selectClip(clips.get(0).id);
            status.setText(clips.size() + (clips.size() == 1 ? " segment prêt à exporter." : " segments prêts à exporter."));
        });
    }

    private void addAtCursor() {
        if (source == null || busy) return;
        long start = cursorPosition();
        if (start >= duration()) {
            Toast.makeText(this, "Placez le curseur avant la fin de la vidéo pour ajouter un segment.", Toast.LENGTH_SHORT).show();
            return;
        }
        addClip(start, start);
    }

    private void addClip(long start, long end) {
        if (end < start) return;
        if (clips.size() >= MAX_SEGMENTS) {
            Toast.makeText(this, "32 segments au maximum.", Toast.LENGTH_SHORT).show();
            return;
        }
        Clip clip = new Clip(++sequence, start, end);
        clips.add(clip);
        selectClip(clip.id);
    }

    private void selectClip(int id) {
        for (Clip clip : clips) {
            if (clip.id == id) {
                long cursor = cursorPosition();
                pause();
                selected = clip;
                seek(cursor);
                update();
                save();
                return;
            }
        }
    }

    private void removeClip(int index) {
        if (busy) return;
        Clip removed = clips.remove(index);
        if (removed == selected) {
            pause();
            selected = null;
            if (!clips.isEmpty()) selectClip(clips.get(Math.min(index, clips.size() - 1)).id);
        }
        update();
        save();
    }

    private void moveClip(int index, int delta) {
        if (busy || index + delta < 0 || index + delta >= clips.size()) return;
        Clip item = clips.remove(index);
        clips.add(index + delta, item);
        update();
        save();
    }

    private void adjust(int bound, int delta) {
        if (selected == null || busy) return;
        if (bound == 0) changeBound(0, selected.start + delta, null, true);
        else changeBound(1, selected.end + delta, null, true);
    }

    private void changeBound(int bound, long value, EditText keep, boolean commit) {
        if (selected == null || (selected.draft() && bound == 1 && value <= selected.start)) return;
        pause();
        if (bound == 0) {
            boolean draft = selected.draft();
            selected.start = Math.min((draft ? duration() : selected.end) - 1, Math.max(0, value));
            if (draft) selected.end = selected.start;
            seek(selected.start);
        } else {
            selected.end = Math.min(duration(), Math.max(selected.start + 1, value));
            seek(selected.end);
        }
        bindFields(keep);
        drawTimeline();
        renderTotal();
        updateCursorControls();
        updateControls();
        if (commit) {
            rebuildRows();
            save();
        }
    }

    private void bindFields(EditText keep) {
        if (selected == null) return;
        binding = true;
        long[] values = {selected.start, selected.end, selected.end - selected.start};
        for (int i = 0; i < fields.length; i++) {
            if (fields[i] != keep) fields[i].setText(selected.draft() && i > 0 ? "" : format(values[i]));
        }
        binding = false;
    }

    private void rebuildRows() {
        rows.removeAllViews();
        emptySegments.setVisibility(clips.isEmpty() ? View.VISIBLE : View.GONE);
        for (int i = 0; i < clips.size(); i++) {
            final int index = i;
            Clip clip = clips.get(i);
            LinearLayout item = row();
            item.setPadding(dp(7), 0, dp(2), 0);
            item.setBackground(background(clip == selected ? 0xff243040 : PANEL, clip == selected ? clip.color() : LINE, 6));
            LinearLayout description = column();
            description.setPadding(dp(2), dp(6), dp(1), dp(6));
            String length = clip.draft() ? "Fin à définir" : format(clip.end - clip.start);
            TextView order = label("Segment " + (i + 1) + "  ·  " + length, 12, clip.color(), false);
            description.addView(order);
            description.addView(label(format(clip.start) + " → " + (clip.draft() ? "…" : format(clip.end)), 11, TEXT, true));
            description.setFocusable(true);
            description.setContentDescription("Sélectionner le segment " + (i + 1));
            description.setOnClickListener(v -> { if (!busy) selectClip(clip.id); });
            item.addView(description, weight());

            Button up = button("↑", false, () -> moveClip(index, -1));
            up.setContentDescription("Monter le segment " + (i + 1));
            up.setEnabled(i > 0);
            Button down = button("↓", false, () -> moveClip(index, 1));
            down.setContentDescription("Descendre le segment " + (i + 1));
            down.setEnabled(i + 1 < clips.size());
            Button remove = button("×", false, () -> removeClip(index));
            remove.setContentDescription("Supprimer le segment " + (i + 1));
            item.addView(up);
            item.addView(down);
            item.addView(remove);

            LinearLayout.LayoutParams params = full();
            params.topMargin = dp(6);
            rows.addView(item, params);
        }
    }

    private void drawTimeline() {
        ArrayList<TimelineView.Item> items = new ArrayList<>();
        for (int i = 0; i < clips.size(); i++) {
            Clip clip = clips.get(i);
            items.add(new TimelineView.Item(clip.id, i + 1, clip.start, clip.end, clip.color()));
        }
        timeline.show(items, selected == null ? 0 : selected.id, duration());
    }

    private void renderTotal() {
        long sum = 0;
        for (Clip clip : clips) sum += clip.end - clip.start;
        totalText.setText(format(sum));
    }

    private void paintPosition() {
        positionText.setText(format(position) + "\n" + format(duration()));
        seekBar.setProgress(duration() == 0 ? 0 : (int) Math.round(position * (double) seekBar.getMax() / duration()));
        timeline.setCursor(position);
    }

    private void updateControls() {
        open.setEnabled(!busy);
        add.setEnabled(!busy && source != null && clips.size() < MAX_SEGMENTS);
        split.setEnabled(!busy && source != null);
        export.setEnabled(!busy && !clips.isEmpty());
        seekBar.setEnabled(!busy && source != null);
        for (Button button : jumpButtons) button.setEnabled(!busy && source != null);
        markStart.setEnabled(!busy && selected != null);
        markEnd.setEnabled(!busy && selected != null);
        play.setEnabled(!busy && preview.ready());
        play.setText(preview.isPlaying() ? "Ⅱ" : "▶");
        play.setContentDescription(preview.isPlaying() ? "Mettre en pause" : "Lire la vidéo");
        readClip.setEnabled(!busy && selected != null && !selected.draft() && preview.ready());
        if (fields != null) for (EditText field : fields) field.setEnabled(!busy);
    }

    private void updateCursorControls() {
        cursorControls.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        if (selected == null) return;
        String segmentName = "Segment " + (clips.indexOf(selected) + 1);
        cursorSegment.setText(segmentName + (selected.draft() ? " · Fin à définir" : ""));
        cursorSegment.setTextColor(selected.color());
        markStart.setContentDescription("Définir le début de " + segmentName + " au curseur");
        markEnd.setContentDescription("Définir la fin de " + segmentName + " au curseur");
    }

    private void update() {
        if (source == null) {
            sourceName.setText("Aperçu");
            sourceDetails.setText("MP4 · AVI · WebM · M4V · MOV · MKV");
        } else {
            sourceName.setText(source.name());
            sourceDetails.setText(source.video().codec().toUpperCase(Locale.ROOT) + " · " + source.extension());
        }
        inspector.setVisibility(selected == null ? View.GONE : View.VISIBLE);
        updateCursorControls();
        if (selected != null) bindFields(null);
        drawTimeline();
        paintPosition();
        rebuildRows();
        renderTotal();
        updateControls();
    }

    private void sizePreview() {
        int wide = getResources().getConfiguration().screenWidthDp;
        int height = getResources().getConfiguration().screenHeightDp;
        ViewGroup.LayoutParams params = monitor.getLayoutParams();
        params.height = dp(Math.max(142, Math.min(wide * 9 / 16, Math.min(360, height * 36 / 100))));
        monitor.setLayoutParams(params);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        sizePreview();
    }

    @Override protected void onPause() {
        pause();
        save();
        mergePanel.pause();
        compressionPanel.pause();
        super.onPause();
    }

    @Override protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        engine.cancel();
        worker.shutdownNow();
        preview.close();
        mergePanel.close();
        compressionPanel.close();
        if (progress != null) progress.dismiss();
        super.onDestroy();
    }

    LinearLayout panel() {
        LinearLayout panel = column();
        panel.setPadding(dp(10), dp(7), dp(10), dp(8));
        panel.setBackground(background(PANEL, LINE, 9));
        return panel;
    }

    private void addPanel(View panel) {
        LinearLayout.LayoutParams params = full();
        params.bottomMargin = dp(8);
        content.addView(panel, params);
    }

    LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    LinearLayout.LayoutParams weight() { return new LinearLayout.LayoutParams(0, -2, 1); }
    LinearLayout.LayoutParams full() { return new LinearLayout.LayoutParams(-1, -2); }
    int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    TextView label(String value, int size, int color, boolean mono) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (mono) view.setTypeface(Typeface.MONOSPACE);
        return view;
    }

    Button button(String text, boolean primary, Runnable click) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setMinWidth(dp(35));
        button.setMinimumWidth(dp(35));
        button.setMinHeight(dp(43));
        button.setMinimumHeight(dp(43));
        button.setPadding(dp(text.length() <= 2 ? 5 : 10), 0, dp(text.length() <= 2 ? 5 : 10), 0);
        button.setTextSize(13);
        button.setTextColor(new android.content.res.ColorStateList(
                new int[][]{new int[]{-android.R.attr.state_enabled}, new int[]{}},
                new int[]{0xff8795a7, primary ? 0xff211608 : TEXT}));
        GradientDrawable base = background(primary ? AMBER : ACTION, primary ? Color.TRANSPARENT : LINE, 7);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x33ffffff), base, null));
        button.setOnClickListener(view -> click.run());
        return button;
    }

    private GradientDrawable background(int fill, int stroke, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setStroke(dp(1), stroke);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    static String format(long ms) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000);
    }

    private static Long parseTime(String value) {
        Matcher match = TIME.matcher(value.trim());
        if (!match.matches()) return null;
        try {
            long hours = Long.parseLong(match.group(1));
            if (hours > Integer.MAX_VALUE) return null;
            return hours * 3600000 + Long.parseLong(match.group(2)) * 60000
                    + Long.parseLong(match.group(3)) * 1000 + Long.parseLong(match.group(4));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
