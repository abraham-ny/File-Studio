package com.vitalsoft.filestudio.services;

import com.vitalsoft.filestudio.runtime.Job;
import com.vitalsoft.filestudio.runtime.JobState;
import com.vitalsoft.filestudio.runtime.JobStore;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/** Job history in SQLite. Listeners run on the database thread after each change. */
public final class JobHistory implements JobStore {
    public record Entry(String id, String moduleId, String startedAt, String completedAt, String status,
                        String input, String result, String error) { }

    private final Database database;
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public JobHistory(Database database) {
        this.database = database;
    }

    @Override
    public void started(Job job) {
        write("INSERT INTO jobs(id, module_id, started_at, status, input_json) VALUES(?, ?, ?, 'running', ?)",
                job.id(), job.moduleId(), job.startedAt().toString(), job.params().toString());
    }

    @Override
    public void event(Job job, int sequence, String type, String message) {
        write("INSERT OR REPLACE INTO job_events VALUES(?, ?, ?, ?, ?)",
                job.id(), String.valueOf(sequence), Instant.now().toString(), type, message);
    }

    @Override
    public void finished(Job job) {
        String status = job.state().name().toLowerCase(Locale.ROOT);
        String error = job.state() == JobState.CANCELLED && job.forced()
                ? "The worker did not stop in time and was ended." : job.error();
        write("UPDATE jobs SET completed_at = ?, status = ?, result_json = ?, error_message = ? WHERE id = ?",
                job.finishedAt().toString(), status,
                job.summary() == null ? null : job.summary().toString(), error, job.id());
    }

    /** Jobs still marked running belong to a session that ended abruptly. */
    public void recoverInterrupted() {
        write("UPDATE jobs SET status = 'failed', error_message = ? WHERE status = 'running'",
                "FileStudio closed while this job was running.");
    }

    public void prune(int days) {
        String cutoff = Instant.now().minus(Duration.ofDays(days)).toString();
        write("DELETE FROM job_events WHERE job_id IN (SELECT id FROM jobs WHERE started_at < ? AND status <> 'running')",
                cutoff);
        write("DELETE FROM jobs WHERE started_at < ? AND status <> 'running'", cutoff);
    }

    public void clear() {
        write("DELETE FROM job_events WHERE job_id IN (SELECT id FROM jobs WHERE status <> 'running')");
        write("DELETE FROM jobs WHERE status <> 'running'");
    }

    public List<Entry> latest(int limit) throws SQLException {
        return database.read(c -> {
            List<Entry> result = new ArrayList<>();
            try (Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT id, module_id, started_at, completed_at, status, input_json, "
                         + "result_json, error_message FROM jobs ORDER BY started_at DESC LIMIT " + limit)) {
                while (r.next()) {
                    result.add(new Entry(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                            r.getString(5), r.getString(6), r.getString(7), r.getString(8)));
                }
            }
            return result;
        });
    }

    /** Start time and status of every job since the given moment, newest first (at most 20 000). */
    public List<String[]> startedSince(Instant since) throws SQLException {
        return database.read(c -> {
            List<String[]> result = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT started_at, status, module_id FROM jobs WHERE started_at >= ? ORDER BY started_at DESC LIMIT 20000")) {
                p.setString(1, since.toString());
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        result.add(new String[] {r.getString(1), r.getString(2), r.getString(3)});
                    }
                }
            }
            return result;
        });
    }

    public List<String> events(String jobId) throws SQLException {
        return database.read(c -> {
            List<String> result = new ArrayList<>();
            try (PreparedStatement p = c.prepareStatement(
                    "SELECT type, message FROM job_events WHERE job_id = ? ORDER BY seq")) {
                p.setString(1, jobId);
                try (ResultSet r = p.executeQuery()) {
                    while (r.next()) {
                        result.add(r.getString(1) + ": " + r.getString(2));
                    }
                }
            }
            return result;
        });
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    private void write(String sql, String... values) {
        database.write(c -> {
            try (PreparedStatement p = c.prepareStatement(sql)) {
                for (int i = 0; i < values.length; i++) {
                    p.setString(i + 1, values[i]);
                }
                return p.executeUpdate();
            }
        }, () -> listeners.forEach(Runnable::run));
    }
}
