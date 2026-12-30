package com.cinevault.cau3;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Module 3: Cấp phát Suất tải / Xem trước Phim Giới hạn (Download Slots).
 *
 * <p>Mô phỏng kịch bản kho phim mở {@code availableSlots = 10} suất tải nhưng có
 * 50 yêu cầu đồng thời tranh chấp tài nguyên, đối chiếu giữa:
 * <ul>
 *   <li>Chế độ không dùng {@code synchronized} (bộc lộ Race Condition).</li>
 *   <li>Chế độ có dùng {@code synchronized} (đảm bảo toàn vẹn dữ liệu).</li>
 *   <li>Mở rộng Chủ đề 5: {@code Thread} truyền thống vs {@code CompletableFuture}.</li>
 * </ul>
 */
public class DownloadSlotSyncService {

    public static final int DEFAULT_INITIAL_SLOTS = 10;
    public static final int DEFAULT_REQUESTER_COUNT = 50;
    public static final long DEFAULT_DELAY_MILLIS = 5L;
    public static final int DEFAULT_POOL_SIZE = 16;

    private static final int MAX_INITIAL_SLOTS = 1_000;
    private static final int MAX_REQUESTER_COUNT = 500;
    private static final long MAX_DELAY_MILLIS = 200L;
    private static final int MAX_POOL_SIZE = 256;

    // Biến dùng chung CỐ Ý không đặt volatile/AtomicInteger để tái hiện Race Condition
    private final int capacity;
    private int availableSlots;

    public DownloadSlotSyncService() {
        this(DEFAULT_INITIAL_SLOTS);
    }

    public DownloadSlotSyncService(int initialSlots) {
        if (initialSlots < 0 || initialSlots > MAX_INITIAL_SLOTS) {
            throw new IllegalArgumentException("initialSlots must be between 0 and " + MAX_INITIAL_SLOTS);
        }
        this.capacity = initialSlots;
        this.availableSlots = initialSlots;
    }

    public enum SimulationMode {
        UNSYNCHRONIZED("Thread - Không synchronized", false, false),
        SYNCHRONIZED("Thread - Có synchronized", true, false),
        COMPLETABLE_FUTURE_UNSYNCHRONIZED("CompletableFuture - Không synchronized", false, true),
        COMPLETABLE_FUTURE_SYNCHRONIZED("CompletableFuture - Có synchronized", true, true);

        private final String displayName;
        private final boolean synchronizedEnabled;
        private final boolean asyncEnabled;

        SimulationMode(String displayName, boolean synchronizedEnabled, boolean asyncEnabled) {
            this.displayName = displayName;
            this.synchronizedEnabled = synchronizedEnabled;
            this.asyncEnabled = asyncEnabled;
        }

        public String getDisplayName() {
            return displayName;
        }

        public boolean isSynchronizedEnabled() {
            return synchronizedEnabled;
        }

        public boolean isAsyncEnabled() {
            return asyncEnabled;
        }

