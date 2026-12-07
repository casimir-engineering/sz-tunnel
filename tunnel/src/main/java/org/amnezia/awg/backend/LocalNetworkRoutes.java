/*
 * SPDX-License-Identifier: Apache-2.0
 */
package org.amnezia.awg.backend;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Takes local-network ranges (private addresses, link-local, multicast) out of the tunnel's routes, so
 * devices on the same Wi-Fi stay reachable directly. Only broad routes are cut: a route the config gives
 * inside a local range (say 10.66.0.0/24 for the tunnel's own subnet) is kept as it is.
 */
final class LocalNetworkRoutes {
    static final class Route {
        final byte[] address;
        final int prefix;

        Route(final byte[] address, final int prefix) {
            this.address = normalize(address, prefix);
            this.prefix = prefix;
        }

        InetAddress inetAddress() {
            try {
                return InetAddress.getByAddress(address);
            } catch (final UnknownHostException e) {
                throw new IllegalStateException(e);
            }
        }

        boolean contains(final Route other) {
            if (other.address.length != address.length || other.prefix < prefix)
                return false;
            return java.util.Arrays.equals(normalize(other.address, prefix), address);
        }

        @Override
        public String toString() {
            return inetAddress().getHostAddress() + "/" + prefix;
        }
    }

    private static final String[] LOCAL = {
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "169.254.0.0/16", "224.0.0.0/4", "255.255.255.255/32",
            "fc00::/7", "fe80::/10", "ff00::/8",
    };

    private LocalNetworkRoutes() {
    }

    /**
     * @param routes   the routes the config asks for
     * @param keepHere addresses that must stay in the tunnel when a route covered them (the tunnel's own
     *                 addresses and DNS servers), kept as host routes or as given
     */
    static List<Route> withoutLocal(final Collection<Route> routes, final Collection<Route> keepHere) {
        final List<Route> result = new ArrayList<>();
        for (final Route route : routes) {
            List<Route> pieces = new ArrayList<>();
            pieces.add(route);
            for (final String local : LOCAL) {
                final Route cut = parse(local);
                if (!(route.prefix < cut.prefix && route.contains(cut)))
                    continue; // the config asks for this range (or part of it) explicitly: keep it
                final List<Route> next = new ArrayList<>();
                for (final Route p : pieces) {
                    if (p.contains(cut))
                        subtract(p, cut, next);
                    else if (!cut.contains(p))
                        next.add(p);
                }
                pieces = next;
            }
            result.addAll(pieces);
        }
        for (final Route keep : keepHere) {
            if (covers(routes, keep) && !covers(result, keep))
                result.add(keep);
        }
        return result;
    }

    private static boolean covers(final Collection<Route> routes, final Route r) {
        for (final Route route : routes)
            if (route.contains(r))
                return true;
        return false;
    }

    /** Adds the parts of {@code from} outside {@code cut} to {@code out}; {@code from} contains {@code cut}. */
    private static void subtract(final Route from, final Route cut, final List<Route> out) {
        if (from.prefix >= cut.prefix)
            return; // from lies inside cut: nothing left
        for (int bit = 0; bit < 2; ++bit) {
            final byte[] half = from.address.clone();
            if (bit == 1)
                half[from.prefix / 8] |= (byte) (0x80 >>> (from.prefix % 8));
            final Route h = new Route(half, from.prefix + 1);
            if (h.contains(cut))
                subtract(h, cut, out);
            else
                out.add(h);
        }
    }

    static Route parse(final String cidr) {
        final int slash = cidr.indexOf('/');
        try {
            final InetAddress a = InetAddress.getByName(cidr.substring(0, slash));
            return new Route(a.getAddress(), Integer.parseInt(cidr.substring(slash + 1)));
        } catch (final UnknownHostException e) {
            throw new IllegalArgumentException(cidr, e);
        }
    }

    private static byte[] normalize(final byte[] address, final int prefix) {
        final byte[] out = address.clone();
        for (int i = 0; i < out.length; ++i) {
            final int bitsHere = Math.max(0, Math.min(8, prefix - i * 8));
            out[i] &= (byte) (0xff << (8 - bitsHere));
        }
        return out;
    }
}
