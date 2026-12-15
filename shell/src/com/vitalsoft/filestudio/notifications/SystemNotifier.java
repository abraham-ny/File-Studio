package com.vitalsoft.filestudio.notifications;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.vitalsoft.filestudio.services.ServiceManager;
import com.vitalsoft.filestudio.services.SettingsService;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Shows notifications through the operating system by way of the notification-host service, and falls back to
 * FileStudio's own popup whenever that is not possible. The setting notifications.system decides when the
 * system is used: "off" never, "hidden" (default) only while the main window is hidden or minimised, "always".
 *
 * A notice with buttons goes to the system only if the host reports that its platform can return which button was
 * pressed; otherwise the popup is used, because buttons that do nothing would be worse than none. The host is
 * started the first time it is needed, so nothing runs when the window is simply open.
 */
public final class SystemNotifier implements NotificationCenter.Presenter, AutoCloseable {
    public static final String HOST = "notification-host";
    private static final Logger LOG = Logger.getLogger(SystemNotifier.class.getName());
    private static final int MAX_PENDING = 50;
    private static final long WAIT_FOR_HOST_MILLIS = 4_000;

    private record Sent(Notice notice, int seconds, Map<String, Notice.Action> actions) { }

    private final ServiceManager services;
    private final SettingsService settings;
    private final NotificationCenter.Presenter fallback;
    private final BooleanSupplier windowActive;
    private final Executor ui;
    private final Map<String, Sent> sent = new LinkedHashMap<>();
    private final List<Sent> waiting = new ArrayList<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "system-notifier");
        t.setDaemon(true);
        return t;
    });
    private boolean ready;
    private boolean actionsSupported;
    private String adapter = "";

    /** @param ui runs action callbacks on the UI thread (Platform::runLater) */
    public SystemNotifier(ServiceManager services, SettingsService settings, NotificationCenter.Presenter fallback,
                          BooleanSupplier windowActive, Executor ui) {
        this.services = services;
        this.settings = settings;
        this.fallback = fallback;
        this.windowActive = windowActive;
        this.ui = ui;
        services.register(new ServiceManager.Spec(HOST, "System notifications", ServiceManager.Start.MANUAL,
                () -> {
                    JsonObject p = new JsonObject();
                    p.addProperty("app_name", "FileStudio");
                    p.addProperty("adapter", settings.get("notifications.hostAdapter"));
                    return p;
                }, this::item, why -> {
                    synchronized (this) {
                        ready = false;
                    }
                    LOG.warning(() -> "System notifications: " + why);
                    flushToFallback();
                }));
        settings.addListener(key -> {
            if (key.equals("notifications.system") && settings.get(key).equals("off")) {
                services.stop(HOST);
            }
        });
    }

    /** The adapter the host reported ("dbus", "windows", "macos"), or empty. */
    public synchronized String adapter() {
        return ready ? adapter : "";
    }

    private boolean wanted() {
        return switch (settings.get("notifications.system")) {
            case "always" -> true;
            case "off" -> false;
            default -> !windowActive.getAsBoolean();
        };
    }

    @Override
    public void present(Notice notice, int seconds) {
        if (!wanted()) {
            fallback.present(notice, seconds);
            return;
        }
        ServiceManager.Status st = services.status(HOST);
        if (st == null || st.state() == ServiceManager.State.FAILED || st.state() == ServiceManager.State.UNAVAILABLE
                || st.state() == ServiceManager.State.EXTERNAL) {
            fallback.present(notice, seconds);
            return;
        }
        Sent s = new Sent(notice, seconds, new LinkedHashMap<>());
        synchronized (this) {
            if (!ready) {
                if (waiting.size() >= MAX_PENDING) {
                    fallback.present(notice, seconds);
                    return;
                }
                waiting.add(s);
                services.start(HOST); // a no-op when it is already starting
                timer.schedule(this::flushToFallback, WAIT_FOR_HOST_MILLIS, TimeUnit.MILLISECONDS);
                return;
            }
            if (!notice.actions().isEmpty() && !actionsSupported) {
                fallback.present(notice, seconds); // the buttons would not work in a system notification
                return;
            }
        }
        send(s);
    }

    private void send(Sent s) {
        String id = UUID.randomUUID().toString();
        JsonObject data = new JsonObject();
        data.addProperty("id", id);
        data.addProperty("title", s.notice.title());
        data.addProperty("body", s.notice.body());
        data.addProperty("severity", s.notice.severity().name().toLowerCase(java.util.Locale.ROOT));
        data.addProperty("module_id", s.notice.moduleId());
        data.addProperty("job_id", s.notice.jobId());
        data.addProperty("timeout_ms", s.seconds * 1000);
        JsonArray actions = new JsonArray();
        int n = 0;
        for (Notice.Action a : s.notice.actions()) {
            if (n >= 3) {
                break;
            }
            String key = "a" + n++;
            s.actions.put(key, a);
            JsonObject o = new JsonObject();
            o.addProperty("id", key);
            o.addProperty("label", a.label());
            actions.add(o);
        }
        data.add("actions", actions);
        synchronized (this) {
            sent.put(id, s);
            while (sent.size() > MAX_PENDING) {
                sent.remove(sent.keySet().iterator().next());
            }
        }
        if (!services.command(HOST, "notify", data)) {
            synchronized (this) {
                sent.remove(id);
            }
            fallback.present(s.notice, s.seconds);
        }
    }

    private void flushToFallback() {
        List<Sent> list;
        synchronized (this) {
            if (ready) {
                return;
            }
            list = new ArrayList<>(waiting);
            waiting.clear();
        }
        list.forEach(s -> fallback.present(s.notice, s.seconds));
    }

    private void item(JsonObject d) {
        String event = d.has("event") ? d.get("event").getAsString() : "";
        String id = d.has("id") ? d.get("id").getAsString() : "";
        switch (event) {
            case "ready" -> {
                List<Sent> list;
                synchronized (this) {
                    ready = true;
                    adapter = d.has("adapter") ? d.get("adapter").getAsString() : "";
                    actionsSupported = d.has("actions") && d.get("actions").getAsBoolean();
                    list = new ArrayList<>(waiting);
                    waiting.clear();
                }
                for (Sent s : list) {
                    if (!s.notice.actions().isEmpty() && !actionsSupported) {
                        fallback.present(s.notice, s.seconds);
                    } else {
                        send(s);
                    }
                }
            }
            case "action" -> {
                Sent s;
                synchronized (this) {
                    s = sent.get(id);
                }
                String key = d.has("action") ? d.get("action").getAsString() : "";
                if (s != null && s.actions.containsKey(key)) {
                    Notice.Action a = s.actions.get(key);
                    ui.execute(() -> {
                        try {
                            a.run().run();
                        } catch (RuntimeException e) {
                            LOG.log(Level.WARNING, "A notification action failed", e);
                        }
                    });
                }
            }
            case "closed" -> {
                synchronized (this) {
                    sent.remove(id);
                }
            }
            case "error" -> {
                Sent s;
                synchronized (this) {
                    s = sent.remove(id);
                }
                LOG.warning(() -> "System notification failed: " + (d.has("message") ? d.get("message").getAsString() : "unknown"));
                if (s != null) {
                    fallback.present(s.notice, s.seconds); // never lose a notification because the system would not show it
                }
            }
            default -> { }
        }
    }

    @Override
    public void close() {
        timer.shutdownNow();
    }
}
