package io.github.sandman92.backgroundtransfer;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.io.IOException;
import java.net.URL;
import java.net.URLConnection;

/** {@link Connections} from the system's {@link ConnectivityManager}. */
final class DeviceConnections implements Connections {

    private final ConnectivityManager cm;

    DeviceConnections(Context context) {
        cm = context.getApplicationContext().getSystemService(ConnectivityManager.class);
    }

    /** The default network if it is allowed, or null. Read afresh for every request. */
    private Network allowedNetwork() {
        if (cm == null) return null;
        Network network = cm.getActiveNetwork();
        if (network == null) return null;
        NetworkCapabilities caps = cm.getNetworkCapabilities(network);
        if (caps == null) return null;
        boolean ok =
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        return ok ? network : null;
    }

    @Override
    public boolean allowed() {
        return allowedNetwork() != null;
    }

    @Override
    public boolean connected() {
        return cm != null && cm.getActiveNetwork() != null;
    }

    @Override
    public URLConnection openAllowed(URL url) throws IOException {
        Network network = allowedNetwork();
        if (network == null) throw new NoAllowedConnection();
        // Bound to that network: when it goes, the socket fails instead of moving to mobile data.
        return network.openConnection(url);
    }
}
