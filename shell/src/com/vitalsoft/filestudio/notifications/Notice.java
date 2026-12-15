package com.vitalsoft.filestudio.notifications;

import java.util.List;

/** One notification: what happened, how serious it is, and what the person can do about it. */
public record Notice(String category, Severity severity, String title, String body, List<Action> actions,
                     String moduleId, String jobId) {
    public enum Severity { INFO, SUCCESS, WARNING, CRITICAL }

    /** A button on the popup. It runs on the JavaFX thread. */
    public record Action(String label, Runnable run) { }

    public static final String JOBS = "jobs";
    public static final String WATCH = "watch";
    public static final String SYSTEM = "system";
    public static final String REMINDERS = "reminders";

    public Notice {
        actions = actions == null ? List.of() : List.copyOf(actions);
        body = body == null ? "" : body;
        moduleId = moduleId == null ? "" : moduleId;
        jobId = jobId == null ? "" : jobId;
    }

    public Notice(String category, Severity severity, String title, String body, List<Action> actions) {
        this(category, severity, title, body, actions, "", "");
    }

    /** The module and job this notice is about (either may be empty); system notifications report them back with an action. */
    public Notice about(String moduleId, String jobId) {
        return new Notice(category, severity, title, body, actions, moduleId, jobId);
    }

    public static Notice of(String category, Severity severity, String title, String body) {
        return new Notice(category, severity, title, body, List.of());
    }

    public Notice with(Action... more) {
        return new Notice(category, severity, title, body, List.of(more), moduleId, jobId);
    }
}
