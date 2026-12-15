package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.application.AppContext;
import com.vitalsoft.filestudio.services.ShareManager;
import com.vitalsoft.filestudio.services.Sizes;
import com.vitalsoft.filestudio.services.SettingsService;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListView;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/** FileShare: pick folders, start sharing, and show the address, QR code and who is downloading. */
public final class FileShareView {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final AppContext context;
    private final ShareManager share;
    private final SettingsService settings;
    private final ListView<String> folders = new ListView<>();
    private final Label status = Ui.label("", "muted");
    private final Button toggle = new Button("Start sharing");
    private final Button add = new Button("Add folder");
    private final Button remove = new Button("Remove");
    private final VBox live = new VBox(10);
    private final TableView<ShareManager.Access> table = new TableView<>();
    private final TextField port = new TextField();
    private final TextField localName = new TextField();
    private final CheckBox requireKey = new CheckBox("Require an access key (recommended)");
    private final CheckBox hidden = new CheckBox("Also share hidden files");
    private final ComboBox<String> autoStop = new ComboBox<>();
    private final Runnable listener = () -> Platform.runLater(this::refresh);
    private boolean disposed;

    public FileShareView(AppContext context) {
        this.context = context;
        this.share = context.share();
        this.settings = context.settings();
    }

    public Node build() {
        status.setId("share-status");
        folders.setId("share-folders");
        folders.setPrefHeight(130);
        folders.setPlaceholder(Ui.label("No folders chosen yet.", "muted"));
        add.setId("share-add");
        remove.setId("share-remove");
        toggle.setId("share-toggle");
        toggle.setDefaultButton(false);
        folders.getSelectionModel().selectedItemProperty().addListener((o, a, b) -> refreshButtons());
        add.setOnAction(e -> Pickers.folder(folders.getScene().getWindow(), "Choose a folder to share", "", settings).ifPresent(path -> {
            List<String> list = new ArrayList<>(share.folders());
            if (!list.contains(path)) {
                list.add(path);
                share.setFolders(list);
            }
        }));
        remove.setOnAction(e -> {
            List<String> list = new ArrayList<>(share.folders());
            list.remove(folders.getSelectionModel().getSelectedItem());
            share.setFolders(list);
        });
        toggle.setOnAction(e -> {
            if (share.status() == ShareManager.Status.RUNNING || share.status() == ShareManager.Status.STARTING) {
                Thread t = new Thread(share::stop, "share-stop");
                t.setDaemon(true);
                t.start();
            } else {
                share.start();
            }
        });

        port.setId("share-port");
        port.setPrefColumnCount(6);
        port.setText(settings.get("share.port"));
        port.textProperty().addListener((o, a, b) -> {
            if (b.matches("\\d{1,5}") && Integer.parseInt(b) <= 65535) {
                settings.set("share.port", b);
            }
        });
        localName.setId("share-local-name");
        localName.setPromptText("filestudio (empty = off)");
        localName.setText(settings.get("share.localName"));
        localName.textProperty().addListener((o, a, b) -> {
            if (b.matches("[a-z0-9-]{0,40}")) {
                settings.set("share.localName", b);
            }
        });
        requireKey.setId("share-require-key");
        requireKey.setSelected(settings.getBoolean("share.requireKey"));
        requireKey.setOnAction(e -> settings.set("share.requireKey", requireKey.isSelected()));
        hidden.setId("share-hidden");
        hidden.setSelected(settings.getBoolean("share.includeHidden"));
        hidden.setOnAction(e -> settings.set("share.includeHidden", hidden.isSelected()));
        autoStop.setId("share-auto-stop");
        String[][] limits = {{"0", "Never"}, {"30", "After 30 minutes"}, {"60", "After 1 hour"}, {"240", "After 4 hours"}, {"720", "After 12 hours"}};
        for (String[] l : limits) {
            autoStop.getItems().add(l[1]);
            if (l[0].equals(settings.get("share.autoStopMinutes"))) {
                autoStop.getSelectionModel().select(l[1]);
            }
        }
        if (autoStop.getSelectionModel().isEmpty()) {
            autoStop.getSelectionModel().select(2);
        }
        autoStop.setOnAction(e -> settings.set("share.autoStopMinutes", limits[Math.max(0, autoStop.getSelectionModel().getSelectedIndex())][0]));

        HBox folderButtons = new HBox(8, add, remove);
        VBox foldersCard = Ui.card(Ui.label("Folders to share", "card-title"), folders, folderButtons,
                Ui.label("Only the folders listed here are shared, read-only, and never files named like keys or passwords "
                        + "(.env, id_rsa, *.pem, *.key and similar). The Ignore List is applied too.", "muted"));
        foldersCard.setSpacing(8);

        HBox portRow = new HBox(8, Ui.label("Port", ""), port, Ui.label("Local name", ""), localName, Ui.label(".local", "muted"));
        portRow.setAlignment(Pos.CENTER_LEFT);
        HBox stopRow = new HBox(8, Ui.label("Stop sharing", ""), autoStop);
        stopRow.setAlignment(Pos.CENTER_LEFT);
        VBox options = Ui.card(Ui.label("Options", "card-title"), requireKey, hidden, stopRow, portRow,
                Ui.label("Changes apply the next time sharing starts. The local name is a best-effort shortcut: phones and "
                        + "computers that understand .local names can use it, others need the address or QR code.", "muted"));
        options.setSpacing(8);

        live.setId("share-live");
        table.setId("share-log");
        table.getColumns().add(column("Time", a -> TIME.format(Instant.ofEpochMilli(a.time()).atZone(ZoneId.systemDefault())), 90));
        table.getColumns().add(column("Device", ShareManager.Access::client, 140));
        table.getColumns().add(column("Request", a -> a.method() + " " + a.path(), 360));
        table.getColumns().add(column("Status", a -> String.valueOf(a.status()), 70));
        table.getColumns().add(column("Sent", a -> Sizes.human(a.bytes()), 90));
        table.setPrefHeight(220);
        table.setPlaceholder(Ui.label("Nothing has been opened yet.", "muted"));
        VBox logCard = Ui.card(Ui.label("Who is using the share", "card-title"), table);
        logCard.setSpacing(8);

        HBox controls = new HBox(12, toggle, status);
        controls.setAlignment(Pos.CENTER_LEFT);
        share.addListener(listener);
        refresh();
        return Ui.page("FileShare", "Share folders with phones and other computers on your local network. Read-only.",
                controls, live, foldersCard, options, logCard);
    }

