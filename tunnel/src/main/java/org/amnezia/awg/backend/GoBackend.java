/*
 * Copyright © 2017-2023 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package org.amnezia.awg.backend;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.system.OsConstants;
import android.util.Log;

import org.amnezia.awg.backend.BackendException.Reason;
import org.amnezia.awg.backend.Tunnel.State;
import org.amnezia.awg.util.SharedLibraryLoader;
import org.amnezia.awg.config.Config;
import org.amnezia.awg.config.InetEndpoint;
import org.amnezia.awg.config.InetNetwork;
import org.amnezia.awg.config.Peer;
import org.amnezia.awg.crypto.Key;
import org.amnezia.awg.crypto.KeyFormatException;
import org.amnezia.awg.util.NonNullForAll;

import java.net.InetAddress;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import androidx.annotation.Nullable;
import androidx.collection.ArraySet;

import static org.amnezia.awg.GoBackend.*;

/**
 * Implementation of {@link Backend} that uses the amneziawg-go userspace implementation to provide
 * AmneziaWG tunnels.
 */
@NonNullForAll
public final class GoBackend implements Backend {
    private static final int DNS_RESOLUTION_RETRIES = 10;
    private static final String TAG = "AmneziaWG/GoBackend";
    @Nullable private static AlwaysOnCallback alwaysOnCallback;
    @Nullable private static volatile AppRouting appRouting;
    private static GhettoCompletableFuture<VpnService> vpnService = new GhettoCompletableFuture<>();
    private final Context context;
    @Nullable private Config currentConfig;
    @Nullable private Tunnel currentTunnel;
    private int currentTunnelHandle = -1;
    @Nullable private Thread statusThread;
    @Nullable private StatusCallback statusCallback;
    /** The interface that cuts apps off while no tunnel is up ("block when disconnected"), or null. */
    private final AtomicReference<ParcelFileDescriptor> blockingTun = new AtomicReference<>();
    /** What {@link #blockingTun} was built from, to skip rebuilding an identical one. */
    private volatile String blockingKey = "";

    /**
     * Public constructor for GoBackend.
     *
     * @param context An Android {@link Context}
     */
    public GoBackend(final Context context) {
        SharedLibraryLoader.loadSharedLibrary(context, "wg-go");
        this.context = context;
    }

    /**
     * Set a {@link AlwaysOnCallback} to be invoked when {@link VpnService} is started by the
     * system's Always-On VPN mode.
     *
     * @param cb Callback to be invoked
     */
    public static void setAlwaysOnCallback(final AlwaysOnCallback cb) {
        alwaysOnCallback = cb;
    }



    /**
     * Method to get the names of running tunnels.
     *
     * @return A set of string values denoting names of running tunnels.
     */
    @Override
    public Set<String> getRunningTunnelNames() {
        if (currentTunnel != null) {
            final Set<String> runningTunnels = new ArraySet<>();
            runningTunnels.add(currentTunnel.getName());
            return runningTunnels;
        }
        return Collections.emptySet();
    }

    /**
     * Get the associated {@link State} for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to examine the state of.
     * @return {@link State} associated with the given tunnel.
     */
    @Override
    public State getState(final Tunnel tunnel) {
        return currentTunnel == tunnel ? State.UP : State.DOWN;
    }

