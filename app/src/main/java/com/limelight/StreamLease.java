package com.limelight;

/** Main-thread session ownership. A late quit must not stop a newer service. */
final class StreamLease {
    private long next, owner;
    private boolean closing;

    long begin() {
        closing = false;
        return owner = ++next;
    }

    boolean owns(long id) {
        return id != 0 && owner == id;
    }

    boolean beginQuit(long id) {
        if (!owns(id) || closing) return false;
        closing = true;
        return true;
    }

    boolean release(long id, boolean quitCompleted) {
        if (!owns(id) || (closing && !quitCompleted)) return false;
        owner = 0;
        return true;
    }
}
