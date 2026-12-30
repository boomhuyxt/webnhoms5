package com.cinevault.cau3;

import com.cinevault.cau3.DownloadSlotSyncService.ComparisonReport;
import com.cinevault.cau3.DownloadSlotSyncService.SimulationMode;
import com.cinevault.cau3.DownloadSlotSyncService.SimulationResult;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DownloadSlotSyncServiceTest {

    @Test
    void movieSlotIsReturnedOnlyOnce() {
        var slots = new DownloadSlotSyncService(1);
        assertTrue(slots.tryAcquireSynchronized(0));
        assertFalse(slots.tryAcquireSynchronized(0));
        slots.release();
        assertThrows(IllegalStateException.class, slots::release);
        assertTrue(slots.tryAcquireSynchronized(0));
    }

    @Test
    void synchronizedModeNeverOversells() {
        for (int run = 0; run < 3; run++) {
            SimulationResult result = DownloadSlotSyncService.runSimulation(
                    SimulationMode.SYNCHRONIZED, 10, 50, 5L, 16);

            assertEquals(0, result.finalRemainingSlots());
            assertEquals(10, result.grantedCount());
            assertEquals(40, result.rejectedCount());
            assertEquals(0, result.oversoldCount());
            assertEquals(0, result.lostUpdates());
            assertEquals(50, result.distinctWorkerThreads());
            assertFalse(result.raceConditionDetected());
            assertEquals(50, result.events().size());
        }
    }

    @Test
    void unsynchronizedModeTriggersRaceCondition() {
        boolean detected = false;
        for (int attempt = 0; attempt < 3 && !detected; attempt++) {
            SimulationResult result = DownloadSlotSyncService.runSimulation(
                    SimulationMode.UNSYNCHRONIZED, 10, 50, 5L, 16);
            if (result.raceConditionDetected()
                    && (result.finalRemainingSlots() < 0 || result.grantedCount() > 10)) {
                detected = true;
            }
        }
        assertTrue(detected, "Expected unsynchronized mode to demonstrate race condition");
    }

    @Test
    void completableFutureModeReusesPoolAndRespectsSynchronization() {
        SimulationResult result = DownloadSlotSyncService.runSimulation(
                SimulationMode.COMPLETABLE_FUTURE_SYNCHRONIZED, 10, 50, 5L, 8);

        assertEquals(0, result.finalRemainingSlots());
        assertEquals(10, result.grantedCount());
        assertEquals(40, result.rejectedCount());
        assertEquals(0, result.oversoldCount());
        assertEquals(0, result.lostUpdates());
        assertTrue(result.distinctWorkerThreads() <= 8,
                "Expected CompletableFuture pool to reuse at most 8 threads, got " + result.distinctWorkerThreads());
        assertFalse(result.raceConditionDetected());
    }

    @Test
    void compareAllModesReturnsCompleteReport() {
        ComparisonReport report = DownloadSlotSyncService.compareAllModes(10, 50, 5L, 12);

        assertEquals(0, report.threadSynchronized().finalRemainingSlots());
        assertEquals(0, report.completableFutureSynchronized().finalRemainingSlots());
        assertTrue(report.completableFutureSynchronized().distinctWorkerThreads() <= 12);
        assertFalse(report.summaryNote().isBlank());
    }

    @Test
    void invalidParametersThrowIllegalArgumentException() {
        assertThrows(IllegalArgumentException.class,
                () -> DownloadSlotSyncService.runSimulation(SimulationMode.SYNCHRONIZED, -1, 10, 5, 4));
        assertThrows(IllegalArgumentException.class,
                () -> DownloadSlotSyncService.runSimulation(SimulationMode.SYNCHRONIZED, 10, 0, 5, 4));
        assertThrows(IllegalArgumentException.class,
                () -> DownloadSlotSyncService.runSimulation(SimulationMode.SYNCHRONIZED, 10, 10, 5, 0));
    }
}
