/*
 * Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package net.pangolin.Pangolin.PacketTunnel;

import android.net.IpPrefix;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.system.OsConstants;
import android.util.Log;

import org.json.JSONException;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import androidx.annotation.Nullable;

/**
 * Polls for network settings changes from the Go backend and applies them to the VPN service.
 *
 * Uses a HandlerThread with THREAD_PRIORITY_FOREGROUND to ensure the polling continues
 * reliably while the VPN service is running. The VPN service itself is a foreground service,
 * which provides protection against most Android background restrictions.
 */
public class NetworkSettingsPoller {
    private static final String TAG = "NetworkSettingsPoller";
    private static final long POLL_INTERVAL_MS = 500;
    private static final int MAX_CONSECUTIVE_ERRORS = 10;

    private final GoBackend goBackend;
    private final NetworkSettingsApplyTracker applyTracker = new NetworkSettingsApplyTracker();
    private final AtomicBoolean isPolling = new AtomicBoolean(false);
    private final AtomicBoolean isPaused = new AtomicBoolean(false);
    private final Object lock = new Object();

    @Nullable private HandlerThread handlerThread;
    @Nullable private Handler handler;
    @Nullable private NetworkSettingsCallback callback;
    private int consecutiveErrors = 0;

    /**
     * Callback interface for network settings changes.
     */
    public interface NetworkSettingsCallback {
        /**
         * Called when network settings have been updated.
         * @param settings The new network settings
         * @return true only when Android accepted and the Go backend adopted the new interface
         */
        boolean onNetworkSettingsUpdated(NetworkSettings settings);
    }

    /**
     * Create a new NetworkSettingsPoller.
     * @param goBackend The GoBackend instance to poll
     */
    public NetworkSettingsPoller(GoBackend goBackend) {
        this.goBackend = goBackend;
    }

    /**
     * Set the callback for network settings changes.
     * @param callback The callback to invoke when settings change
     */
    public void setCallback(@Nullable NetworkSettingsCallback callback) {
        this.callback = callback;
    }

    /**
     * Start polling for network settings changes.
     * Uses a HandlerThread with foreground priority for reliable execution.
     */
    public void startPolling() {
        synchronized (lock) {
            if (isPolling.get()) {
                Log.w(TAG, "Polling already started");
                return;
            }

            Log.d(TAG, "Starting network settings polling");
            applyTracker.reset();
            consecutiveErrors = 0;
            isPaused.set(false);

            // Create a HandlerThread with foreground priority
            // This helps ensure the thread gets CPU time while VPN is active
            handlerThread = new HandlerThread("NetworkSettingsPoller", Process.THREAD_PRIORITY_FOREGROUND);
            handlerThread.start();

            handler = new Handler(handlerThread.getLooper());
            isPolling.set(true);

            // Schedule the first poll
            handler.postDelayed(pollRunnable, POLL_INTERVAL_MS);
        }
    }

    /**
     * Pause polling temporarily without stopping it completely.
     * This should be called when entering low power mode.
     */
    public void pausePolling() {
        if (!isPolling.get()) {
            Log.d(TAG, "Polling not active, ignoring pause request");
            return;
        }

        if (isPaused.getAndSet(true)) {
            Log.d(TAG, "Polling already paused, ignoring pause request");
            return;
        }

        Log.d(TAG, "Pausing network settings polling (low power mode)");
    }

    /**
     * Resume polling after being paused.
     * This should be called when exiting low power mode.
     */
    public void resumePolling() {
        if (!isPolling.get()) {
            Log.d(TAG, "Polling not active, ignoring resume request");
            return;
        }

        if (!isPaused.getAndSet(false)) {
            Log.d(TAG, "Polling not paused, ignoring resume request");
            return;
        }

        Log.d(TAG, "Resuming network settings polling (normal power mode)");
    }

