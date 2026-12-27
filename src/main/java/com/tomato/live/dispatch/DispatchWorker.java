package com.tomato.live.dispatch;

import com.tomato.live.config.AppProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final DispatchQueue dispatchQueue;
    private final DispatchService dispatchService;
    private final int workerThreads;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ExecutorService executor;

    public DispatchWorker(DispatchQueue dispatchQueue,
                          DispatchService dispatchService,
                          AppProperties properties) {
        this.dispatchQueue = dispatchQueue;
        this.dispatchService = dispatchService;
        this.workerThreads = Math.max(1, properties.dispatch().workerThreads());
    }

    @PostConstruct
    public void start() {
        running.set(true);
        executor = Executors.newFixedThreadPool(workerThreads, r -> {
            Thread t = new Thread(r, "dispatch-worker-" + System.nanoTime());
            t.setDaemon(true);
            return t;
        });
        for (int i = 0; i < workerThreads; i++) {
            executor.submit(this::consumeLoop);
        }
        log.info("Started {} async dispatch worker(s) using {}", workerThreads, dispatchQueue.backendName());
    }

    private void consumeLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                Optional<DispatchTask> maybeTask = dispatchQueue.poll(500, TimeUnit.MILLISECONDS);
                if (maybeTask.isPresent()) {
                    DispatchTask task = maybeTask.get();
                    dispatchService.attemptDispatch(task.orderId(), task.attempt());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                log.error("Dispatch worker encountered error processing task", ex);
            }
        }
    }

    @PreDestroy
    public void stop() {
        running.set(false);
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
