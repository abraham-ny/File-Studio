package com.vitalsoft.filestudio.archive;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Speaks FileStudio worker protocol v1 on stdin/stdout and runs one job. */
public final class Worker {
    public static final String ID = "archive-manager";
    public static final String VERSION = "1.0.0";
    private static final Gson GSON = new Gson();

    /** Sends protocol messages. stdout carries nothing else. */
    public static final class Reporter {
        private final PrintStream out;
        private String job;

        Reporter(PrintStream out) {
            this.out = out;
        }

        public synchronized void send(String type, Map<String, Object> fields) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("protocol", 1);
            m.put("type", type);
            if (job != null) {
                m.put("job_id", job);
            }
            m.putAll(fields);
            out.print(GSON.toJson(m) + "\n");
            out.flush();
        }

        public void send(String type) {
            send(type, Map.of());
        }

        public void progress(Double percent, String message) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("percent", percent);
            m.put("message", message);
            send("progress", m);
        }

        public void message(String text) { send("message", Map.of("message", text)); }

        public void warning(String text) { send("warning", Map.of("message", text)); }

        public void item(Map<String, Object> data) { send("item", Map.of("data", data)); }

        public void fileError(String path, String code, String message) {
            send("error", Map.of("path", path, "code", code, "message", message, "fatal", false));
        }
    }

    public interface Handler {
        Map<String, Object> run(JsonObject params, Reporter report, AtomicBoolean cancelled) throws Exception;
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), false, StandardCharsets.UTF_8);
        System.exit(run(System.in, out, new Archives()::handle));
    }

    /** Returns the exit code. Exposed so that tests can drive a whole job. */
    public static int run(java.io.InputStream in, PrintStream out, Handler handler) {
        Reporter report = new Reporter(out);
        report.send("ready", Map.of("module_id", ID, "version", VERSION));
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        JsonObject start;
        try {
            String line = reader.readLine();
            start = line == null ? null : JsonParser.parseString(line).getAsJsonObject();
            if (start == null || !"start".equals(start.get("type").getAsString())
                    || start.get("protocol").getAsInt() != 1) {
                throw new IllegalArgumentException("expected a protocol 1 start command");
            }
        } catch (Exception e) {
            report.send("error", Map.of("code", "bad-request", "message", "expected a protocol 1 start command", "fatal", true));
            return 2;
        }
        String job = start.get("job_id").getAsString();
        report.job = job;
        AtomicBoolean cancelled = new AtomicBoolean();
        Thread listener = new Thread(() -> {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    JsonObject c = JsonParser.parseString(line).getAsJsonObject();
                    if ("cancel".equals(c.get("type").getAsString())) {
                        break;
                    }
                }
            } catch (Exception ignored) {
                // Fall through: a closed pipe also means stop.
            }
            cancelled.set(true);
        }, "protocol-reader");
        listener.setDaemon(true);
        listener.start();
        report.send("started");
        Thread beat = new Thread(() -> {
            try {
                while (true) {
                    Thread.sleep(5000);
                    report.send("heartbeat");
                }
            } catch (InterruptedException ignored) {
                // Job finished.
            }
        }, "heartbeat");
        beat.setDaemon(true);
        beat.start();
        try {
            Map<String, Object> summary = handler.run(start.getAsJsonObject("params"), report, cancelled);
            beat.interrupt();
            report.send("completed", Map.of("summary", summary == null ? Map.of() : summary));
            return 0;
        } catch (Archives.Cancelled e) {
            beat.interrupt();
            report.send("cancelled");
            return 0;
        } catch (OutOfMemoryError e) {
            beat.interrupt();
            report.send("error", Map.of("code", "memory", "message", "This archive needs more memory than is available.", "fatal", true));
            return 1;
        } catch (Exception e) {
            beat.interrupt();
            String text = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            report.send("error", Map.of("code", "failed", "message", text, "fatal", true));
            return 1;
        }
    }
}
