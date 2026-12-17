package io.github.hhaouala.videosegmenter;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

final class ExportPanel extends ScrollView {
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;
    private final MainActivity host;
    private final ExportOperations queue;
    private final LinearLayout body;
    private final LinkedHashMap<String, Row> rows = new LinkedHashMap<>();
    private String selected;
    private Detail previous;
    private Row current;

    private record Row(TextView status, ProgressBar progress) {}
    private record Detail(String id, ExportOperations.State state, ExportCuts.Mode mode, boolean rendering,
                          List<VideoEngine.Range> planned, List<ExportOperations.Output> outputs) {}
    private record Choice(Spinner control, List<Long> times) {
        long time() { return times.get(Math.max(0, control.getSelectedItemPosition())); }
    }
    private record Choices(Choice start, Choice end) {}

    ExportPanel(MainActivity host) {
        super(host);
        this.host = host;
        queue = ExportOperations.get(host);
        body = host.column();
        body.setPadding(host.dp(12), host.dp(8), host.dp(12), host.dp(20));
        addView(body, new LayoutParams(-1, -2));
    }

    private final Runnable updates = new Runnable() {
        @Override public void run() {
            if (!isAttachedToWindow()) return;
            if (isShown()) sync();
            postDelayed(this, 600);
        }
    };

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        post(updates);
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(updates);
        super.onDetachedFromWindow();
    }

    void open(String id) {
        selected = id;
        previous = null;
        rows.clear();
        body.removeAllViews();
        sync();
        post(() -> scrollTo(0, 0));
    }

    boolean backToList() {
        if (selected == null) return false;
        if (queue.discardReview(selected)) host.showCutEditor();
        else open(null);
        return true;
    }

    private void sync() {
        List<ExportOperations.View> jobs = queue.list();
        if (selected == null) {
            List<String> ids = jobs.stream().map(ExportOperations.View::id).toList();
            if (body.getChildCount() == 0 || !ids.equals(new ArrayList<>(rows.keySet()))) showList(jobs);
            for (var job : jobs) update(rows.get(job.id()), job);
            return;
        }
        for (var job : jobs) {
            if (!selected.equals(job.id())) continue;
            Detail detail = new Detail(job.id(), job.state(), job.mode(), job.render(), job.planned(), job.outputs());
            if (!detail.equals(previous)) {
                previous = detail;
                showDetail(job);
            }
            update(current, job);
            return;
        }
        open(null);
    }

    private void showList(List<ExportOperations.View> jobs) {
        body.removeAllViews();
        rows.clear();
        body.addView(host.button("Retour au découpage", false, host::showCutEditor), host.full());
        body.addView(host.label("Opérations d’export", 20, TEXT, true), host.full());
        if (jobs.isEmpty()) body.addView(host.label("Aucun export pour le moment.", 13, MUTED, false), host.full());
        for (var job : jobs) {
            LinearLayout card = host.panel();
            card.addView(host.label(job.name(), 16, TEXT, true), host.full());
            card.addView(host.label(count(job.requested().size()) + " · " + job.mode().label, 13, MUTED, false), host.full());
            rows.put(job.id(), progress(card));
            card.addView(host.button("Voir l’export", false, () -> open(job.id())), host.full());
            body.addView(card, host.full());
        }
    }

    private void showDetail(ExportOperations.View job) {
        body.removeAllViews();
        body.addView(host.button(job.render() ? "Retour aux exports" : "Retour sans appliquer",
                false, this::backToList), host.full());
        body.addView(host.label(job.name(), 19, TEXT, true), host.full());
        body.addView(host.label(count(job.requested().size()) + " · " + job.mode().label, 14, MUTED, false), host.full());
        LinearLayout operation = host.panel();
        operation.addView(host.label(job.render() ? "Production et enregistrement" : "Vérification des bornes", 16, TEXT, true), host.full());
        current = progress(operation);
        boolean choicesAvailable = !job.render() && job.suggestions().size() == job.requested().size()
                && job.clipIds().size() == job.requested().size()
                && (job.state() == ExportOperations.State.REVIEW || job.state() == ExportOperations.State.INCOMPATIBLE
                || job.state() == ExportOperations.State.FAILED);
        switch (job.state()) {
            case QUEUED, RUNNING, PAUSED -> {
                boolean paused = job.state() == ExportOperations.State.PAUSED;
                LinearLayout actions = host.row();
                actions.addView(host.button(paused ? "Reprendre" : "Mettre en pause", paused, () -> {
                    if (paused) {
                        queue.resume(job.id());
                        start();
                    } else {
                        queue.pause(job.id());
                        sync();
                    }
                }), host.weight());
                actions.addView(host.button("Annuler", false, () -> cancel(job.id())), host.weight());
                operation.addView(actions, host.full());
            }
            case REVIEW -> {
                operation.addView(host.button(choicesAvailable ? "Exporter avec les bornes prévues" : "Lancer l’export", !choicesAvailable, () -> {
                    queue.approve(job.id());
                    start();
                }), host.full());
            }
            case INCOMPATIBLE -> {
                operation.addView(host.button("Ajuster aux images clés", true, () -> change(job.id(), ExportCuts.Mode.COPY)), host.full());
                if (job.canEncode()) operation.addView(host.button("Choisir le réencodage précis", false,
                        () -> change(job.id(), ExportCuts.Mode.ENCODE)), host.full());
            }
            case FAILED -> {
                operation.addView(host.button("Réessayer", true, () -> {
                    queue.resume(job.id());
                    start();
                }), host.full());
                if (job.mode() == ExportCuts.Mode.COPY && job.canEncode()) {
                    operation.addView(host.button("Choisir le réencodage précis", false, () -> change(job.id(), ExportCuts.Mode.ENCODE)),
                            host.full());
                }
            }
            case COMPLETE, CANCELLED -> { }
        }
        body.addView(operation, host.full());
        boolean showFinished = job.state() == ExportOperations.State.COMPLETE;
        if (showFinished) {
            LinearLayout saved = host.panel();
            saved.addView(host.label(job.path().replaceFirst("^Download", "Téléchargements"), 14, TEXT, true), host.full());
            for (var output : job.outputs()) {
                saved.addView(host.button(output.name() + " · " + MainActivity.format(output.duration()), false,
                        () -> openFile(output)), host.full());
            }
            body.addView(saved, host.full());
        }
        if (choicesAvailable) showChoices(job);
        else if (!job.planned().isEmpty()) showPlanned(job);
        if (job.render() && switch (job.state()) {
            case COMPLETE, FAILED, INCOMPATIBLE, CANCELLED -> true;
            default -> false;
        }) {
            body.addView(host.button("Retirer de la liste", false, () -> {
                if (queue.forget(job.id())) open(null);
                else Toast.makeText(host, "Nettoyage de l’export en cours.", Toast.LENGTH_SHORT).show();
            }), host.full());
        }
    }

    private void showPlanned(ExportOperations.View job) {
        LinearLayout bounds = host.panel();
        long duration = job.planned().stream().mapToLong(range -> range.end() - range.start()).sum();
        bounds.addView(host.label("Bornes de l’export · Durée prévue " + MainActivity.format(duration), 16, TEXT, true), host.full());
        for (int i = 0; i < job.planned().size(); i++) {
            var original = job.requested().get(i);
            var planned = job.planned().get(i);
            LinearLayout segment = segmentHeader(i, original);
            if (!original.equals(planned)) {
                segment.addView(host.label("Bornes ajustées pour l’export · " + range(planned), 14, TEXT, false), host.full());
            }
            bounds.addView(segment, host.full());
        }
        body.addView(bounds, host.full());
    }

    private void showChoices(ExportOperations.View job) {
        LinearLayout bounds = host.panel();
        bounds.addView(host.label("Images clés proches", 16, TEXT, true), host.full());
        bounds.addView(host.label("Choisis tes bornes, puis relance l’export depuis Découper après vérification.", 13, MUTED, false),
                host.full());
        List<Choices> selections = new ArrayList<>();
        for (int i = 0; i < job.requested().size(); i++) {
            var original = job.requested().get(i);
            var options = job.suggestions().get(i);
            LinearLayout segment = segmentHeader(i, original);
            if (job.planned().size() > i && !original.equals(job.planned().get(i))) {
                segment.addView(host.label("Bornes prévues pour cet export · " + range(job.planned().get(i)), 13, MUTED, false),
                        host.full());
            }
            Choice start = picker(segment, "Début", original.start(), options.starts(), job.duration());
            Choice end = picker(segment, "Fin", original.end(), options.ends(), job.duration());
            selections.add(new Choices(start, end));
            bounds.addView(segment, host.full());
        }
        TextView error = host.label("", 13, MUTED, false);
        error.setVisibility(View.GONE);
        bounds.addView(error, host.full());
        Button apply = host.button("Appliquer au découpage", true, () -> {
            List<VideoEngine.Range> selected = selections.stream()
                    .map(choice -> new VideoEngine.Range(choice.start.time(), choice.end.time())).toList();
            host.applyExportBounds(job, selected);
        });
        apply.setEnabled(false);
        bounds.addView(apply, host.full());
        AdapterView.OnItemSelectedListener listen = new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                refreshChoices(selections, job.requested(), apply, error);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {
                refreshChoices(selections, job.requested(), apply, error);
            }
        };
        for (Choices choice : selections) {
            choice.start.control.setOnItemSelectedListener(listen);
            choice.end.control.setOnItemSelectedListener(listen);
        }
        body.addView(bounds, host.full());
    }

    private LinearLayout segmentHeader(int index, VideoEngine.Range original) {
        LinearLayout segment = host.column();
        segment.setPadding(0, host.dp(8), 0, host.dp(6));
        segment.addView(host.label("Segment " + (index + 1), 14, TEXT, true), host.full());
        segment.addView(host.label("Bornes demandées · " + range(original), 13, MUTED, false), host.full());
        return segment;
    }

    private Choice picker(LinearLayout panel, String label, long requested, List<Long> options, long duration) {
        TextView caption = host.label(label, 13, TEXT, true);
        panel.addView(caption, host.full());
        ArrayList<Long> times = new ArrayList<>();
        ArrayList<String> labels = new ArrayList<>();
        times.add(requested);
        labels.add("Garder · " + MainActivity.format(requested));
        for (long time : options) {
            String direction = time == duration ? "Fin de la vidéo" : time < requested ? "Image clé avant" : "Image clé après";
            times.add(time);
            labels.add(direction + " · " + MainActivity.format(time));
        }
        Spinner control = new Spinner(host, Spinner.MODE_DROPDOWN);
        control.setId(View.generateViewId());
        caption.setLabelFor(control.getId());
        control.setContentDescription(label + " du segment");
        control.setMinimumHeight(host.dp(44));
        ArrayAdapter<String> adapter = new ArrayAdapter<>(host, android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        control.setAdapter(adapter);
        panel.addView(control, host.full());
        return new Choice(control, List.copyOf(times));
    }

    private static void refreshChoices(List<Choices> selections, List<VideoEngine.Range> original,
                                       Button apply, TextView error) {
        boolean changed = false;
        for (int i = 0; i < selections.size(); i++) {
            Choices selection = selections.get(i);
            long start = selection.start.time();
            long end = selection.end.time();
            if (start >= end) {
                error.setText("Choisis une fin après le début du segment " + (i + 1) + ".");
                error.setVisibility(View.VISIBLE);
                apply.setEnabled(false);
                return;
            }
            changed |= original.get(i).start() != start || original.get(i).end() != end;
        }
        error.setVisibility(View.GONE);
        apply.setEnabled(changed);
    }

    private void cancel(String id) {
        if (queue.discardReview(id)) host.showCutEditor();
        else {
            queue.cancel(id);
            sync();
        }
    }

    private void change(String id, ExportCuts.Mode mode) {
        queue.changeMode(id, mode);
        start();
    }

    private void start() {
        CompressionControls.startService(host, CompressionQueue.get(host));
        sync();
    }

    private void openFile(ExportOperations.Output output) {
        Intent intent = new Intent(Intent.ACTION_VIEW).setDataAndType(output.uri(), VideoDownloads.mime(output.name()))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            host.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException error) {
            Toast.makeText(host, "Ouvrez le fichier depuis Téléchargements.", Toast.LENGTH_LONG).show();
        }
    }

    private Row progress(LinearLayout parent) {
        TextView status = host.label("", 14, TEXT, false);
        ProgressBar progress = new ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        parent.addView(status, host.full());
        parent.addView(progress, host.full());
        return new Row(status, progress);
    }

    private static void update(Row row, ExportOperations.View job) {
        String text = switch (job.state()) {
            case QUEUED -> "En file d’attente";
            case RUNNING -> (job.message().isEmpty() ? "Démarrage…" : job.message()) + " · " + job.percent() + " %";
            case PAUSED -> "En pause · " + job.percent() + " %" + (job.message().isEmpty() ? "" : "\n" + job.message());
            case REVIEW -> "Bornes prêtes · Validation attendue";
            case COMPLETE -> "Terminé · " + job.outputs().size() + (job.outputs().size() == 1 ? " fichier" : " fichiers");
            case INCOMPATIBLE, FAILED -> job.message();
            case CANCELLED -> "Annulé";
        };
        if (!text.contentEquals(row.status.getText())) row.status.setText(text);
        row.progress.setVisibility(job.state() == ExportOperations.State.CANCELLED || job.state() == ExportOperations.State.FAILED
                || job.state() == ExportOperations.State.INCOMPATIBLE ? View.GONE : View.VISIBLE);
        row.progress.setProgress(job.percent());
    }

    private static String range(VideoEngine.Range range) { return MainActivity.format(range.start()) + " → " + MainActivity.format(range.end()); }
    private static String count(int size) { return size + (size == 1 ? " segment" : " segments"); }
}
