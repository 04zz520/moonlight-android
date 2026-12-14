package com.limelight.nvstream;

import org.junit.Test;
import java.io.IOException;
import static org.junit.Assert.*;

public class QuitTrackerTest {
    @Test public void immediateReconnectWaitsOnlyForSameHost() throws Exception {
        String host = "host-reconnect-" + System.nanoTime();
        QuitTracker.Ticket first = QuitTracker.begin(host);
        java.util.concurrent.FutureTask<Boolean> waiter = new java.util.concurrent.FutureTask<>(() -> {
            QuitTracker.await(host);
            return true;
        });
        new Thread(waiter).start();
        try {
            QuitTracker.await(host + "-other");
            assertFalse(waiter.isDone());
        } finally {
            QuitTracker.finish(host, first, null);
        }
        assertTrue(waiter.get(3, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test public void duplicateCancelIsCoalescedAndWaiterContinues() throws Exception {
        String host = "host-success-" + System.nanoTime();
        QuitTracker.Ticket ticket = QuitTracker.begin(host);
        assertNotNull(ticket);
        assertNull(QuitTracker.begin(host));
        assertTrue(QuitTracker.isPending(host));
        QuitTracker.finish(host, ticket, null);
        QuitTracker.await(host);
        assertFalse(QuitTracker.isPending(host));
    }

    @Test public void cleanupFailureReachesWaitingConnection() {
        String host = "host-failure-" + System.nanoTime();
        QuitTracker.Ticket ticket = QuitTracker.begin(host);
        QuitTracker.finish(host, ticket, "cleanup failed");
        try {
            QuitTracker.await(host);
            fail("expected failure");
        } catch (IOException e) {
            assertEquals("cleanup failed", e.getMessage());
        }
    }
}
