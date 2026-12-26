package io.github.sandman92.backgroundtransfer;

import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;

/**
 * The connections a {@code wifiOnly} transfer may use: an allowed one is the device's default
 * network when the system counts it as not metered, so Ethernet counts and a Wi-Fi network
 * marked as metered doesn't. {@link DeviceConnections} on a device, fakes in the tests.
 */
interface Connections {
    /** Whether the device's default network is an allowed one now. */
    boolean allowed();

    /** Whether the device has a default network of any kind now. */
    boolean connected();

    /**
     * Opens {@code url} bound to the allowed network, so it never moves to another one; throws
     * {@link NoAllowedConnection} without sending anything when there is none.
     */
    URLConnection openAllowed(URL url) throws IOException;

    /** No allowed connection: nothing of a {@code wifiOnly} transfer may be sent now. */
    final class NoAllowedConnection extends IOException {

        NoAllowedConnection() {
            super("no unmetered connection (wifiOnly)");
        }
    }

    /** Whether {@code e} comes from a request refused for want of an allowed connection: trying again at once refuses it again. */
    static boolean refused(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) if (t instanceof NoAllowedConnection) return true;
        return false;
    }
}
