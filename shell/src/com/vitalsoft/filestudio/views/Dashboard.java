package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.models.ModuleInfo;
import com.vitalsoft.filestudio.navigation.Page;
import com.vitalsoft.filestudio.notifications.Notice;
import com.vitalsoft.filestudio.services.FileKinds;
import com.vitalsoft.filestudio.services.Sizes;
import com.vitalsoft.filestudio.services.StorageSummary;
import com.vitalsoft.filestudio.services.WatchStore;
import javafx.application.Platform;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Label;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.ArcType;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** The overview on the Home page: numbers, a week of activity, recent items and quick actions. */
public final class Dashboard {
    /** Everything the page shows, read in one go off the UI thread. */
    record Snapshot(int jobsToday, int jobsWeek, int succeeded, int finished, int[] perDay, LocalDate firstDay,
                    long events24h, long large24h, long sensitive24h, List<String> recentJobs,
                    List<WatchStore.Event> recentAlerts, long quarantineBytes) { }

    private final AppContext context;
    private final Consumer<ModuleInfo> openModule;
    private final Consumer<Page> openPage;
    private final Consumer<String> useFolder;
    private final VBox stats = new VBox(12);
    private final VBox week = new VBox(8);
    private final VBox storage = new VBox(10);
    private final Runnable storageRefresh = () -> Platform.runLater(this::showStorage);
    private final VBox recent = new VBox(4);
    private final AtomicBoolean pending = new AtomicBoolean();
    private final Runnable refresh = this::scheduleRefresh;
    private boolean disposed;

    public Dashboard(AppContext context, Consumer<ModuleInfo> openModule, Consumer<Page> openPage,
                     Consumer<String> useFolder) {
        this.context = context;
        this.openModule = openModule;
        this.openPage = openPage;
        this.useFolder = useFolder;
    }

    /** The dashboard's sections, to be placed on a page. */
    public List<Node> build() {
        stats.setId("dashboard-stats");
        week.setId("dashboard-week");
        storage.setId("dashboard-storage");
        context.storage().addListener(storageRefresh);
        showStorage();
        recent.setId("dashboard-recent");
        context.history().addListener(refresh);
        context.watch().addEventListener(refresh);
        context.watch().addConfigListener(refresh);
        context.watcher().addListener(refresh);
        scheduleRefresh();
        return List.of(Ui.label("Overview", "section-title"), stats,
                Ui.label("Storage by file type", "section-title"), Ui.card(storage),
                Ui.label("Quick actions", "section-title"), quickActions(),
                Ui.label("Last 7 days", "section-title"), Ui.card(week),
                Ui.label("Recent", "section-title"), Ui.card(recent));
    }

    public void dispose() {
        disposed = true;
        context.history().removeListener(refresh);
        context.watch().removeEventListener(refresh);
        context.watch().removeConfigListener(refresh);
        context.watcher().removeListener(refresh);
        context.storage().removeListener(storageRefresh);
    }

    private Node quickActions() {
        FlowPane actions = new FlowPane();
        actions.setId("quick-actions");
        actions.getStyleClass().add("quick-actions");
        Path downloads = Path.of(System.getProperty("user.home"), "Downloads");
        if (Files.isDirectory(downloads)) {
            actions.getChildren().add(action("Organize Downloads", "organize", "qa-organize-downloads", () -> {
                useFolder.accept(downloads.toString());
                module("file-organizer");
            }));
        }
        actions.getChildren().add(action("Clean up leftovers", "broom", "qa-cleanup", () -> module("cleanup")));
        actions.getChildren().add(action("Find duplicates", "duplicate", "qa-duplicates", () -> module("duplicate-finder")));
        actions.getChildren().add(action("See what uses space", "tree", "qa-storage", () -> module("storage-analyzer")));
        actions.getChildren().add(action("Rename files", "rename", "qa-rename", () -> module("bulk-renamer")));
        actions.getChildren().add(action("Open an archive", "archive", "qa-archive", () -> module("archive-manager")));
        actions.getChildren().add(action("Share files", "share", "qa-share", () -> openPage.accept(Page.FILE_SHARE)));
        actions.getChildren().add(action("Watch a folder", "watch", "qa-watch", () -> openPage.accept(Page.WATCH_LIST)));
        actions.getChildren().add(action("Ignore List", "ignore", "qa-ignore", () -> openPage.accept(Page.IGNORE_LIST)));
        actions.getChildren().add(action("Test notification", "bell", "qa-notify", () -> context.notifications().post(
                Notice.of(Notice.SYSTEM, Notice.Severity.INFO, "Notifications are working",
                        "This is how FileStudio alerts you. Change where it appears under Settings."))));
        actions.getChildren().add(action("Settings", "settings", "qa-settings", () -> openPage.accept(Page.SETTINGS)));
        return actions;
    }

