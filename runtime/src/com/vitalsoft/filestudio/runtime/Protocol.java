package com.vitalsoft.filestudio.runtime;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** JSON Lines protocol, version 1. */
public final class Protocol {
    public static final int VERSION = 1;
    public static final int MAX_LINE_BYTES = 1 << 20;

    private Protocol() { }

    static String start(String jobId, JsonObject params) {
        JsonObject o = command("start", jobId);
        o.add("params", params);
        return o.toString();
    }

    static String cancel(String jobId) {
        return command("cancel", jobId).toString();
    }

    static String command(String jobId, String name, JsonObject data) {
        JsonObject o = command("command", jobId);
        o.addProperty("name", name);
        o.add("data", data);
        return o.toString();
    }

    private static JsonObject command(String type, String jobId) {
        JsonObject o = new JsonObject();
        o.addProperty("protocol", VERSION);
        o.addProperty("type", type);
        o.addProperty("job_id", jobId);
        return o;
    }

    /** Returns the message, or null if the line is not a protocol 1 message for this job. */
    static JsonObject parse(String line, String jobId) {
        try {
            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
            if (o.get("protocol").getAsInt() != VERSION) {
                return null;
            }
            String type = o.get("type").getAsString();
            // "ready" and a rejected start are sent before the worker knows the job id.
            if (o.has("job_id") ? !jobId.equals(o.get("job_id").getAsString())
                    : !(type.equals("ready") || type.equals("error"))) {
                return null;
            }
            return o;
        } catch (RuntimeException | StackOverflowError e) {
            return null;
        }
    }

    /**
     * Reads one line without letting a broken worker exhaust memory. Returns null at
     * end of stream and "" for a line that exceeded the limit (which is discarded).
     */
    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        boolean tooLong = false;
        int b;
        while ((b = in.read()) != -1 && b != '\n') {
            if (buffer.size() < MAX_LINE_BYTES) {
                buffer.write(b);
            } else {
                tooLong = true;
            }
        }
        if (b == -1 && buffer.size() == 0) {
            return null;
        }
        return tooLong ? "" : buffer.toString(StandardCharsets.UTF_8);
    }
}
