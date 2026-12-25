package org.dialoguecutter.job;

import java.io.IOException;

/** A failure whose message says, in plain words, what happened and what to do about it. */
public final class JobException extends IOException {
    public JobException(String message) {
        super(message);
    }

    public JobException(String message, Throwable cause) {
        super(message, cause);
    }
}