    /** One slice of the chart: the kind, its bytes and its share of the total (0 to 1). */
    record Slice(FileKinds kind, long bytes, double share) { }

    /** The non-empty kinds, largest first, with "Other" always last. */
    static List<Slice> slices(StorageSummary.Result r) {
        List<Slice> list = new ArrayList<>();
        long total = Math.max(1, r.total());
        for (FileKinds k : FileKinds.values()) {
            if (r.of(k) > 0) {
                list.add(new Slice(k, r.of(k), r.of(k) / (double) total));
            }
        }
        list.sort((a, b) -> a.kind() == FileKinds.OTHER ? 1 : b.kind() == FileKinds.OTHER ? -1 : Long.compare(b.bytes(), a.bytes()));
        return list;
    }

    /** The buttons next to the chart. What they say depends on what the scan found. */
    static List<String[]> chartActions(StorageSummary.Result r) {
        List<String[]> out = new ArrayList<>();
        FileKinds top = r == null ? null : r.largest();
        if (top != null) {
            out.add(new String[]{"chart-qa-large", "Find large " + top.label().toLowerCase(Locale.ENGLISH)});
        } else {
            out.add(new String[]{"chart-qa-large", "Find large files"});
        }
        out.add(new String[]{"chart-qa-cleanup", "Clean up leftovers"});
        out.add(new String[]{"chart-qa-organize", "Organize files"});
        out.add(new String[]{"chart-qa-duplicates", "Remove duplicates"});
        return out;
    }

    private void showStorage() {
        if (disposed) {
            return;
        }
        StorageSummary service = context.storage();
        StorageSummary.Result r = service.last();
        storage.getChildren().clear();
        if (r == null) {
            Label text = Ui.label(service.scanning() ? "Scanning your home folder. This can take a minute."
                    : "FileStudio has not looked at your storage yet. The scan only reads file sizes and names, "
                    + "and nothing leaves your computer." + (service.lastError().isEmpty() ? "" : " Last attempt: " + service.lastError()), "muted");
            text.setId("storage-empty");
            text.setWrapText(true);
            Button scan = new Button(service.scanning() ? "Scanning..." : "Scan my storage");
            scan.setId("storage-scan");
            scan.setDisable(service.scanning() || !service.available());
            scan.setOnAction(e -> service.scan());
            storage.getChildren().addAll(text, scan);
            return;
        }
        List<Slice> slices = slices(r);
        Canvas donut = new Canvas(190, 190);
        drawDonut(donut.getGraphicsContext2D(), slices, 190);
        donut.setAccessibleText("Storage by file type: " + slices.stream()
                .map(s -> s.kind().label() + " " + Sizes.human(s.bytes())).collect(java.util.stream.Collectors.joining(", ")));
        Label centre = Ui.label(Sizes.human(r.total()), "stat-value");
        centre.setId("storage-total");
        StackPane chart = new StackPane(donut, centre);
        VBox legend = new VBox(6);
        legend.setId("storage-legend");
        for (Slice s : slices) {
            Region swatch = new Region();
            swatch.setMinSize(12, 12);
            swatch.setMaxSize(12, 12);
            swatch.setStyle("-fx-background-color: " + s.kind().color() + "; -fx-background-radius: 3;");
            Label name = Ui.label(s.kind().label(), "");
            name.setMinWidth(90);
            Label size = Ui.label(Sizes.human(s.bytes()) + "  (" + Math.round(s.share() * 100) + "%)", "muted");
            HBox row = new HBox(8, swatch, name, size);
            row.setAlignment(Pos.CENTER_LEFT);
            row.setId("legend-" + s.kind().name().toLowerCase(Locale.ROOT));
            legend.getChildren().add(row);
        }
        FlowPane buttons = new FlowPane();
        buttons.setId("chart-actions");
        buttons.getStyleClass().add("quick-actions");
        buttons.setPrefWrapLength(330);
        Path home = Path.of(r.root());
        Path downloads = home.resolve("Downloads");
        for (String[] a : chartActions(r)) {
            Runnable run = switch (a[0]) {
                case "chart-qa-large" -> () -> { useFolder.accept(r.root()); module("storage-analyzer"); };
                case "chart-qa-cleanup" -> () -> module("cleanup");
                case "chart-qa-organize" -> () -> {
                    useFolder.accept(Files.isDirectory(downloads) ? downloads.toString() : r.root());
                    module("file-organizer");
                };
                default -> () -> { useFolder.accept(r.root()); module("duplicate-finder"); };
            };
            String icon = switch (a[0]) {
                case "chart-qa-large" -> "tree";
                case "chart-qa-cleanup" -> "broom";
                case "chart-qa-organize" -> "organize";
                default -> "duplicate";
            };
            buttons.getChildren().add(action(a[1], icon, a[0], run));
        }
        Button rescan = new Button(service.scanning() ? "Scanning..." : "Scan again");
        rescan.setId("storage-rescan");
        rescan.setDisable(service.scanning());
        rescan.setOnAction(e -> service.scan());
        VBox side = new VBox(10, Ui.label("Based on " + r.root() + ", scanned "
                + java.time.LocalDate.ofInstant(Instant.ofEpochMilli(r.time()), ZoneId.systemDefault()) + ". Quick actions:", "muted"),
                buttons, rescan);
        side.setPrefWidth(340);
        HBox row = new HBox(24, chart, legend, side);
        row.setAlignment(Pos.CENTER_LEFT);
        storage.getChildren().add(new FlowPane(24, 12, row));
    }

