package com.airplay.android;

enum ReceiverState {
    STOPPED(R.string.status_idle), SLEEPING(R.string.status_sleeping), WAITING(R.string.status_waiting),
    STARTING(R.string.status_starting), READY(R.string.status_running),
    STREAMING(R.string.status_connected), ERROR(R.string.status_error);

    final int label;
    ReceiverState(int label) { this.label = label; }

    ReceiverState onStartCommand() {
        return this == STOPPED ? STARTING : this;
    }

    ReceiverState onStreamChanged(boolean streaming) {
        if (this != READY && this != STREAMING) return this;
        return streaming ? STREAMING : READY;
    }

    enum Action { WAIT, START, RESTART, REFRESH, KEEP }

    static Action decide(String current, String next, boolean listening, boolean refresh) {
        if (next == null) return Action.WAIT;
        if (current == null) return Action.START;
        if (!next.equals(current) || !listening) return Action.RESTART;
        return refresh ? Action.REFRESH : Action.KEEP;
    }
}
