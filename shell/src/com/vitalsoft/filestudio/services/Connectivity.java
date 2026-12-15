package com.vitalsoft.filestudio.services;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/**
 * A cheap local guess at "is there a network connection": some real network interface is up and has an address.
 * It sends no traffic anywhere, so it cannot tell a working internet connection from a local network without one.
 */
public final class Connectivity {
    private Connectivity() { }

    public static boolean looksOnline() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isVirtual()) {
                    continue;
                }
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (!a.isLoopbackAddress() && !a.isLinkLocalAddress() && !a.isAnyLocalAddress()) {
                        return true;
                    }
                }
            }
        } catch (java.net.SocketException | RuntimeException e) {
            // Unknown: report offline so nothing is shown on a guess.
        }
        return false;
    }
}