    /**
     * Get the associated {@link Statistics} for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to retrieve statistics for.
     * @return {@link Statistics} associated with the given tunnel.
     */
    @Override
    public Statistics getStatistics(final Tunnel tunnel) {
        final Statistics stats = new Statistics();
        if (tunnel != currentTunnel || currentTunnelHandle == -1)
            return stats;
        final String config = awgGetConfig(currentTunnelHandle);
        if (config == null)
            return stats;
        Key key = null;
        long rx = 0;
        long tx = 0;
        long latestHandshakeMSec = 0;
        for (final String line : config.split("\\n")) {
            if (line.startsWith("public_key=")) {
                if (key != null)
                    stats.add(key, rx, tx, latestHandshakeMSec);
                rx = 0;
                tx = 0;
                latestHandshakeMSec = 0;
                try {
                    key = Key.fromHex(line.substring(11));
                } catch (final KeyFormatException ignored) {
                    key = null;
                }
            } else if (line.startsWith("rx_bytes=")) {
                if (key == null)
                    continue;
                try {
                    rx = Long.parseLong(line.substring(9));
                } catch (final NumberFormatException ignored) {
                    rx = 0;
                }
            } else if (line.startsWith("tx_bytes=")) {
                if (key == null)
                    continue;
                try {
                    tx = Long.parseLong(line.substring(9));
                } catch (final NumberFormatException ignored) {
                    tx = 0;
                }
            } else if (line.startsWith("last_handshake_time_sec=")) {
                if (key == null)
                    continue;
                try {
                    latestHandshakeMSec += Long.parseLong(line.substring(24)) * 1000;
                } catch (final NumberFormatException ignored) {
                    latestHandshakeMSec = 0;
                }
            } else if (line.startsWith("last_handshake_time_nsec=")) {
                if (key == null)
                    continue;
                try {
                    latestHandshakeMSec += Long.parseLong(line.substring(25)) / 1000000;
                } catch (final NumberFormatException ignored) {
                    latestHandshakeMSec = 0;
                }
            }
        }
        if (key != null)
            stats.add(key, rx, tx, latestHandshakeMSec);
        return stats;
    }


    /**
     * Get the last handshake time for a given {@link Tunnel}.
     *
     * @param tunnel The tunnel to retrieve the last handshake time for.
     * @return Last handshake time in seconds (>=0), -1 if no handshake found, -2 on error, -3 if tunnel not active.
     */
    @Override
    public long getLastHandshake(final Tunnel tunnel) {
        if (tunnel != currentTunnel || currentTunnelHandle == -1)
            return -3; // Tunnel not active
        final String config = awgGetConfig(currentTunnelHandle);
        if (config == null) {
            Log.e(TAG, "Failed to get tunnel config");
            return -2;
        }

        for (final String line : config.split("\\n")) {
            if (line.startsWith("last_handshake_time_sec=")) {
                try {
                    return Long.parseLong(line.substring(24));
                } catch (final NumberFormatException ignored) {
                    Log.e(TAG, "Failed to parse last_handshake_time_sec");
                    return -2;
                }
            }
        }

        Log.e(TAG, "Failed to get last_handshake_time_sec");
        return -1;
    }

    /**
     * Set a callback to be notified when connection status changes.
     *
     * @param callback The callback to invoke on status change
     */
    public void setStatusCallback(@Nullable final StatusCallback callback) {
        this.statusCallback = callback;
    }

