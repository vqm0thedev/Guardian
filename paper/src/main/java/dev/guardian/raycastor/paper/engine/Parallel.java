package dev.guardian.raycastor.paper.engine;

import dev.guardian.raycastor.paper.GuardianConfig;
import dev.guardian.raycastor.paper.GuardianPlugin;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Fork/join helper for work the server thread waits on (chunk batches, anti-ESP raycasts, diffs that must
 * land this tick). While the server thread is blocked in {@link #runAll}, nothing writes the world,
 * so workers can read chunk sections safely.
 */
public final class Parallel {
    private static ForkJoinPool pool;

    private Parallel() {}

    public static void start() {
        stop();
        int n = GuardianConfig.get().parallelThreads;
        if (n <= 0) n = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        pool = new ForkJoinPool(n, p -> {
            var t = ForkJoinPool.defaultForkJoinWorkerThreadFactory.newThread(p);
            t.setName("Guardian-Parallel-" + t.getPoolIndex());
            t.setDaemon(true);
            return t;
        }, null, false);
    }

    public static void stop() {
        if (pool != null) pool.shutdownNow();
        pool = null;
    }

    public static boolean isIdle() {
        return pool == null || pool.isQuiescent();
    }

    public static int threads() {
        return pool == null ? 0 : pool.getParallelism();
    }

    /** Runs every task, in parallel when there is more than one, and waits for all of them. */
    public static void runAll(List<Runnable> tasks) {
        if (tasks.isEmpty()) return;
        if (pool == null || tasks.size() == 1) {
            for (Runnable r : tasks) r.run();
            return;
        }
        List<Future<?>> futures = new ArrayList<>(tasks.size());
        for (Runnable r : tasks) futures.add(pool.submit(r));
        for (Future<?> f : futures) {
            try {
                f.get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                GuardianPlugin.LOGGER.error("Guardian parallel task failed", e);
            }
        }
    }
}
