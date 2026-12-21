package com.airplay.android;

final class LockPolicy {
    final boolean multicast, highPerformance, cpu;
    LockPolicy(boolean wifi, boolean streaming) {
        multicast = wifi;
        highPerformance = wifi && streaming;
        cpu = streaming;
    }
}