    /**
     * Launch a background thread to poll handshake status and determine connection state.
     * This is called after tunnel creation to wait for the first successful handshake.
     */
    private void launchStatusJob() {
        stopStatusJob();
        Log.d(TAG, "Launch status job");
        statusThread = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                final long lastHandshake = getLastHandshake(currentTunnel);

                // Check if tunnel is no longer active (race condition protection)
                if (lastHandshake == -3L) {
                    Log.d(TAG, "Tunnel is no longer active, stopping status job");
                    break;
                }

                // 0 means no handshake yet, wait and retry
                if (lastHandshake == 0L) {
                    try {
                        Thread.sleep(1000);
                    } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    continue;
                }

                // Only positive handshake time indicates successful connection
                // -1 may be returned if unable to parse output (doesn't mean no connection)
                // -2 indicates command execution error (also doesn't mean no connection)
                if (lastHandshake > 0L) {
                    if (statusCallback != null) {
                        statusCallback.onStatusChanged(true);
                    }
                    break;
                }

                // For -1 or -2, retry after delay instead of reporting disconnected
                try {
                    Thread.sleep(1000);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            statusThread = null;
        }, "StatusJob");
        statusThread.start();
    }

    /**
     * Stop the status polling thread if running.
     */
    private void stopStatusJob() {
        if (statusThread != null) {
            statusThread.interrupt();
            statusThread = null;
        }
    }

    /**
     * Get the version of the underlying amneziawg-go library.
     *
     * @return {@link String} value of the version of the amneziawg-go library.
     */
    @Override
    public String getVersion() {
        return awgVersion();
    }

    /**
     * Change the state of a given {@link Tunnel}, optionally applying a given {@link Config}.
     *
     * @param tunnel The tunnel to control the state of.
     * @param state  The new state for this tunnel. Must be {@code UP}, {@code DOWN}, or
     *               {@code TOGGLE}.
     * @param config The configuration for this tunnel, may be null if state is {@code DOWN}.
     * @return {@link State} of the tunnel after state changes are applied.
     * @throws Exception Exception raised while changing tunnel state.
     */
    @Override
    public synchronized State setState(final Tunnel tunnel, State state, @Nullable final Config config) throws Exception {
        final State originalState = getState(tunnel);

        if (state == State.TOGGLE)
            state = originalState == State.UP ? State.DOWN : State.UP;
        if (state == originalState && tunnel == currentTunnel && config == currentConfig)
            return originalState;
        if (state == State.UP) {
            final Config originalConfig = currentConfig;
            final Tunnel originalTunnel = currentTunnel;
            if (currentTunnel != null)
                setStateInternal(currentTunnel, null, State.DOWN);
            try {
                setStateInternal(tunnel, config, state);
            } catch (final Exception e) {
                try {
                    if (originalTunnel != null)
                        setStateInternal(originalTunnel, originalConfig, State.UP);
                } finally {
                    // A failed start may have replaced the blocking interface: put it back.
                    if (currentTunnel == null && blockingTun.get() == null)
                        holdBlocking();
                }
                throw e;
            }
        } else if (state == State.DOWN && tunnel == currentTunnel) {
            setStateInternal(tunnel, null, State.DOWN);
        }
        return getState(tunnel);
    }

    private void setStateInternal(final Tunnel tunnel, @Nullable final Config config, final State state)
            throws Exception {
        Log.i(TAG, "Bringing tunnel " + tunnel.getName() + ' ' + state);

        if (state == State.UP) {
            if (config == null)
                throw new BackendException(Reason.TUNNEL_MISSING_CONFIG);

            if (VpnService.prepare(context) != null)
                throw new BackendException(Reason.VPN_NOT_AUTHORIZED);

            final VpnService service = startVpnService();

            if (currentTunnelHandle != -1) {
                Log.w(TAG, "Tunnel already up");
                return;
            }


            dnsRetry: for (int i = 0; i < DNS_RESOLUTION_RETRIES; ++i) {
                // Pre-resolve IPs so they're cached when building the userspace string
                for (final Peer peer : config.getPeers()) {
                    final InetEndpoint ep = peer.getEndpoint().orElse(null);
                    if (ep == null)
                        continue;
                    if (ep.getResolved().orElse(null) == null) {
                        if (i < DNS_RESOLUTION_RETRIES - 1) {
                            Log.w(TAG, "DNS host \"" + ep.getHost() + "\" failed to resolve; trying again");
                            Thread.sleep(1000);
                            continue dnsRetry;
                        } else
                            throw new BackendException(Reason.DNS_RESOLUTION_FAILURE, ep.getHost());
                    }
                }
                break;
            }

            // Build config
            final String goConfig = config.toAwgUserspaceString();

            // Create the vpn tunnel with android API
            final VpnService.Builder builder = service.getBuilder();
            builder.setSession(tunnel.getName());

            final AppRouting routing = appRouting;
            final int[] blockedUids;
            if (routing != null) {
                blockedUids = applyAppRouting(builder, routing);
            } else {
                blockedUids = new int[0];
                for (final String excludedApplication : config.getInterface().getExcludedApplications())
                    builder.addDisallowedApplication(excludedApplication);

                for (final String includedApplication : config.getInterface().getIncludedApplications())
                    builder.addAllowedApplication(includedApplication);
            }
            setConnectivityManager(context.getSystemService(android.net.ConnectivityManager.class));
            awgSetBlockedUids(blockedUids);
            setProtector(service);
            final String sites = routing != null ? routing.siteRouting() : null;
            if (sites != null) {
                final StringBuilder conf = new StringBuilder(sites);
                for (final InetAddress addr : config.getInterface().getDnsServers())
                    conf.append("\ndns ").append(addr.getHostAddress());
                final String problem = awgSetSiteRouting(conf.toString());
                if (problem != null)
                    Log.w(TAG, "Site routing: " + problem);
            } else {
                awgSetSiteRouting(null);
            }

            for (final InetNetwork addr : config.getInterface().getAddresses())
                builder.addAddress(addr.getAddress(), addr.getMask());

            for (final InetAddress addr : config.getInterface().getDnsServers())
                builder.addDnsServer(addr.getHostAddress());

            for (final String dnsSearchDomain : config.getInterface().getDnsSearchDomains())
                builder.addSearchDomain(dnsSearchDomain);

            boolean sawDefaultRoute = false;
            final java.util.List<LocalNetworkRoutes.Route> routes = new java.util.ArrayList<>();
            for (final Peer peer : config.getPeers()) {
                for (final InetNetwork addr : peer.getAllowedIps()) {
                    if (addr.getMask() == 0)
                        sawDefaultRoute = true;
                    routes.add(new LocalNetworkRoutes.Route(addr.getAddress().getAddress(), addr.getMask()));
                }
            }
            final boolean allowLocal = routing != null && routing.allowLocalNetwork();
            if (allowLocal) {
                final java.util.List<LocalNetworkRoutes.Route> keep = new java.util.ArrayList<>();
                for (final InetNetwork addr : config.getInterface().getAddresses())
                    keep.add(new LocalNetworkRoutes.Route(addr.getAddress().getAddress(), addr.getMask()));
                for (final InetAddress addr : config.getInterface().getDnsServers())
                    keep.add(new LocalNetworkRoutes.Route(addr.getAddress(), addr.getAddress().length * 8));
                final java.util.List<LocalNetworkRoutes.Route> cut = LocalNetworkRoutes.withoutLocal(routes, keep);
                Log.i(TAG, "Local network allowed: " + routes.size() + " routes became " + cut.size());
                routes.clear();
                routes.addAll(cut);
            }
            for (final LocalNetworkRoutes.Route r : routes)
                builder.addRoute(r.inetAddress(), r.prefix);

            // "Kill-switch" semantics
            if (!(sawDefaultRoute && config.getPeers().size() == 1)) {
                builder.allowFamily(OsConstants.AF_INET);
                builder.allowFamily(OsConstants.AF_INET6);
            }

            builder.setMtu(config.getInterface().getMtu().orElse(1280));

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                builder.setMetered(false);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                service.setUnderlyingNetworks(null);

            builder.setBlocking(true);
            try (final ParcelFileDescriptor tun = builder.establish()) {
                if (tun == null)
                    throw new BackendException(Reason.TUN_CREATION_ERROR);
                // The tunnel's interface has taken over from the blocking one, if any; nothing leaked in between.
                closeBlocking();
                Log.d(TAG, "Go backend " + awgVersion());
                currentTunnelHandle = awgTurnOn(tunnel.getName(), tun.detachFd(), goConfig);
            }
            if (currentTunnelHandle < 0)
                throw new BackendException(Reason.GO_ACTIVATION_ERROR_CODE, currentTunnelHandle);

            currentTunnel = tunnel;
            currentConfig = config;

            service.protect(awgGetSocketV4(currentTunnelHandle));
            service.protect(awgGetSocketV6(currentTunnelHandle));

            launchStatusJob();
        } else {
            if (currentTunnelHandle == -1) {
                Log.w(TAG, "Tunnel already down");
                return;
            }
            stopStatusJob();
            int handleToClose = currentTunnelHandle;
            currentTunnel = null;
            currentTunnelHandle = -1;
            currentConfig = null;
            // Bring the blocking interface up before the tunnel's goes, so apps never connect directly in between.
            final boolean blocking = holdBlocking();
            awgTurnOff(handleToClose);
            if (!blocking) {
                try {
                    vpnService.get(0, TimeUnit.NANOSECONDS).stopSelf();
                } catch (final TimeoutException ignored) { }
            }
        }

        tunnel.onStateChange(state);
    }

    private VpnService startVpnService() throws Exception {
        if (!vpnService.isDone()) {
            Log.d(TAG, "Requesting to start VpnService");
            context.startService(new Intent(context, VpnService.class));
        }
        final VpnService service;
        try {
            service = vpnService.get(2, TimeUnit.SECONDS);
        } catch (final TimeoutException e) {
            final Exception be = new BackendException(Reason.UNABLE_TO_START_VPN);
            be.initCause(e);
            throw be;
        }
        service.setOwner(this);
        return service;
    }

    /**
     * Applies "block internet when no tunnel is connected" after its settings changed or when the app starts:
     * with no tunnel up, brings the blocking interface up, rebuilds it or closes it. Does nothing while a
     * tunnel is up (the tunnel going down applies it). Never asks for VPN permission.
     */
    public synchronized void refreshBlocking() {
        if (currentTunnel != null)
            return;
        if (!holdBlocking() && closeBlocking()) {
            try {
                vpnService.get(0, TimeUnit.NANOSECONDS).stopSelf();
            } catch (final Exception ignored) { }
        }
    }

    /** true when blocking is on and its interface is up (built now or kept as it was). */
    private boolean holdBlocking() {
        final AppRouting routing = appRouting;
        if (routing == null || !routing.blockWhenDisconnected())
            return false;
        if (VpnService.prepare(context) != null) {
            Log.w(TAG, "Not blocking while disconnected: VPN permission not granted");
            return false;
        }
        final boolean all = routing.blockAllWhenDisconnected();
        final java.util.TreeSet<String> apps = new java.util.TreeSet<>();
        if (!all) {
            final android.content.pm.PackageManager pm = context.getPackageManager();
            for (final String pkg : routing.appsBlockedWhenDisconnected()) {
                if (pkg.equals(context.getPackageName()))
                    continue;
                try {
                    pm.getApplicationInfo(pkg, 0);
                    apps.add(pkg);
                } catch (final android.content.pm.PackageManager.NameNotFoundException ignored) {
                }
            }
            if (apps.isEmpty())
                return false; // Android would take "no app allowed" as every app
        }
        final boolean allowLocal = routing.allowLocalNetwork();
        final String key = all + "|" + allowLocal + "|" + apps;
        if (key.equals(blockingKey) && blockingTun.get() != null)
            return true;
        try {
            final VpnService service = startVpnService();
            final VpnService.Builder builder = service.getBuilder();
            builder.setSession(routing.blockingSessionName(all));
            if (all)
                builder.addDisallowedApplication(context.getPackageName());
            else
                for (final String pkg : apps)
                    builder.addAllowedApplication(pkg);
            // Addresses from the documentation ranges: nothing behind them, nothing on a real network.
            builder.addAddress("192.0.2.1", 32);
            builder.addAddress("2001:db8::1", 128);
            // Name lookups go into the interface too, so they fail instead of going out.
            builder.addDnsServer("192.0.2.1");
            final java.util.List<LocalNetworkRoutes.Route> routes = new java.util.ArrayList<>();
            routes.add(LocalNetworkRoutes.parse("0.0.0.0/0"));
            routes.add(LocalNetworkRoutes.parse("::/0"));
            for (final LocalNetworkRoutes.Route r : allowLocal
                    ? LocalNetworkRoutes.withoutLocal(routes, Collections.emptyList()) : routes)
                builder.addRoute(r.inetAddress(), r.prefix);
            builder.setMtu(1280);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                builder.setMetered(false);
            // Packets are never read: the kernel drops them once its small queue is full, without holding
            // on to the senders' buffers, so nothing waits on this interface.
            final ParcelFileDescriptor tun = builder.establish();
            if (tun == null)
                return false;
            final ParcelFileDescriptor old = blockingTun.getAndSet(tun);
            blockingKey = key;
            if (old != null)
                closeQuietly(old); // after the new interface took over
            Log.i(TAG, "Blocking while disconnected: " + (all ? "all apps" : apps.size() + " apps")
                    + (allowLocal ? ", local network allowed" : ""));
            return true;
        } catch (final Exception e) {
            Log.e(TAG, "Could not block while disconnected", e);
            return false;
        }
    }

    /** Closes the blocking interface; true if there was one. */
    private boolean closeBlocking() {
        final ParcelFileDescriptor old = blockingTun.getAndSet(null);
        blockingKey = "";
        if (old == null)
            return false;
        closeQuietly(old);
        Log.i(TAG, "Blocking interface closed");
        return true;
    }

    private static void closeQuietly(final ParcelFileDescriptor pfd) {
        try {
            pfd.close();
        } catch (final java.io.IOException ignored) {
        }
    }

    /**
     * Which apps use the tunnel, set once by the app for all tunnels. When set, it replaces the
     * per-tunnel IncludedApplications / ExcludedApplications.
     */
    public interface AppRouting {
        /** true: only {@link #chosenApps()} use the tunnel. false: every app except {@link #chosenApps()} does. */
        boolean onlyChosenApps();

        Set<String> chosenApps();

        /** Apps that get no internet at all while a tunnel is on; empty when blocking is off. */
        Set<String> blockedApps();

        /** true: devices on the local network (private, link-local and multicast addresses) are reached directly. */
        boolean allowLocalNetwork();

        /** true: while no tunnel is up, apps get no internet (all of them, or {@link #appsBlockedWhenDisconnected()}). */
        boolean blockWhenDisconnected();

        /** true: every app but this one is blocked while disconnected; false: only {@link #appsBlockedWhenDisconnected()}. */
        boolean blockAllWhenDisconnected();

        Set<String> appsBlockedWhenDisconnected();

        /** What Android shows as the name of the blocking connection. */
        String blockingSessionName(boolean allApps);

        /**
         * Which sites connect directly or use the tunnel, as lines for the tunnel ("mode except|only",
         * "china &lt;file&gt;", "site &lt;domain&gt;"); null when every site follows its app.
         */
        @Nullable
        String siteRouting();
    }

    public static void setAppRouting(@Nullable final AppRouting routing) {
        appRouting = routing;
    }

    /** Sets which apps enter the tunnel and returns the uids of the blocked apps. */
    private int[] applyAppRouting(final android.net.VpnService.Builder builder, final AppRouting routing) {
        final android.content.pm.PackageManager pm = context.getPackageManager();
        // Blocked apps must enter the tunnel, where their packets are dropped (see appblock.go).
        final java.util.LinkedHashMap<String, Integer> blocked = new java.util.LinkedHashMap<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            for (final String pkg : routing.blockedApps()) {
                try {
                    blocked.put(pkg, pm.getApplicationInfo(pkg, 0).uid);
                } catch (final android.content.pm.PackageManager.NameNotFoundException ignored) {
                }
            }
        }
        if (routing.onlyChosenApps()) {
            final java.util.LinkedHashSet<String> allowed = new java.util.LinkedHashSet<>(routing.chosenApps());
            allowed.addAll(blocked.keySet());
            boolean any = false;
            for (final String pkg : allowed) {
                try {
                    builder.addAllowedApplication(pkg);
                    any = true;
                } catch (final android.content.pm.PackageManager.NameNotFoundException ignored) {
                }
            }
            // With no app allowed, Android would send every app through the tunnel: keep it to this app instead.
            if (!any) {
                try {
                    builder.addAllowedApplication(context.getPackageName());
                } catch (final android.content.pm.PackageManager.NameNotFoundException ignored) {
                }
            }
        } else {
            for (final String pkg : routing.chosenApps()) {
                if (blocked.containsKey(pkg))
                    continue;
                try {
                    builder.addDisallowedApplication(pkg);
                } catch (final android.content.pm.PackageManager.NameNotFoundException ignored) {
                }
            }
        }
        final int[] uids = new int[blocked.size()];
        int i = 0;
        for (final int uid : blocked.values())
            uids[i++] = uid;
        Log.i(TAG, "App routing: " + (routing.onlyChosenApps() ? "only chosen" : "all except chosen")
                + ", " + routing.chosenApps().size() + " chosen, " + uids.length + " blocked");
        return uids;
    }

    /**
     * Callback for {@link GoBackend} that is invoked when {@link VpnService} is started by the
     * system's Always-On VPN mode.
     */
    public interface AlwaysOnCallback {
        void alwaysOnTriggered();
    }

    // TODO: When we finally drop API 21 and move to API 24, delete this and replace with the ordinary CompletableFuture.
    private static final class GhettoCompletableFuture<V> {
        private final LinkedBlockingQueue<V> completion = new LinkedBlockingQueue<>(1);
        private final FutureTask<V> result = new FutureTask<>(completion::peek);

        public boolean complete(final V value) {
            final boolean offered = completion.offer(value);
            if (offered)
                result.run();
            return offered;
        }

        public V get() throws ExecutionException, InterruptedException {
            return result.get();
        }

        public V get(final long timeout, final TimeUnit unit) throws ExecutionException, InterruptedException, TimeoutException {
            return result.get(timeout, unit);
        }

        public boolean isDone() {
            return !completion.isEmpty();
        }

        public GhettoCompletableFuture<V> newIncompleteFuture() {
            return new GhettoCompletableFuture<>();
        }
    }

    /**
     * {@link android.net.VpnService} implementation for {@link GoBackend}
     */
    public static class VpnService extends android.net.VpnService {
        @Nullable private GoBackend owner;

        public Builder getBuilder() {
            return new Builder();
        }

        @Override
        public void onCreate() {
            vpnService.complete(this);
            super.onCreate();
        }

        @Override
        public void onDestroy() {
            if (owner != null) {
                owner.closeBlocking();
                final Tunnel tunnel = owner.currentTunnel;
                if (tunnel != null) {
                    if (owner.currentTunnelHandle != -1)
                        awgTurnOff(owner.currentTunnelHandle);
                    owner.currentTunnel = null;
                    owner.currentTunnelHandle = -1;
                    owner.currentConfig = null;
                    tunnel.onStateChange(State.DOWN);
                }
            }
            vpnService = vpnService.newIncompleteFuture();
            super.onDestroy();
        }

        @Override
        public int onStartCommand(@Nullable final Intent intent, final int flags, final int startId) {
            vpnService.complete(this);
            if (intent == null || intent.getComponent() == null || !intent.getComponent().getPackageName().equals(getPackageName())) {
                Log.d(TAG, "Service started by Always-on VPN feature");
                if (alwaysOnCallback != null)
                    alwaysOnCallback.alwaysOnTriggered();
            }
            return super.onStartCommand(intent, flags, startId);
        }

        public void setOwner(final GoBackend owner) {
            this.owner = owner;
        }
    }
}
