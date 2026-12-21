package com.airplay.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.Collections;

public class LocalNetworkSelectorTest {

    @Test
    public void activeVpnIsIgnoredInFavourOfTheLocalWifi() throws Exception {
        LocalNetworkSelector.Endpoint vpn = endpoint("vpn", "tun0", "198.51.100.2",
                true, true, false, false);
        LocalNetworkSelector.Endpoint wifi = endpoint("wifi", "wlan0", "192.0.2.10",
                false, false, true, false);

        assertSame(wifi, LocalNetworkSelector.select(Arrays.asList(vpn, wifi)));
    }

    @Test
    public void activePhysicalNetworkWinsOverAnotherLocalInterface() throws Exception {
        LocalNetworkSelector.Endpoint wifi = endpoint("wifi", "wlan0", "192.0.2.10",
                false, false, true, false);
        LocalNetworkSelector.Endpoint ethernet = endpoint("ethernet", "eth0", "192.0.2.11",
                true, false, false, true);

        assertSame(ethernet, LocalNetworkSelector.select(Arrays.asList(wifi, ethernet)));
    }

    @Test
    public void reconnectingWithTheSameAddressStillChangesTheEndpointKey() throws Exception {
        LocalNetworkSelector.Endpoint before = endpoint("100", "wlan0", "192.0.2.10",
                true, false, true, false);
        LocalNetworkSelector.Endpoint after = endpoint("101", "wlan0", "192.0.2.10",
                true, false, true, false);

        assertNotEquals(before.key(), after.key());
    }

    @Test
    public void changingTheVpnDoesNotChangeThePhysicalEndpointKey() throws Exception {
        LocalNetworkSelector.Endpoint beforeVpn = endpoint("wifi", "wlan0", "192.0.2.10",
                true, false, true, false);
        LocalNetworkSelector.Endpoint duringVpn = endpoint("wifi", "wlan0", "192.0.2.10",
                false, false, true, false);

        assertEquals(beforeVpn.key(), duringVpn.key());
    }

    @Test
    public void vpnAndLinkLocalCandidatesAreNotUsable() throws Exception {
        LocalNetworkSelector.Endpoint vpn = endpoint("vpn", "tun0", "198.51.100.2",
                true, true, false, false);
        LocalNetworkSelector.Endpoint linkLocal = endpoint("wifi", "wlan0", "169.254.1.2",
                false, false, true, false);

        assertNull(LocalNetworkSelector.select(Arrays.asList(vpn, linkLocal)));
        assertNull(LocalNetworkSelector.select(Collections.emptyList()));
    }

    private static LocalNetworkSelector.Endpoint endpoint(String id, String interfaceName, String address,
                                                            boolean active, boolean vpn,
                                                            boolean wifi, boolean ethernet) throws Exception {
        return new LocalNetworkSelector.Endpoint(id, interfaceName,
                (Inet4Address) InetAddress.getByName(address), active, vpn, wifi, ethernet);
    }
}
