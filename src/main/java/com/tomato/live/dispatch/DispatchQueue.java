package com.tomato.live.dispatch;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

public interface DispatchQueue {
    void enqueue(DispatchTask task);
    void enqueueDelayed(DispatchTask task, long delayMs);
    Optional<DispatchTask> poll(long timeout, TimeUnit unit) throws InterruptedException;
    int depth();
    String backendName();
}
