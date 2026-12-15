package com.vitalsoft.filestudio.runtime;

import com.google.gson.JsonObject;

/** Called on runtime threads, never concurrently for one job. */
public interface JobListener {
    /** A protocol message (progress, message, warning, error, item). */
    default void message(Job job, String type, JsonObject message) { }

    /** The job changed state; check {@code job.state().isFinished()}. */
    default void stateChanged(Job job) { }
}
