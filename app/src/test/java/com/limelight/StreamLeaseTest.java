package com.limelight;

import org.junit.Test;
import static org.junit.Assert.*;

public class StreamLeaseTest {
    @Test public void noSessionCannotQuit() {
        StreamLease lease = new StreamLease();
        assertFalse(lease.beginQuit(0));
        assertFalse(lease.release(0, false));
    }

    @Test public void explicitDisconnectLeavesNoQuitOwner() {
        StreamLease lease = new StreamLease();
        long id = lease.begin();
        assertTrue(lease.release(id, false));
        assertFalse(lease.beginQuit(id));
    }

    @Test public void taskRemovalRetainsServiceUntilCancelCompletes() {
        StreamLease lease = new StreamLease();
        long id = lease.begin();
        assertTrue(lease.owns(id));
        assertTrue(lease.beginQuit(id));
        assertFalse(lease.beginQuit(id));
        assertFalse(lease.release(id, false));
        assertTrue(lease.release(id, true));
        assertFalse(lease.owns(id));
    }

    @Test public void previousCallbackCannotStopNewStream() {
        StreamLease lease = new StreamLease();
        long old = lease.begin();
        assertTrue(lease.beginQuit(old));
        long current = lease.begin();
        assertFalse(lease.release(old, true));
        assertFalse(lease.beginQuit(old));
        assertTrue(lease.owns(current));
        assertTrue(lease.beginQuit(current));
    }
}
