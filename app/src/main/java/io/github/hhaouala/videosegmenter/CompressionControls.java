package io.github.hhaouala.videosegmenter;

import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.text.format.Formatter;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.Consumer;

final class CompressionControls {
    private static final int TEXT = 0xfff0f4fb;
    private static final int MUTED = 0xffb3bfd0;

    static String size(MainActivity host, long bytes) { return Formatter.formatFileSize(host, bytes); }

    private static String duration(long milliseconds) {
        long seconds = Math.max(1, Math.round(milliseconds / 1000.0));
        if (seconds < 60) return seconds + " s";
        long minutes = seconds / 60;
        if (minutes < 60) return minutes + " min " + seconds % 60 + " s";
        return minutes / 60 + " h " + minutes % 60 + " min";
    }

    private static String description(VideoEngine.CompressionProfile profile, MainActivity host, long bytes, long time) {
        return profile.label + " · ≈ " + size(host, bytes) + " · ≈ " + duration(time);
    }

    static void showError(MainActivity host, String message) {
        String explanation = message == null || message.isBlank() ? "Le traitement vidéo a échoué."
                : message.replace(host.getFilesDir().getAbsolutePath(), "[source]");
        if (explanation.length() > 900) explanation = explanation.substring(0, 900);
        new AlertDialog.Builder(host).setTitle("Traitement interrompu").setMessage(explanation)
                .setPositiveButton("Fermer", null).show();
    }

