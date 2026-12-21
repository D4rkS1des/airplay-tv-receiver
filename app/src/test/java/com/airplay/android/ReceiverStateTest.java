package com.airplay.android;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static com.airplay.android.ReceiverState.Action.*;
import static com.airplay.android.ReceiverState.decide;

public class ReceiverStateTest {
    @Test public void reopeningNeverResetsAnActiveReceiver() {
        for (ReceiverState state : ReceiverState.values()) {
            assertEquals(state == ReceiverState.STOPPED ? ReceiverState.STARTING : state,
                    state.onStartCommand());
        }
    }

    @Test public void streamEventsDoNotOverrideOfflineOrFailedState() {
        assertEquals(ReceiverState.STREAMING, ReceiverState.READY.onStreamChanged(true));
        assertEquals(ReceiverState.READY, ReceiverState.STREAMING.onStreamChanged(false));
        assertEquals(ReceiverState.WAITING, ReceiverState.WAITING.onStreamChanged(false));
        assertEquals(ReceiverState.ERROR, ReceiverState.ERROR.onStreamChanged(true));
        assertEquals(ReceiverState.STOPPED, ReceiverState.STOPPED.onStreamChanged(true));
    }

    @Test public void offlineBootAndLanLossWaitForNetwork() {
        assertEquals(WAIT, decide(null, null, false, false));
        assertEquals(WAIT, decide("wifi", null, true, true));
    }

    @Test public void reconnectAfterLossStartsServer() {
        assertEquals(START, decide(null, "wifi", false, true));
    }

    @Test public void duplicateEventsLeaveHealthyServerAlone() {
        assertEquals(KEEP, decide("wifi", "wifi", true, false));
    }

    @Test public void wakeOnSameLanRefreshesOnlyDiscovery() {
        assertEquals(REFRESH, decide("wifi", "wifi", true, true));
    }

    @Test public void lostListenerOrChangedLanRequiresFullRestartEvenOnWake() {
        assertEquals(RESTART, decide("wifi", "wifi", false, false));
        assertEquals(RESTART, decide("wifi", "ethernet", true, true));
    }
}
