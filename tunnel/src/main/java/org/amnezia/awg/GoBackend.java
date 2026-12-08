package org.amnezia.awg;

import android.net.ConnectivityManager;
import android.os.Build;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import androidx.annotation.Keep;
import androidx.annotation.Nullable;

public class GoBackend {
    @Nullable
    public static native String awgGetConfig(int handle);

    public static native int awgGetSocketV4(int handle);

    public static native int awgGetSocketV6(int handle);

    public static native void awgTurnOff(int handle);

    public static native int awgTurnOn(String ifName, int tunFd, String settings);

    public static native String awgVersion();

    /** Apps (by uid) whose connections the tunnel drops. Takes effect at the next awgTurnOn. */
    public static native void awgSetBlockedUids(int[] uids);

    /**
     * Sites that connect directly or use the tunnel (see sites.go); null or empty turns it off.
     * Takes effect at the next awgTurnOn. Returns null, or why the rules could not be read in full.
     */
    @Nullable
    public static native String awgSetSiteRouting(@Nullable String conf);

    @Nullable static volatile android.net.VpnService protector;

    public static void setProtector(@Nullable final android.net.VpnService service) {
        protector = service;
    }

    /** Called from native code: keeps a socket of the site relay outside the tunnel. */
    @Keep
    public static boolean protectSocket(final int fd) {
        final android.net.VpnService service = protector;
        return service != null && service.protect(fd);
    }

    @Nullable static volatile ConnectivityManager connectivityManager;

    public static void setConnectivityManager(@Nullable final ConnectivityManager cm) {
        connectivityManager = cm;
    }

    /**
     * Called from native code for each new connection while some apps are blocked:
     * the uid of the app that owns it, or -1 when unknown.
     */
    @Keep
    public static int ownerUid(final int protocol, final byte[] source, final int sourcePort,
                               final byte[] destination, final int destinationPort) {
        final ConnectivityManager cm = connectivityManager;
        if (cm == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
            return -1;
        try {
            return cm.getConnectionOwnerUid(protocol,
                    new InetSocketAddress(InetAddress.getByAddress(source), sourcePort),
                    new InetSocketAddress(InetAddress.getByAddress(destination), destinationPort));
        } catch (final Exception e) {
            return -1;
        }
    }
}
