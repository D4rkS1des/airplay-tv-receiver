package com.airplay.android;

import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;

import java.net.Inet4Address;
import java.util.ArrayList;
import java.util.List;

final class LocalNetworkSelector {

    private LocalNetworkSelector() {
    }

    static Endpoint find(ConnectivityManager connectivityManager) {
        if (connectivityManager == null) return null;
        Network activeNetwork = connectivityManager.getActiveNetwork();
        List<Endpoint> candidates = new ArrayList<>();
        for (Network network : connectivityManager.getAllNetworks()) {
            NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(network);
            LinkProperties properties = connectivityManager.getLinkProperties(network);
            if (capabilities == null || properties == null) continue;
            Inet4Address address = ipv4Of(properties);
            candidates.add(new Endpoint(
                    network.toString(),
                    properties.getInterfaceName(),
                    address,
                    network.equals(activeNetwork),
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)));
        }
        return select(candidates);
    }

    static Endpoint select(List<Endpoint> candidates) {
        Endpoint best = null;
        int bestScore = -1;
        for (Endpoint candidate : candidates) {
            if (candidate.vpn
                    || (!candidate.wifi && !candidate.ethernet)
                    || !isUsableAddress(candidate.address)) {
                continue;
            }
            int score = (candidate.active ? 4 : 0) + (candidate.ethernet ? 2 : 1);
            if (score > bestScore) {
                best = candidate;
                bestScore = score;
            }
        }
        return best;
    }

    private static Inet4Address ipv4Of(LinkProperties properties) {
        for (LinkAddress linkAddress : properties.getLinkAddresses()) {
            if (linkAddress.getAddress() instanceof Inet4Address) {
                Inet4Address address = (Inet4Address) linkAddress.getAddress();
                if (isUsableAddress(address)) return address;
            }
        }
        return null;
    }

    static boolean isUsableAddress(Inet4Address address) {
        return address != null && !address.isLoopbackAddress() && !address.isLinkLocalAddress();
    }

    static final class Endpoint {
        private final String networkId;
        private final String interfaceName;
        final Inet4Address address;
        private final boolean active;
        private final boolean vpn;
        private final boolean wifi;
        private final boolean ethernet;

        Endpoint(String networkId, String interfaceName, Inet4Address address, boolean active,
                 boolean vpn, boolean wifi, boolean ethernet) {
            this.networkId = networkId;
            this.interfaceName = interfaceName;
            this.address = address;
            this.active = active;
            this.vpn = vpn;
            this.wifi = wifi;
            this.ethernet = ethernet;
        }

        String key() {
            return networkId + '|' + interfaceName + '|' + address.getHostAddress();
        }
    }
}
