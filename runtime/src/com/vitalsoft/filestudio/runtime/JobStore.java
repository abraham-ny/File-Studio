package com.vitalsoft.filestudio.runtime;

/** Where job history goes. Implementations must not block for long. */
public interface JobStore {
    JobStore NONE = new JobStore() { };

    default void started(Job job) { }

    /** Warnings and errors only. */
    default void event(Job job, int sequence, String type, String message) { }

    default void finished(Job job) { }
}
