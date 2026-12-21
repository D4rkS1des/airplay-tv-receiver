package com.airplay.android;

import org.junit.Test;
import static org.junit.Assert.*;

public class LockPolicyTest {
    @Test public void wifiIdleKeepsDiscoveryOnly() {
        LockPolicy p = new LockPolicy(true, false);
        assertTrue(p.multicast);
        assertFalse(p.highPerformance);
        assertFalse(p.cpu);
    }
    @Test public void ethernetNeverHoldsWifi() {
        for (boolean active : new boolean[]{true, false}) {
            LockPolicy p = new LockPolicy(false, active);
            assertFalse(p.multicast);
            assertFalse(p.highPerformance);
            assertEquals(active, p.cpu);
        }
    }
    @Test public void wifiStreamKeepsAllLocks() {
        LockPolicy p = new LockPolicy(true, true);
        assertTrue(p.multicast && p.highPerformance && p.cpu);
    }
}
