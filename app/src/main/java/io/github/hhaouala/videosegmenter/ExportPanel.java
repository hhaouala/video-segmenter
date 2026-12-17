package io.github.hhaouala.videosegmenter;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.view.View;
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
        open(null);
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
        body.addView(host.button("Retour aux exports", false, () -> open(null)), host.full());
        body.addView(host.label(job.name(), 19, TEXT, true), host.full());
        body.addView(host.label(count(job.requested().size()) + " · " + job.mode().label, 14, MUTED, false), host.full());
        LinearLayout operation = host.panel();
        operation.addView(host.label(job.render() ? "Production et enregistrement" : "Vérification des bornes", 16, TEXT, true), host.full());
        current = progress(operation);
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
                operation.addView(host.button("Lancer l’export", true, () -> {
                    queue.approve(job.id());
                    start();
                }), host.full());
                operation.addView(host.button("Annuler", false, () -> cancel(job.id())), host.full());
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
        if (!job.planned().isEmpty()) {
            LinearLayout bounds = host.panel();
            long duration = job.planned().stream().mapToLong(range -> range.end() - range.start()).sum();
            bounds.addView(host.label("Bornes de l’export · Durée prévue " + MainActivity.format(duration), 16, TEXT, true), host.full());
            for (int i = 0; i < job.planned().size(); i++) {
                VideoEngine.Range original = job.requested().get(i);
                VideoEngine.Range planned = job.planned().get(i);
                boolean adjusted = !original.equals(planned);
                LinearLayout segment = host.column();
                segment.setPadding(0, host.dp(8), 0, host.dp(6));
                segment.addView(host.label("Segment " + (i + 1), 14, TEXT, true), host.full());
                if (adjusted) segment.addView(host.label("Bornes demandées · " + range(original), 13, MUTED, false), host.full());
                segment.addView(host.label((adjusted ? "Bornes ajustées pour l’export · " : "") + range(planned), 14, TEXT, false), host.full());
                bounds.addView(segment, host.full());
            }
            body.addView(bounds, host.full());
        }
        if (switch (job.state()) {
            case COMPLETE, FAILED, INCOMPATIBLE, CANCELLED -> true;
            default -> false;
        }) {
            body.addView(host.button("Retirer de la liste", false, () -> {
                if (queue.forget(job.id())) open(null);
                else Toast.makeText(host, "Nettoyage de l’export en cours.", Toast.LENGTH_SHORT).show();
            }), host.full());
        }
    }

    private void cancel(String id) {
        queue.cancel(id);
        sync();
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
