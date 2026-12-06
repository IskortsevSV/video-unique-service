package io.github.iskortsevsv.video.telegram;

import jakarta.annotation.PreDestroy;

import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Ограничивает очередь заданий и число одновременно активных заданий чата. */
@Component
public class BotJobs {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BotJobs.class);
    private final Set<Long> busy = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor workers =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(2),
                    Thread.ofPlatform().daemon().name("bot-media-", 0).factory());

    private final ThreadPoolExecutor proWorkers = new ThreadPoolExecutor(1, 1, 0,
            TimeUnit.SECONDS, new ArrayBlockingQueue<>(2),
            Thread.ofPlatform().daemon().name("bot-pro-", 0).factory());

    synchronized boolean submitPro(long chat, Runnable action) {
        return submitTo(proWorkers, chat, action);
    }

    /** Добавляет задание в ограниченную очередь, если у чата нет активного задания. */
    public synchronized boolean submit(long chat, Runnable action) {
        return submitTo(workers, chat, action);
    }

    private boolean submitTo(ThreadPoolExecutor pool, long chat, Runnable action) {
        if (pool.isShutdown()) {
            throw new RejectedExecutionException("Telegram jobs are stopping");
        }
        if (!busy.add(chat)) {
            return false;
        }
        var item = BotJournal.current();
        if (item != null) {
            item.scheduled();
        }
        try {
            pool.execute(
                    () -> {
                        BotJournal.set(item);
                        try {
                            action.run();
                            if (item != null
                                    && !workers.isShutdown()
                                    && !Thread.currentThread().isInterrupted()) {
                                item.complete();
                            }
                        } catch (TelegramApiException ex) {
                            if (item != null
                                    && !workers.isShutdown()
                                    && !Thread.currentThread().isInterrupted()) {
                                try {
                                    item.failed(ex);
                                } catch (java.io.IOException persistenceError) {
                                    LOG.warn("Cannot persist Telegram job failure; recovery will retry");
                                }
                            }
                            LOG.warn(
                                    "Telegram job failed with code {}; permanent={}",
                                    ex.errorCode(),
                                    ex.permanent());
                        } catch (java.io.IOException ex) {
                            LOG.warn("Cannot persist Telegram job state; recovery will retry");
                        } finally {
                            BotJournal.set(null);
                            busy.remove(chat);
                            if (item != null) {
                                item.finishWorker();
                            }
                        }
                    });
            return true;
        } catch (RejectedExecutionException ex) {
            if (item != null) {
                item.rejected();
            }
            busy.remove(chat);
            return false;
        }
    }

    /** Останавливает очередь и прерывает исполняемые задания. */
    @PreDestroy
    public synchronized void stop() {
        proWorkers.shutdownNow();
        workers.shutdownNow();
    }
    /** Ждёт выхода воркера, включая завершение записи журнала и очистки файлов. */
    boolean awaitTermination(java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        return workers.awaitTermination(Math.max(0, timeout.toNanos()), TimeUnit.NANOSECONDS)
                && proWorkers.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    }
}
