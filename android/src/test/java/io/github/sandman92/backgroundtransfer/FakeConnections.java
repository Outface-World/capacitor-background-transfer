package io.github.sandman92.backgroundtransfer;

import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;
import java.util.concurrent.atomic.AtomicInteger;

/** {@link Connections} a test turns on and off: allowed (unmetered) and connected at first. */
final class FakeConnections implements Connections {

    volatile boolean allowed = true;
    volatile boolean connected = true;
    /** Requests refused for want of an allowed connection. */
    final AtomicInteger refused = new AtomicInteger();
    /** Requests opened on the allowed connection. */
    final AtomicInteger opened = new AtomicInteger();

    @Override
    public boolean allowed() {
        return allowed;
    }

    @Override
    public boolean connected() {
        return connected;
    }

    @Override
    public URLConnection openAllowed(URL url) throws IOException {
        if (!allowed) {
            refused.incrementAndGet();
            throw new NoAllowedConnection();
        }
        opened.incrementAndGet();
        return url.openConnection();
    }
}