        public static SimulationMode fromString(String value) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("Simulation mode is required");
            }
            return SimulationMode.valueOf(value.trim().toUpperCase());
        }
    }

    public record SlotAllocationEvent(
            int workerId,
            String workerName,
            String threadName,
            boolean granted,
            int observedBefore,
            int valueAfter,
            long elapsedMs,
            String note
    ) {
    }

    public record SimulationResult(
            SimulationMode mode,
            int initialSlots,
            int requesterCount,
            long delayMillis,
            int poolSize,
            int finalRemainingSlots,
            int expectedRemainingSlots,
            int grantedCount,
            int rejectedCount,
            int oversoldCount,
            int lostUpdates,
            boolean raceConditionDetected,
            int distinctWorkerThreads,
            long durationMs,
            double throughputReqPerSec,
            List<SlotAllocationEvent> events
    ) {
    }

    public record ComparisonReport(
            int initialSlots,
            int requesterCount,
            long delayMillis,
            int poolSize,
            SimulationResult threadUnsynchronized,
            SimulationResult threadSynchronized,
            SimulationResult completableFutureUnsynchronized,
            SimulationResult completableFutureSynchronized,
            String summaryNote
    ) {
    }

    public int getAvailableSlots() {
        return availableSlots;
    }

    /**
     * Chế độ 1 (Không dùng synchronized): kiểm tra và trừ biến đếm trực tiếp
     * kết hợp {@code Thread.sleep(delayMillis)} để bộc lộ rõ Race Condition.
     */
    public boolean tryAcquireUnsynchronized(long delayMillis) {
        if (availableSlots > 0) {
            sleepQuietly(delayMillis);
            availableSlots--;
            return true;
        }
        return false;
    }

    /**
     * Chế độ 2 (Có dùng synchronized): khóa monitor trên đối tượng hiện tại để
     * tại mỗi thời điểm chỉ có duy nhất 1 luồng kiểm tra và trừ biến đếm.
     */
    public synchronized boolean tryAcquireSynchronized(long delayMillis) {
        if (availableSlots > 0) {
            sleepQuietly(delayMillis);
            availableSlots--;
            return true;
        }
        return false;
    }

    /** Phiên tải thật trả suất khi kết thúc, kể cả khi người nhận ngắt kết nối. */
    public synchronized void release() {
        if (availableSlots >= capacity) throw new IllegalStateException("Không còn suất cần trả.");
        availableSlots++;
    }

    private SlotAllocationEvent attemptUnsynchronized(
            int workerId,
            String workerName,
            long delayMillis,
            long startNanos
    ) {
        String threadName = Thread.currentThread().getName();
        int observedBefore = availableSlots;
        if (availableSlots > 0) {
            sleepQuietly(delayMillis);
            availableSlots--;
            int valueAfter = availableSlots;
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            String note = valueAfter < 0
                    ? "RACE CONDITION: cấp vượt quá giới hạn (slot âm)"
                    : "Cấp suất (không khóa)";
            return new SlotAllocationEvent(workerId, workerName, threadName, true, observedBefore, valueAfter, elapsedMs, note);
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return new SlotAllocationEvent(workerId, workerName, threadName, false, observedBefore, observedBefore, elapsedMs, "Hết suất tải");
    }

    private synchronized SlotAllocationEvent attemptSynchronized(
            int workerId,
            String workerName,
            long delayMillis,
            long startNanos
    ) {
        String threadName = Thread.currentThread().getName();
        int observedBefore = availableSlots;
        if (availableSlots > 0) {
            sleepQuietly(delayMillis);
            availableSlots--;
            int valueAfter = availableSlots;
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            return new SlotAllocationEvent(workerId, workerName, threadName, true, observedBefore, valueAfter, elapsedMs, "Cấp suất an toàn (synchronized)");
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        return new SlotAllocationEvent(workerId, workerName, threadName, false, observedBefore, observedBefore, elapsedMs, "Từ chối an toàn (hết suất)");
    }

    public static SimulationResult runSimulation(SimulationMode mode) {
        return runSimulation(mode, DEFAULT_INITIAL_SLOTS, DEFAULT_REQUESTER_COUNT, DEFAULT_DELAY_MILLIS, DEFAULT_POOL_SIZE);
    }

    public static SimulationResult runSimulation(
            SimulationMode mode,
            int initialSlots,
            int requesterCount,
            long delayMillis,
            int poolSize
    ) {
        if (mode == null) {
            throw new IllegalArgumentException("mode must not be null");
        }
        validateParams(initialSlots, requesterCount, delayMillis, poolSize);
        if (mode.isAsyncEnabled()) {
            return runCompletableFutureSimulation(mode, initialSlots, requesterCount, delayMillis, poolSize);
        }
        return runThreadSimulation(mode, initialSlots, requesterCount, delayMillis);
    }

    public static ComparisonReport compareAllModes(
            int initialSlots,
            int requesterCount,
            long delayMillis,
            int poolSize
    ) {
        validateParams(initialSlots, requesterCount, delayMillis, poolSize);

        SimulationResult threadUnsync = runSimulation(
                SimulationMode.UNSYNCHRONIZED, initialSlots, requesterCount, delayMillis, poolSize);
        SimulationResult threadSync = runSimulation(
                SimulationMode.SYNCHRONIZED, initialSlots, requesterCount, delayMillis, poolSize);
        SimulationResult cfUnsync = runSimulation(
                SimulationMode.COMPLETABLE_FUTURE_UNSYNCHRONIZED, initialSlots, requesterCount, delayMillis, poolSize);
        SimulationResult cfSync = runSimulation(
                SimulationMode.COMPLETABLE_FUTURE_SYNCHRONIZED, initialSlots, requesterCount, delayMillis, poolSize);

        String summary = String.format(
                "Thread không đồng bộ cấp %d/%d suất (còn lại %d, lost update %d); "
                        + "Thread synchronized cấp đúng %d/%d (còn lại %d). "
                        + "CompletableFuture tái sử dụng %d luồng pool thay vì tạo %d luồng Thread rời.",
                threadUnsync.grantedCount(), initialSlots, threadUnsync.finalRemainingSlots(), threadUnsync.lostUpdates(),
                threadSync.grantedCount(), initialSlots, threadSync.finalRemainingSlots(),
                cfSync.distinctWorkerThreads(), threadSync.distinctWorkerThreads()
        );

        return new ComparisonReport(
                initialSlots,
                requesterCount,
                delayMillis,
                Math.min(poolSize, requesterCount),
                threadUnsync,
                threadSync,
                cfUnsync,
                cfSync,
                summary
        );
    }

    private static SimulationResult runThreadSimulation(
            SimulationMode mode,
            int initialSlots,
            int requesterCount,
            long delayMillis
    ) {
        DownloadSlotSyncService service = new DownloadSlotSyncService(initialSlots);
        SlotAllocationEvent[] results = new SlotAllocationEvent[requesterCount];
        CountDownLatch readyGate = new CountDownLatch(requesterCount);
        CountDownLatch startGate = new CountDownLatch(1);
        CountDownLatch doneGate = new CountDownLatch(requesterCount);

        boolean useSync = mode.isSynchronizedEnabled();
        long[] startNanosRef = new long[1];

        for (int i = 0; i < requesterCount; i++) {
            final int workerId = i + 1;
            final String workerName = String.format("User-%02d", workerId);
            Thread t = new Thread(() -> {
                readyGate.countDown();
                try {
                    startGate.await();
                    results[workerId - 1] = useSync
                            ? service.attemptSynchronized(workerId, workerName, delayMillis, startNanosRef[0])
                            : service.attemptUnsynchronized(workerId, workerName, delayMillis, startNanosRef[0]);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    results[workerId - 1] = new SlotAllocationEvent(
                            workerId, workerName, Thread.currentThread().getName(), false, 0, 0, 0, "Bị gián đoạn");
                } finally {
                    doneGate.countDown();
                }
            }, String.format("CineVault-Thread-%02d", workerId));
            t.setDaemon(true);
            t.start();
        }

        try {
            readyGate.await(10, TimeUnit.SECONDS);
            startNanosRef[0] = System.nanoTime();
            startGate.countDown();
            if (!doneGate.await(60, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Simulation timed out waiting for worker threads");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Simulation interrupted", e);
        }

        long durationMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanosRef[0]));
        return buildResult(mode, initialSlots, requesterCount, delayMillis, requesterCount, service.availableSlots, results, durationMs);
    }

    private static SimulationResult runCompletableFutureSimulation(
            SimulationMode mode,
            int initialSlots,
            int requesterCount,
            long delayMillis,
            int poolSize
    ) {
        int effectivePoolSize = Math.min(poolSize, requesterCount);
        DownloadSlotSyncService service = new DownloadSlotSyncService(initialSlots);
        SlotAllocationEvent[] results = new SlotAllocationEvent[requesterCount];
        boolean useSync = mode.isSynchronizedEnabled();

        AtomicInteger threadSeq = new AtomicInteger(1);
        ThreadFactory factory = runnable -> {
            Thread t = new Thread(runnable, String.format("CineVault-CFPool-%02d", threadSeq.getAndIncrement()));
            t.setDaemon(true);
            return t;
        };

        ExecutorService executor = Executors.newFixedThreadPool(effectivePoolSize, factory);
        long startNanos = System.nanoTime();
        try {
            CompletableFuture<?>[] futures = new CompletableFuture<?>[requesterCount];
            for (int i = 0; i < requesterCount; i++) {
                final int workerId = i + 1;
                final String workerName = String.format("AsyncTask-%02d", workerId);
                futures[i] = CompletableFuture.runAsync(() -> {
                    results[workerId - 1] = useSync
                            ? service.attemptSynchronized(workerId, workerName, delayMillis, startNanos)
                            : service.attemptUnsynchronized(workerId, workerName, delayMillis, startNanos);
                }, executor);
            }
            CompletableFuture.allOf(futures).join();
        } finally {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                executor.shutdownNow();
            }
        }

        long durationMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
        return buildResult(mode, initialSlots, requesterCount, delayMillis, effectivePoolSize, service.availableSlots, results, durationMs);
    }

    private static SimulationResult buildResult(
            SimulationMode mode,
            int initialSlots,
            int requesterCount,
            long delayMillis,
            int poolSize,
            int finalRemainingSlots,
            SlotAllocationEvent[] rawEvents,
            long durationMs
    ) {
        int grantedCount = 0;
        int rejectedCount = 0;
        Set<String> threadNames = new HashSet<>();
        List<SlotAllocationEvent> events = new ArrayList<>(rawEvents.length);

        for (SlotAllocationEvent event : rawEvents) {
            if (event == null) {
                continue;
            }
            events.add(event);
            threadNames.add(event.threadName());
            if (event.granted()) {
                grantedCount++;
            } else {
                rejectedCount++;
            }
        }

        int expectedRemaining = Math.max(0, initialSlots - requesterCount);
        int oversoldCount = Math.max(0, grantedCount - initialSlots);
        int actualDecrements = initialSlots - finalRemainingSlots;
        int lostUpdates = Math.abs(grantedCount - actualDecrements);
        boolean raceDetected = grantedCount > initialSlots
                || finalRemainingSlots < 0
                || finalRemainingSlots != expectedRemaining
                || lostUpdates != 0;

        double throughput = Math.round((requesterCount * 1000.0 / durationMs) * 100.0) / 100.0;

        return new SimulationResult(
                mode,
                initialSlots,
                requesterCount,
                delayMillis,
                poolSize,
                finalRemainingSlots,
                expectedRemaining,
                grantedCount,
                rejectedCount,
                oversoldCount,
                lostUpdates,
                raceDetected,
                threadNames.size(),
                durationMs,
                throughput,
                Collections.unmodifiableList(events)
        );
    }

    private static void validateParams(int initialSlots, int requesterCount, long delayMillis, int poolSize) {
        if (initialSlots < 0 || initialSlots > MAX_INITIAL_SLOTS) {
            throw new IllegalArgumentException("initialSlots must be between 0 and " + MAX_INITIAL_SLOTS);
        }
        if (requesterCount < 1 || requesterCount > MAX_REQUESTER_COUNT) {
            throw new IllegalArgumentException("requesterCount must be between 1 and " + MAX_REQUESTER_COUNT);
        }
        if (delayMillis < 0 || delayMillis > MAX_DELAY_MILLIS) {
            throw new IllegalArgumentException("delayMillis must be between 0 and " + MAX_DELAY_MILLIS);
        }
        if (poolSize < 1 || poolSize > MAX_POOL_SIZE) {
            throw new IllegalArgumentException("poolSize must be between 1 and " + MAX_POOL_SIZE);
        }
    }

    private static void sleepQuietly(long millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public static void main(String[] args) {
        ComparisonReport report = compareAllModes(
                DEFAULT_INITIAL_SLOTS, DEFAULT_REQUESTER_COUNT, DEFAULT_DELAY_MILLIS, DEFAULT_POOL_SIZE);

        System.out.println("=== CINEVAULT TRANSFER - MODULE 3: DOWNLOAD SLOTS SYNCHRONIZATION ===");
        System.out.printf("Suất mở: %d | Người tải đồng thời: %d | Độ trễ: %dms | CF Pool: %d%n%n",
                report.initialSlots(), report.requesterCount(), report.delayMillis(), report.poolSize());

        printSummary(report.threadUnsynchronized());
        printSummary(report.threadSynchronized());
        printSummary(report.completableFutureUnsynchronized());
        printSummary(report.completableFutureSynchronized());

        System.out.println("\nNhận xét: " + report.summaryNote());
    }

    private static void printSummary(SimulationResult r) {
        System.out.printf("%-38s | Còn lại: %3d (kỳ vọng %d) | Cấp: %2d | Từ chối: %2d | Vượt: %2d | LostUpdate: %2d | Threads: %2d | %4dms | Race: %s%n",
                r.mode().getDisplayName(),
                r.finalRemainingSlots(),
                r.expectedRemainingSlots(),
                r.grantedCount(),
                r.rejectedCount(),
                r.oversoldCount(),
                r.lostUpdates(),
                r.distinctWorkerThreads(),
                r.durationMs(),
                r.raceConditionDetected() ? "CÓ" : "KHÔNG");
    }
}
