package com.vitalsoft.filestudio.runtime;

public enum JobState {
    RUNNING, CANCEL_REQUESTED, CANCELLED, COMPLETED, FAILED;

    public boolean isFinished() {
        return this == CANCELLED || this == COMPLETED || this == FAILED;
    }
}
