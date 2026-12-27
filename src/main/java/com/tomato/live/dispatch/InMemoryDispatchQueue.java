package com.tomato.live.dispatch;

import jakarta.annotation.PreDestroy;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Component
@ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false", matchIfMissing = true)
public class InMemoryDispatchQueue implements DispatchQueue {

    private final LinkedBlockingQueue<DispatchTask> queue = new LinkedBlockingQueue<>();
    private final ScheduledExecutorService delayScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "dispatch-delay-scheduler");
        t.setDaemon(true);
        return t;
    });

    @Override
    public void enqueue(DispatchTask task) {
        queue.offer(task);
    }

    @Override
    public void enqueueDelayed(DispatchTask task, long delayMs) {
        if (delayMs <= 0) {
            enqueue(task);
            return;
        }
        delayScheduler.schedule(() -> queue.offer(task), delayMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public Optional<DispatchTask> poll(long timeout, TimeUnit unit) throws InterruptedException {
        return Optional.ofNullable(queue.poll(timeout, unit));
    }

    @Override
    public int depth() {
        return queue.size();
    }

    @Override
    public String backendName() {
        return "in-memory-blocking-queue";
    }

    @PreDestroy
    public void shutdown() {
        delayScheduler.shutdownNow();
    }
}