    /** Shows the "sharing" card for a state (used by tests to look at the layout without a network). */
    void show(ShareManager.Running r) {
        live.getChildren().setAll(liveCard(r));
    }

    public void dispose() {
        disposed = true;
        share.removeListener(listener);
    }

    private void refresh() {
        if (disposed) {
            return;
        }
        ShareManager.Status s = share.status();
        boolean on = s == ShareManager.Status.RUNNING || s == ShareManager.Status.STARTING;
        toggle.setText(on ? "Stop sharing" : "Start sharing");
        toggle.setDisable(!on && (!share.available() || share.folders().isEmpty()));
        folders.getItems().setAll(share.folders());
        add.setDisable(on);
        refreshButtons();
        for (Node n : new Node[] {port, localName, requireKey, hidden, autoStop}) {
            n.setDisable(on);
        }
        status.setText(!share.available() ? "The FileShare module is not installed."
                : share.folders().isEmpty() && !on ? "Add a folder, then start sharing." : share.detail());
        table.getItems().setAll(share.accessLog());
        live.getChildren().clear();
        ShareManager.Running r = share.running();
        if (r != null) {
            live.getChildren().add(liveCard(r));
        }
    }

    private void refreshButtons() {
        boolean on = share.status() == ShareManager.Status.RUNNING || share.status() == ShareManager.Status.STARTING;
        remove.setDisable(on || folders.getSelectionModel().isEmpty());
    }

    private Node liveCard(ShareManager.Running r) {
        VBox text = new VBox(8);
        text.getChildren().add(Ui.label("Open one of these addresses on another device on the same network:", ""));
        List<String> all = new ArrayList<>(r.urls());
        if (!r.localUrl().isEmpty()) {
            all.add(r.localUrl());
        }
        if (all.isEmpty()) {
            text.getChildren().add(Ui.label("No local network address was found. Connect to Wi-Fi or a network cable.", "muted"));
        }
        for (int i = 0; i < all.size(); i++) {
            String url = all.get(i);
            Label l = new Label(url);
            l.setId("share-url-" + i);
            l.setMouseTransparent(false);
            l.getStyleClass().add("mono");
            Button copy = new Button("Copy");
            copy.setId("share-copy-" + i);
            copy.setOnAction(e -> {
                ClipboardContent c = new ClipboardContent();
                c.putString(url);
                Clipboard.getSystemClipboard().setContent(c);
            });
            HBox row = new HBox(10, l, copy);
            row.setAlignment(Pos.CENTER_LEFT);
            text.getChildren().add(row);
        }
        if (!r.key().isEmpty()) {
            Label key = Ui.label("Access key: " + r.key() + "  (already part of the addresses and the QR code)", "muted");
            key.setId("share-key");
            text.getChildren().add(key);
        }
        text.getChildren().add(Ui.label("Anyone on this network who has the address"
                + (r.key().isEmpty() ? "" : " and key") + " can download the shared files. Devices outside your private network "
                + "are refused. Windows or macOS may ask whether to allow FileStudio on the network; allow it for private networks only.", "muted"));
        HBox.setHgrow(text, Priority.ALWAYS);
        HBox row = new HBox(20, text);
        if (!r.qr().isEmpty()) {
            Canvas qr = drawQr(r.qr());
            qr.setId("share-qr");
            qr.setAccessibleText("QR code for the first address");
            VBox box = new VBox(6, qr, Ui.label("Scan with a phone camera", "muted"));
            box.setAlignment(Pos.TOP_CENTER);
            row.getChildren().add(box);
        }
        VBox card = Ui.card(Ui.label("Sharing: " + String.join(", ", r.shares()), "card-title"), row);
        card.setSpacing(8);
        return card;
    }

    /** Black modules on white with the quiet zone readers need, whatever the theme. */
    static Canvas drawQr(List<String> rows) {
        int n = rows.size();
        int quiet = 4;
        double cell = Math.max(3, Math.floor(220.0 / (n + 2 * quiet)));
        double size = cell * (n + 2 * quiet);
        Canvas canvas = new Canvas(size, size);
        GraphicsContext g = canvas.getGraphicsContext2D();
        g.setFill(Color.WHITE);
        g.fillRect(0, 0, size, size);
        g.setFill(Color.BLACK);
        for (int y = 0; y < n; y++) {
            String row = rows.get(y);
            for (int x = 0; x < n && x < row.length(); x++) {
                if (row.charAt(x) == '1') {
                    g.fillRect((x + quiet) * cell, (y + quiet) * cell, cell, cell);
                }
            }
        }
        return canvas;
    }

    private static TableColumn<ShareManager.Access, String> column(String title, Function<ShareManager.Access, String> value, int width) {
        TableColumn<ShareManager.Access, String> column = new TableColumn<>(title);
        column.setCellValueFactory(c -> new ReadOnlyStringWrapper(value.apply(c.getValue())));
        column.setPrefWidth(width);
        return column;
    }
}
