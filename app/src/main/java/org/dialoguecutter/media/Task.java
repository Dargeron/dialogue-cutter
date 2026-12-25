package org.dialoguecutter.media;

import java.util.concurrent.CancellationException;

/** How long-running work reports progress and learns that it should stop. */
public abstract class Task {
    private volatile boolean stopped;

    /** @param fraction of the current step, from 0 to 1 */
    public abstract void progress(double fraction);

    public void stop() {
        stopped = true;
    }

    public boolean isStopped() {
        return stopped;
    }

    /** Throws if {@link #stop} was called. */
    public void check() {
        if (stopped || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }
}