    static void startService(MainActivity host, CompressionQueue queue) {
        try {
            CompressionService.start(host);
        } catch (android.app.ForegroundServiceStartNotAllowedException error) {
            queue.suspend();
            showError(host, "Android a bloqué le démarrage du traitement. Réessayez depuis la liste des tâches.");
            return;
        }
        if (host.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !host.getPreferences(0).getBoolean("compression-notification-asked", false)) {
            host.getPreferences(0).edit().putBoolean("compression-notification-asked", true).apply();
            host.requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 29);
        }
    }

    static final class Profiles extends RadioGroup {
        private final MainActivity host;
        private List<VideoEngine.CompressionEstimate> estimates = List.of();

        Profiles(MainActivity host) {
            super(host);
            this.host = host;
            setOrientation(VERTICAL);
        }

        void show(List<VideoEngine.CompressionEstimate> choices) {
            removeAllViews();
            estimates = choices;
            for (var estimate : choices) {
                RadioButton option = new RadioButton(host);
                option.setId(android.view.View.generateViewId());
                option.setTextColor(TEXT);
                option.setText(description(estimate.profile(), host, estimate.bytes(), estimate.milliseconds()));
                option.setMinHeight(host.dp(44));
                addView(option, host.full());
                if (estimate.profile() == VideoEngine.CompressionProfile.NORMAL) check(option.getId());
            }
        }

        VideoEngine.CompressionEstimate selected() {
            for (int i = 0; i < getChildCount(); i++) {
                if (getChildAt(i).getId() == getCheckedRadioButtonId()) return estimates.get(i);
            }
            return null;
        }
    }

    static final class Tasks extends LinearLayout {
        private final MainActivity host;
        private final CompressionQueue queue;
        private final boolean merges;
        private final Consumer<CompressionQueue.View> inspect;
        private final Consumer<String> closePreview;
        private final LinkedHashMap<String, TextView> progressLabels = new LinkedHashMap<>();
        private List<CompressionQueue.View> renderedJobs = List.of();
        private String showOnCompletion;

        Tasks(MainActivity host, CompressionQueue queue, boolean merges, Consumer<CompressionQueue.View> inspect,
              Consumer<String> closePreview) {
            super(host);
            this.host = host;
            this.queue = queue;
            this.merges = merges;
            this.inspect = inspect;
            this.closePreview = closePreview;
            setOrientation(VERTICAL);
        }

        private final Runnable jobTick = new Runnable() {
            @Override public void run() {
                if (!isAttachedToWindow()) return;
                if (isShown()) syncJobs();
                postDelayed(this, 750);
            }
        };

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            post(jobTick);
        }

        @Override protected void onDetachedFromWindow() {
            removeCallbacks(jobTick);
            super.onDetachedFromWindow();
        }

        void showOnCompletion(String id) { showOnCompletion = id; }

        void syncJobs() {
            List<CompressionQueue.View> jobs = queue.list().stream().filter(job -> job.isMerge() == merges).toList();
            if (!sameRows(jobs, renderedJobs)) {
                removeAllViews();
                progressLabels.clear();
                for (CompressionQueue.View job : jobs) addTask(job);
            }
            for (CompressionQueue.View job : jobs) {
                TextView label = progressLabels.get(job.id());
                if (label != null) label.setText(jobStatus(job));
            }
            renderedJobs = jobs;
            if (showOnCompletion == null) return;
            for (CompressionQueue.View job : jobs) {
                if (!job.id().equals(showOnCompletion) || job.state() != CompressionQueue.State.COMPLETE) continue;
                showOnCompletion = null;
                if (host.hasWindowFocus()) inspect.accept(job);
                break;
            }
        }

        private static boolean sameRows(List<CompressionQueue.View> current, List<CompressionQueue.View> previous) {
            if (current.size() != previous.size()) return false;
            for (int i = 0; i < current.size(); i++) {
                CompressionQueue.View a = current.get(i), b = previous.get(i);
                if (!a.id().equals(b.id()) || a.state() != b.state() || a.saved() != b.saved()) return false;
            }
            return true;
        }

        private String jobStatus(CompressionQueue.View job) {
            return switch (job.state()) {
                case QUEUED -> "En attente";
                case RUNNING -> (job.isMerge() && job.percent() >= 95 ? "Enregistrement" : "Compression et vérification")
                        + " · " + job.percent() + " %";
                case PAUSED -> "En pause · " + job.percent() + " %" + (job.error().isEmpty() ? "" : "\n" + job.error());
                case COMPLETE -> job.resultBytes() < job.original().length()
                        ? size(host, job.resultBytes()) + " · Images, son et horodatages vérifiés" + (job.saved() ? " · Enregistrée" : "")
                        : size(host, job.resultBytes()) + " · Aucun gain sans perte" + (job.saved() ? " · Enregistrée" : "");
                case FAILED -> "Traitement interrompu";
                case CANCELLED -> "Annulée";
            };
        }

        private void addTask(CompressionQueue.View job) {
            LinearLayout card = host.panel();
            card.addView(host.label(job.name(), 15, TEXT, true), host.full());
            card.addView(host.label(description(job.profile(), host, job.estimateBytes(), job.estimateMillis()), 13, MUTED, false), host.full());
            TextView state = host.label("", 13, TEXT, false);
            progressLabels.put(job.id(), state);
            card.addView(state, host.full());
            LinearLayout buttons = host.row();
            switch (job.state()) {
                case QUEUED, RUNNING -> {
                    buttons.addView(host.button("Mettre en pause", false, () -> {
                        queue.pause(job.id());
                        syncJobs();
                    }), host.weight());
                    addCancel(buttons, job);
                }
                case PAUSED -> {
                    buttons.addView(host.button("Reprendre", true, () -> {
                        queue.resume(job.id());
                        startService(host, queue);
                        syncJobs();
                    }), host.weight());
                    addCancel(buttons, job);
                }
                case COMPLETE -> buttons.addView(host.button("Comparer", true, () -> inspect.accept(job)), host.weight());
                case FAILED -> buttons.addView(host.button("Détails", false, () -> showError(host, job.error())), host.weight());
                case CANCELLED -> { }
            }
            if (job.state() == CompressionQueue.State.COMPLETE || job.state() == CompressionQueue.State.FAILED
                    || job.state() == CompressionQueue.State.CANCELLED) {
                buttons.addView(host.button("Retirer", false, () -> new AlertDialog.Builder(host)
                        .setTitle("Retirer la tâche ?").setMessage("La copie de travail et le résultat dans l’application seront effacés.")
                        .setNegativeButton("Garder", null).setPositiveButton("Retirer", (dialog, which) -> {
                            closePreview.accept(job.id());
                            if (!queue.forget(job.id())) showError(host, "L’annulation est en cours. Réessayez dans un instant.");
                            syncJobs();
                        }).show()), host.weight());
            }
            card.addView(buttons, host.full());
            addView(card, host.full());
        }

        private void addCancel(LinearLayout buttons, CompressionQueue.View job) {
            buttons.addView(host.button("Annuler", false, () -> {
                queue.cancel(job.id());
                syncJobs();
            }), host.weight());
        }
    }
}