    private static void drawDonut(GraphicsContext g, List<Slice> slices, double size) {
        g.clearRect(0, 0, size, size);
        double ring = size * 0.2;
        double inset = 6 + ring / 2; // the stroke is centred on the arc
        double start = 90;
        g.setLineWidth(ring);
        for (Slice s : slices) {
            double sweep = -360 * s.share();
            g.setStroke(Color.web(s.kind().color()));
            g.strokeArc(inset, inset, size - 2 * inset, size - 2 * inset, start, sweep, ArcType.OPEN);
            start += sweep;
        }
    }

    private void module(String id) {
        ModuleInfo m = context.registry().module(id);
        if (m != null) {
            openModule.accept(m);
        }
    }

    private static Button action(String text, String icon, String id, Runnable run) {
        Button b = new Button(text, Icons.of(icon));
        b.getStyleClass().add("quick-action");
        b.setId(id);
        b.setOnAction(e -> run.run());
        return b;
    }

    private void scheduleRefresh() {
        if (disposed || !pending.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            pending.set(false);
            Snapshot s;
            try {
                s = read(context, Instant.now(), ZoneId.systemDefault());
            } catch (SQLException | RuntimeException e) {
                return;
            }
            Platform.runLater(() -> show(s));
        }, "dashboard-refresh");
        t.setDaemon(true);
        t.start();
    }

    static Snapshot read(AppContext context, Instant now, ZoneId zone) throws SQLException {
        LocalDate today = now.atZone(zone).toLocalDate();
        LocalDate first = today.minusDays(6);
        Instant since = first.atStartOfDay(zone).toInstant();
        int[] perDay = new int[7];
        int succeeded = 0, finished = 0;
        List<String> recentJobs = new ArrayList<>();
        for (String[] row : context.history().startedSince(since)) {
            LocalDate day = Instant.parse(row[0]).atZone(zone).toLocalDate();
            int index = (int) java.time.temporal.ChronoUnit.DAYS.between(first, day);
            if (index >= 0 && index < 7) {
                perDay[index]++;
            }
            if (!row[1].equals("running")) {
                finished++;
                if (row[1].equals("completed")) {
                    succeeded++;
                }
            }
            if (recentJobs.size() < 6) {
                var module = context.registry().module(row[2]);
                recentJobs.add((module == null ? row[2] : module.name()) + " – " + row[1] + " – "
                        + DateTimeFormatter.ofPattern("MMM d, HH:mm", Locale.ENGLISH).format(Instant.parse(row[0]).atZone(zone)));
            }
        }
        long dayAgo = now.minus(Duration.ofHours(24)).toEpochMilli();
        List<WatchStore.Event> alerts = context.watch().events(200, null).stream()
                .filter(e -> e.has("large") || e.has("sensitive") || e.has("bulk")).limit(5).toList();
        return new Snapshot(perDay[6], java.util.Arrays.stream(perDay).sum(), succeeded, finished, perDay, first,
                context.watch().countSince(dayAgo, null), context.watch().countSince(dayAgo, "large"),
                context.watch().countSince(dayAgo, "sensitive"), recentJobs, alerts, folderSize(context.quarantineDir()));
    }

    private static long folderSize(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            return walk.filter(Files::isRegularFile).mapToLong(p -> new File(p.toString()).length()).sum();
        } catch (IOException | java.io.UncheckedIOException e) {
            return 0;
        }
    }

    private void show(Snapshot s) {
        if (disposed) {
            return;
        }
        int rate = s.finished() == 0 ? -1 : (int) Math.round(s.succeeded() * 100.0 / s.finished());
        int folders = context.watch().enabledEntries().size();
        FlowPane grid = new FlowPane();
        grid.getStyleClass().add("stat-grid");
        grid.getChildren().addAll(
                stat("jobs-today", String.valueOf(s.jobsToday()), "Jobs today", ""),
                stat("jobs-week", String.valueOf(s.jobsWeek()), "Jobs this week", ""),
                stat("success-rate", rate < 0 ? "–" : rate + "%", "Succeeded", rate >= 0 && rate < 80 ? "stat-warn" : ""),
                stat("watch-folders", String.valueOf(folders), "Folders watched", ""),
                stat("watch-events", String.valueOf(s.events24h()), "Changes seen (24 h)", ""),
                stat("watch-large", String.valueOf(s.large24h()), "Large files (24 h)", s.large24h() > 0 ? "stat-warn" : ""),
                stat("watch-sensitive", String.valueOf(s.sensitive24h()), "Sensitive files (24 h)", s.sensitive24h() > 0 ? "stat-bad" : ""),
                stat("quarantine", Sizes.human(s.quarantineBytes()), "In quarantine", ""));
        Node watcher = Ui.label("Watcher: " + context.watcher().detail(), "muted");
        Label cleanup = Ui.label(cleanupLine(), "muted");
        cleanup.setId("cleanup-line");
        stats.getChildren().setAll(grid, watcher, cleanup);

        int max = Math.max(1, java.util.Arrays.stream(s.perDay()).max().orElse(1));
        HBox bars = new HBox(14);
        bars.getStyleClass().add("spark");
        bars.setMinHeight(96);
        for (int i = 0; i < 7; i++) {
            Region bar = new Region();
            bar.getStyleClass().add("spark-bar");
            bar.setPrefWidth(34);
            bar.setPrefHeight(Math.max(3, 60.0 * s.perDay()[i] / max));
            bar.setMaxHeight(bar.getPrefHeight());
            bar.setAccessibleText(s.perDay()[i] + " jobs");
            VBox column = new VBox(2, Ui.label(String.valueOf(s.perDay()[i]), "spark-day"), bar,
                    Ui.label(s.firstDay().plusDays(i).getDayOfWeek().getDisplayName(java.time.format.TextStyle.SHORT, Locale.ENGLISH), "spark-day"));
            column.setAlignment(Pos.BOTTOM_CENTER);
            bars.getChildren().add(column);
        }
        week.getChildren().setAll(s.jobsWeek() == 0 ? Ui.label("No jobs yet this week.", "muted") : bars);

        recent.getChildren().clear();
        recent.getChildren().add(Ui.label("Latest jobs", "card-title"));
        if (s.recentJobs().isEmpty()) {
            recent.getChildren().add(Ui.label("Nothing has run yet.", "muted"));
        }
        s.recentJobs().forEach(line -> recent.getChildren().add(Ui.label(line, "muted")));
        recent.getChildren().add(Ui.label("Latest alerts from the Watch List", "card-title"));
        if (s.recentAlerts().isEmpty()) {
            recent.getChildren().add(Ui.label("No large or sensitive changes recorded.", "muted"));
        }
        for (WatchStore.Event e : s.recentAlerts()) {
            recent.getChildren().add(Ui.label(e.event() + " – " + e.path() + (e.flags().isEmpty() ? "" : "  [" + e.flags() + "]"),
                    e.has("sensitive") ? "sev-sensitive" : "sev-large"));
        }
    }

    /** One line about the last cleanup and when the next one is due. */
    private String cleanupLine() {
        var settings = context.settings();
        var schedule = com.vitalsoft.filestudio.services.CleanupSchedule.from(settings);
        long last = settings.getLong("cleanup.lastRun");
        java.time.format.DateTimeFormatter day = java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy");
        java.util.function.LongFunction<String> format = t -> java.time.LocalDate.ofInstant(
                java.time.Instant.ofEpochMilli(t), java.time.ZoneId.systemDefault()).format(day);
        String before = last == 0 ? "No cleanup has finished yet." : "Last cleanup: " + format.apply(last)
                + (settings.get("cleanup.lastNotice").isEmpty() ? "." : " - " + settings.get("cleanup.lastNotice"));
        if (!schedule.enabled()) {
            return before + " Scheduled cleanup is off.";
        }
        long first = settings.getLong("app.firstRun");
        return before + (first == 0 ? "" : " Next scheduled check: " + format.apply(schedule.dueAt(last, first)) + ".");
    }

    private static VBox stat(String id, String value, String label, String extra) {
        VBox card = Ui.card(Ui.label(value, "stat-value"), Ui.label(label, "stat-label"));
        card.setId("stat-" + id);
        card.getStyleClass().add("stat-card");
        if (!extra.isEmpty()) {
            card.getStyleClass().add(extra);
        }
        return card;
    }
}