    /**
     * Stop polling for network settings changes.
     */
    public void stopPolling() {
        synchronized (lock) {
            if (!isPolling.getAndSet(false)) {
                return;
            }

            Log.d(TAG, "Stopping network settings polling");
            isPaused.set(false);

            if (handler != null) {
                handler.removeCallbacks(pollRunnable);
                handler = null;
            }

            if (handlerThread != null) {
                handlerThread.quitSafely();
                try {
                    handlerThread.join(1000); // Wait up to 1 second for thread to finish
                } catch (InterruptedException e) {
                    Log.w(TAG, "Interrupted while waiting for handler thread to finish");
                }
                handlerThread = null;
            }

            applyTracker.reset();
            consecutiveErrors = 0;
        }
    }

    /**
     * Check if polling is currently active.
     * @return true if polling is active
     */
    public boolean isPolling() {
        return isPolling.get();
    }

    /**
     * Shutdown the poller and release resources.
     */
    public void shutdown() {
        stopPolling();
    }

    /**
     * Runnable that performs the polling and reschedules itself.
     */
    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isPolling.get()) {
                return;
            }

            // Skip polling if paused (e.g., in low power mode)
            if (isPaused.get()) {
                // Reschedule for the next poll
                synchronized (lock) {
                    if (isPolling.get() && handler != null) {
                        handler.postDelayed(this, POLL_INTERVAL_MS);
                    }
                }
                return;
            }

            try {
                // A server-requested restart replaces the interface, so handle it
                // before looking at settings; the restarted tunnel's settings then
                // arrive as newer versions.
                goBackend.restartIfRequested();
                checkForSettingsUpdate();
                consecutiveErrors = 0; // Reset on success
            } catch (Exception e) {
                consecutiveErrors++;
                Log.e(TAG, "Error in poll runnable (attempt " + consecutiveErrors + ")", e);

                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    Log.e(TAG, "Too many consecutive errors, stopping poller");
                    // Post to main thread to avoid deadlock
                    new Handler(Looper.getMainLooper()).post(() -> stopPolling());
                    return;
                }
            }

            // Reschedule for the next poll if still running
            synchronized (lock) {
                if (isPolling.get() && handler != null) {
                    handler.postDelayed(this, POLL_INTERVAL_MS);
                }
            }
        }
    };

    private void checkForSettingsUpdate() {
        long attemptGeneration = applyTracker.getGeneration();
        long currentVersion = goBackend.getNetworkSettingsVersionNumber();
        long lastVersion = applyTracker.getLastAppliedVersion();

        if (applyTracker.shouldApply(currentVersion)) {
            Log.d(TAG, "Network settings version pending: " + lastVersion + " -> " + currentVersion);

            String settingsJson = goBackend.getNetworkSettingsJSON();
            if (settingsJson == null || settingsJson.isEmpty() || settingsJson.equals("{}")) {
                Log.d(TAG, "Skipping empty network settings; version remains pending");
                return;
            }

            final NetworkSettings settings;
            try {
                settings = NetworkSettings.fromJson(settingsJson);
            } catch (JSONException e) {
                Log.e(TAG, "Failed to parse network settings; version remains pending", e);
                return;
            }
            boolean applied = callback != null && callback.onNetworkSettingsUpdated(settings);
            if (applied) {
                if (applyTracker.recordSuccess(attemptGeneration, currentVersion)) {
                    Log.d(TAG, "Acknowledged applied network settings version " + currentVersion);
                } else {
                    Log.d(TAG, "Ignored network settings acknowledgement from an older polling session");
                }
            } else {
                applyTracker.recordFailure(currentVersion);
                Log.w(TAG, "Network settings version " + currentVersion + " was not applied; retrying");
            }
        } else if (currentVersion < lastVersion) {
            Log.w(TAG, "Network settings version went backwards; resetting acknowledgement state");
            applyTracker.reset();
        }
    }

    /**
     * Apply network settings to a VPN service builder.
     * @param builder The VPN service builder
     * @param settings The network settings to apply
     * @param tunnelName The name of the tunnel for the session
     */
    public static void applySettingsToBuilder(VpnService.Builder builder, NetworkSettings settings, String tunnelName) {
        builder.setSession(tunnelName);

        // FCM can bypass a bypassable VPN for its push channel. Without this,
        // GMS may select the VPN for MCS and fail to reconnect.
        builder.allowBypass();

        // Set MTU
        Integer mtu = settings.getMtu();
        if (mtu != null && mtu > 0) {
            builder.setMtu(mtu);
        } else {
            builder.setMtu(1280); // Default MTU
        }

        builder.allowFamily(OsConstants.AF_INET);
        builder.allowFamily(OsConstants.AF_INET6);

        // Add IPv4 addresses
        List<String> ipv4Addresses = settings.getIpv4Addresses();
        List<String> ipv4SubnetMasks = settings.getIpv4SubnetMasks();
        if (ipv4Addresses != null && ipv4SubnetMasks != null) {
            for (int i = 0; i < ipv4Addresses.size(); i++) {
                try {
                    String address = ipv4Addresses.get(i);
                    String mask = i < ipv4SubnetMasks.size() ? ipv4SubnetMasks.get(i) : "255.255.255.255";
                    int prefixLength = subnetMaskToPrefixLength(mask);
                    builder.addAddress(address, prefixLength);
                    Log.d(TAG, "Added IPv4 address: " + address + "/" + prefixLength);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to add IPv4 address", e);
                }
            }
        }

        // Add IPv6 addresses
        List<String> ipv6Addresses = settings.getIpv6Addresses();
        List<String> ipv6NetworkPrefixes = settings.getIpv6NetworkPrefixes();
        if (ipv6Addresses != null && ipv6NetworkPrefixes != null) {
            for (int i = 0; i < ipv6Addresses.size(); i++) {
                try {
                    String address = ipv6Addresses.get(i);
                    int prefixLength = 128;
                    if (i < ipv6NetworkPrefixes.size()) {
                        try {
                            prefixLength = Integer.parseInt(ipv6NetworkPrefixes.get(i));
                        } catch (NumberFormatException ignored) {}
                    }
                    builder.addAddress(address, prefixLength);
                    Log.d(TAG, "Added IPv6 address: " + address + "/" + prefixLength);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to add IPv6 address", e);
                }
            }
        }

        // Add DNS servers
        List<String> dnsServers = settings.getDnsServers();
        if (dnsServers != null) {
        	boolean hasValidDns = false;
            for (String dns : dnsServers) {
                try {
                    builder.addDnsServer(dns);
                    hasValidDns = true;
                    Log.d(TAG, "Added DNS server: " + dns);
                } catch (Exception e) {
                    Log.e(TAG, "Failed to add DNS server: " + dns, e);
                }
            }
            if (hasValidDns) { // we added at least one dns server
	            // Add a search domain that matches everything to ensure all DNS queries go into the tunnel
	            builder.addSearchDomain(".");
            }
        }

        // Add IPv4 included routes
        boolean sawDefaultRoute = false;
        List<IPv4Route> ipv4IncludedRoutes = settings.getIpv4IncludedRoutes();
        if (ipv4IncludedRoutes != null) {
            for (IPv4Route route : ipv4IncludedRoutes) {
                try {
                    String destinationAddress = route.getDestinationAddress();
                    if (destinationAddress != null) {
                        int prefixLength = route.getPrefixLength();
                        if (route.isDefault() || prefixLength == 0) {
                            sawDefaultRoute = true;
                        }
                        builder.addRoute(destinationAddress, prefixLength);
                        Log.d(TAG, "Added IPv4 route: " + destinationAddress + "/" + prefixLength);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Failed to add IPv4 route", e);
                }
            }
        }

        // Add IPv4 excluded routes (e.g. a site's live endpoint kept out of a
        // broader included route such as a full-tunnel/gateway default route
        // - see network.AddBypassRouteForDestination on the Go side).
        // VpnService.Builder.excludeRoute(IpPrefix) is API 33+ only; below
        // that, this is a known limitation - the destination can't be
        // protected from an overlapping included route at the OS level.
        List<IPv4Route> ipv4ExcludedRoutes = settings.getIpv4ExcludedRoutes();
        if (ipv4ExcludedRoutes != null) {
            for (IPv4Route route : ipv4ExcludedRoutes) {
                String destinationAddress = route.getDestinationAddress();
                if (destinationAddress == null) {
                    continue;
                }
                int prefixLength = route.getPrefixLength();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    try {
                        builder.excludeRoute(new IpPrefix(InetAddress.getByName(destinationAddress), prefixLength));
                        Log.d(TAG, "Excluded IPv4 route: " + destinationAddress + "/" + prefixLength);
                    } catch (Exception e) {
                        Log.w(TAG, "Failed to exclude route " + destinationAddress + "/" + prefixLength, e);
                    }
                } else {
                    Log.w(TAG, "Cannot exclude route " + destinationAddress
                        + " on Android < 13 (API 33); gateway site connectivity may be affected");
                }
            }
        }

        // Add IPv6 included routes
        List<IPv6Route> ipv6IncludedRoutes = settings.getIpv6IncludedRoutes();
        if (ipv6IncludedRoutes != null) {
            for (IPv6Route route : ipv6IncludedRoutes) {
                try {
                    String destinationAddress = route.getDestinationAddress();
                    if (destinationAddress != null) {
                        int prefixLength = ipv6PrefixLength(route);
                        if (prefixLength == 0) {
                            sawDefaultRoute = true;
                        }
                        builder.addRoute(destinationAddress, prefixLength);
                        Log.d(TAG, "Added IPv6 route: " + destinationAddress + "/" + prefixLength);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Failed to add IPv6 route", e);
                }
            }
        }

        // Add IPv6 excluded routes: the IPv6 endpoints kept out of the ::/0
        // route a gateway site adds when the tunnel has an IPv6 address. Same
        // API 33+ limitation as the IPv4 ones above.
        List<IPv6Route> ipv6ExcludedRoutes = settings.getIpv6ExcludedRoutes();
        if (ipv6ExcludedRoutes != null) {
            for (IPv6Route route : ipv6ExcludedRoutes) {
                String destinationAddress = route.getDestinationAddress();
                if (destinationAddress == null) {
                    continue;
                }
                int prefixLength = ipv6PrefixLength(route);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    try {
                        builder.excludeRoute(new IpPrefix(InetAddress.getByName(destinationAddress), prefixLength));
                        Log.d(TAG, "Excluded IPv6 route: " + destinationAddress + "/" + prefixLength);
                    } catch (Exception e) {
                        Log.w(TAG, "Failed to exclude route " + destinationAddress + "/" + prefixLength, e);
                    }
                } else {
                    Log.w(TAG, "Cannot exclude route " + destinationAddress
                        + " on Android < 13 (API 33); gateway site connectivity may be affected");
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false);
        }

        builder.setBlocking(true);
    }

    /**
     * Convert a subnet mask string to a prefix length.
     * @param subnetMask The subnet mask (e.g., "255.255.255.0")
     * @return The prefix length (e.g., 24)
     */
    public static int subnetMaskToPrefixLength(String subnetMask) {
        if (subnetMask == null || subnetMask.isEmpty()) {
            return 32;
        }
        try {
            InetAddress addr = InetAddress.getByName(subnetMask);
            byte[] bytes = addr.getAddress();
            int prefixLength = 0;
            for (byte b : bytes) {
                int unsigned = b & 0xFF;
                while (unsigned != 0) {
                    prefixLength += (unsigned & 1);
                    unsigned >>>= 1;
                }
            }
            return prefixLength;
        } catch (UnknownHostException e) {
            Log.e(TAG, "Invalid subnet mask: " + subnetMask, e);
            return 32;
        }
    }

    /**
     * The prefix length of an IPv6 route from the Go side. A default route
     * (::/0) arrives with is_default set and no network_prefix_length, so it
     * must not be read as a host route; any other route without a length is
     * a single address.
     */
    private static int ipv6PrefixLength(IPv6Route route) {
        if (route.isDefault()) {
            return 0;
        }
        int prefixLength = route.getNetworkPrefixLength();
        return prefixLength > 0 ? prefixLength : 128;
    }
}
