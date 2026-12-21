package com.airplay.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.IntentFilter;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import com.airplay.android.server.AirPlayServer;
import com.github.serezhka.jap2lib.AirPlay;
import com.github.serezhka.jap2lib.AirPlayBonjour;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Hosts the AirPlay receiver in the background, from boot onwards.
 *
 * <p>The receiver stays on the AirPlay list whether or not the app is on screen. Mirroring
 * still needs the Activity's Surface to decode into, so when a sender starts a session while
 * the UI is not visible, the service brings {@link MainActivity} up; frames that arrive before
 * the surface exists are held by {@link VideoHolder} from the last keyframe on. Running as a
 * foreground service keeps the multicast lock (mDNS), the Wi-Fi lock (power save would
 * otherwise stall the streams) and the network threads at foreground priority.
 */
public class AirPlayService extends Service {

    private static final String TAG = "AirPlayService";
    private static final String CHANNEL_ID = "airplay_channel";
    private static final int NOTIFICATION_ID = 1;

    /**
     * Start and stop are serialised on one thread that outlives the service instance, because
     * shutting the Netty groups down takes seconds. Leaving the app and coming straight back
     * would otherwise start a new instance while the old one is still tearing the server down,
     * and the new start would be dropped as a duplicate.
     */
    private static final ExecutorService LIFECYCLE = Executors.newSingleThreadExecutor();
    private AirPlayServer receiver;
    private volatile VideoCallback session;
    private boolean refreshPending;
    static volatile String lastReason = "START";
    private volatile boolean wifiEndpoint;
    private static volatile ReceiverState current = ReceiverState.STOPPED;
    interface Listener { void changed(ReceiverState state); }
    private static final java.util.Set<Listener> listeners = new java.util.HashSet<>();

    // All observers and UI updates run on the main looper.
    static ReceiverState state() { return current; }
    static void observe(Listener listener) {
        listeners.add(listener);
        listener.changed(current);
    }
    static void removeListener(Listener listener) { listeners.remove(listener); }

    private String notificationText() {
        return configuredServerName + " · " + getString(current.label);
    }

    private void publish(ReceiverState state) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> publish(state));
            return;
        }
        if (!wanted && state != ReceiverState.STOPPED) return;
        if (state == current && (state == ReceiverState.WAITING || state == ReceiverState.SLEEPING)) return;
        current = state;
        updateLocks();
        if (wanted) updateNotification(notificationText());
        for (Listener listener : new java.util.ArrayList<>(listeners)) listener.changed(state);
    }

    private void publishReady(VideoCallback source) {
        mainHandler.post(() -> {
            if (session == source) publish(ReceiverState.READY.onStreamChanged(source.streaming));
        });
    }

    private final BroadcastReceiver wakeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction()))
                LIFECYCLE.execute(() -> refreshPending = true);
            scheduleNetworkReconciliation();
        }
    };

    private WifiManager.MulticastLock multicastLock;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;

    /** Starts (or re-asserts) the receiver from any context: activity, boot receiver, etc. */
    static void restart(Context context) {
        context.startForegroundService(new Intent(context, AirPlayService.class).setAction("restart"));
    }

    public static void start(Context context) {
        Intent intent = new Intent(context, AirPlayService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    private static volatile Context sAppContext;

    @Override
    public void onCreate() {
        super.onCreate();
        sAppContext = getApplicationContext();
        createNotificationChannel();
        IntentFilter screens = new IntentFilter(Intent.ACTION_SCREEN_ON);
        screens.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(wakeReceiver, screens);
    }

    /**
     * A sender has begun mirroring: make sure the screen that decodes it is in front. Called on a
     * network thread for every SPS/PPS, so it is a no-op while the UI is already visible.
     */
    static void bringUiForward() {
        Context context = sAppContext;
        if (context == null || MainActivity.isVisible()) return;
        try {
            Intent intent = new Intent(context, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(MainActivity.EXTRA_AUTO_LAUNCHED, true);
            context.startActivity(intent);
            Log.i(TAG, "Mirroring started in the background, bringing the UI forward");
        } catch (Exception e) {
            Log.e(TAG, "Could not bring the mirroring screen forward", e);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!wanted) {
            configuredServerName = resolveServiceName(this);
            configuredDeviceId = resolveDeviceId(this);
        }
        current = current.onStartCommand();
        startForeground(NOTIFICATION_ID, buildNotification(notificationText()));
        boolean manual = intent != null && "restart".equals(intent.getAction());
        if (wanted) {
            if (manual) LIFECYCLE.execute(() -> {
                if (!wanted) return;
                lastReason = "MANUAL";
                publish(ReceiverState.STARTING);
                stopServer();
                reconcileNetwork();
            });
            return START_STICKY;
        }
        lastReason = manual ? "MANUAL" : "START";

        wanted = true;
        publish(ReceiverState.STARTING);
        mainHandler.postDelayed(networkHealthCheck, NETWORK_HEALTH_INTERVAL_MS);
        watchNetwork();
        LIFECYCLE.execute(this::reconcileNetwork);
        // Sticky: if the system ever kills the process for memory, it is brought back
        return START_STICKY;
    }

    /**
     * Builds the name broadcast over mDNS from the device's own name, so two receivers on the
     * same network stay apart. A fixed name made jmDNS fall back to "name (2)" as soon as the
     * app ran on a second device.
     *
     * <p>{@code global device_name} is what the user typed in Settings; Android TV boxes that
     * leave it empty usually still carry the Bluetooth name, and the model is the last resort.
     */
    static String resolveServiceName(Context context) {
        String deviceName = Settings.Global.getString(
                context.getContentResolver(), Settings.Global.DEVICE_NAME);
        if (TextUtils.isEmpty(deviceName)) {
            deviceName = Settings.Secure.getString(context.getContentResolver(), "bluetooth_name");
        }
        if (TextUtils.isEmpty(deviceName)) {
            deviceName = Build.MODEL;
        }
        if (TextUtils.isEmpty(deviceName)) {
            deviceName = context.getString(R.string.airplay_fallback_name);
        }
        return deviceName.trim() + " " + context.getString(R.string.airplay_name_suffix);
    }

    /**
     * A stand-in MAC address, derived so it stays the same across restarts but differs between
     * installs. iOS pairs the {@code _airplay} and {@code _raop} records of one receiver by this
     * id, so the value that used to be hardcoded made two devices look like a single one.
     */
    private static String resolveDeviceId(Context context) {
        String androidId = Settings.Secure.getString(
                context.getContentResolver(), Settings.Secure.ANDROID_ID);
        String seed = TextUtils.isEmpty(androidId) ? Build.FINGERPRINT : androidId;
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is guaranteed to be present", e);
        }
        byte[] mac = Arrays.copyOf(digest, 6);
        // Mark it locally administered and unicast, the shape a made-up MAC is meant to have
        mac[0] = (byte) ((mac[0] & 0xFE) | 0x02);
        StringBuilder hex = new StringBuilder(12);
        for (byte b : mac) {
            hex.append(String.format("%02X", b));
        }
        return hex.toString();
    }

    /** Runs on {@link #LIFECYCLE}. */
    private void startServer(LocalNetworkSelector.Endpoint endpoint) {
        if (!wanted) return;
        String serverName = configuredServerName;
        String deviceId = configuredDeviceId;
        wifiEndpoint = endpoint.wifi;
        publish(ReceiverState.STARTING);
        AirPlayServer server = null;
        try {
            // Build the Ed25519 identity keypair off to one side while mDNS comes up and the
            // sender is still finding us, so the ~0.5s it costs the first time is not spent
            // mid-handshake. The generator is shared and guarded, so a connection arriving before
            // this finishes simply waits on the same one-time build rather than starting a second.
            new Thread(AirPlay::prewarmCrypto, "airplay-crypto-prewarm").start();

            AirPlayBonjour.setPreferredAddress(endpoint.address);
            lastEndpointKey = endpoint.key();
            session = new VideoCallback();
            server = new AirPlayServer(serverName, deviceId, 7000, 5000, session);
            server.start();
            receiver = server;
            mainHandler.removeCallbacks(retryStart);
            Log.i(TAG, "AirPlay server started as '" + serverName + "' (id " + deviceId + ")");
            refreshPending = false;
            publishReady(session);
        } catch (Exception e) {
            session = null;
            Log.e(TAG, "Failed to start AirPlay server, retrying in " + RETRY_DELAY_MS + "ms", e);
            // Undo a half start (mDNS registered, RTSP port failed) so the retry starts clean
            if (server != null) {
                try { server.stop(); } catch (Exception ignored) { /* best effort */ }
            }
            publish(ReceiverState.ERROR);
            scheduleRetry();
        }
    }

    private static final long RETRY_DELAY_MS = 5000;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** True between onStartCommand and onDestroy: the receiver is supposed to be up. */
    private volatile boolean wanted;

    private final Runnable retryStart = new Runnable() {
        @Override
        public void run() {
            if (wanted) {
                LIFECYCLE.execute(AirPlayService.this::reconcileNetwork);
            }
        }
    };

    private void scheduleRetry() {
        mainHandler.removeCallbacks(retryStart);
        mainHandler.postDelayed(retryStart, RETRY_DELAY_MS);
    }

    private ConnectivityManager.NetworkCallback networkCallback;
    private String configuredServerName;
    private String configuredDeviceId;
    /** Physical network identity, interface and address used by the running server. */
    private String lastEndpointKey;

    private static final long NETWORK_SETTLE_DELAY_MS = 750;
    private static final long NETWORK_HEALTH_INTERVAL_MS = 30_000;

    private final Runnable reconcileNetworks = new Runnable() {
        @Override
        public void run() {
            LIFECYCLE.submit(AirPlayService.this::reconcileNetwork);
        }
    };

    private final Runnable networkHealthCheck = new Runnable() {
        @Override
        public void run() {
            if (!wanted) return;
            LIFECYCLE.submit(AirPlayService.this::reconcileNetwork);
            mainHandler.postDelayed(this, NETWORK_HEALTH_INTERVAL_MS);
        }
    };

    private void scheduleNetworkReconciliation() {
        mainHandler.removeCallbacks(reconcileNetworks);
        mainHandler.postDelayed(reconcileNetworks, NETWORK_SETTLE_DELAY_MS);
    }

    /** Runs on {@link #LIFECYCLE}. */
    private void reconcileNetwork() {
        if (!wanted) return;
        try {
            if (!getSharedPreferences("power", 0).getBoolean("standby", true)
                    && !getSystemService(PowerManager.class).isInteractive()
                    && (session == null || !session.streaming)) {
                wifiEndpoint = false;
                if (receiver != null) lastReason = "WAKE";
                stopServer();
                publish(ReceiverState.SLEEPING);
                mainHandler.removeCallbacks(retryStart);
                return;
            }
            LocalNetworkSelector.Endpoint endpoint = LocalNetworkSelector.find(
                    getSystemService(ConnectivityManager.class));
            ReceiverState.Action action = ReceiverState.decide(
                    receiver == null ? null : lastEndpointKey, endpoint == null ? null : endpoint.key(),
                    receiver != null && receiver.isListening(),
                    refreshPending || (receiver != null && !receiver.isRegistered()));
            switch (action) {
                case WAIT:
                    if (receiver != null) lastReason = "RECONNECT";
                    wifiEndpoint = false;
                    publish(ReceiverState.WAITING);
                    stopServer();
                    scheduleRetry();
                    break;
                case RESTART:
                    lastReason = endpoint.key().equals(lastEndpointKey) ? "RTSP" : "LAN";
                    publish(ReceiverState.STARTING);
                    stopServer();
                    startServer(endpoint);
                    break;
                case START:
                    startServer(endpoint);
                    break;
                case REFRESH:
                    // Rebind only mDNS after wake, preserving existing RTSP sessions.
                    receiver.refreshDiscovery();
                    refreshPending = false;
                    mainHandler.removeCallbacks(retryStart);
                    publishReady(session);
                    break;
                case KEEP:
                    break;
            }
        } catch (Exception e) {
            Log.e(TAG, "Network recovery failed", e);
            refreshPending = true;
            publish(ReceiverState.ERROR);
            scheduleRetry();
        }
    }

    private void watchNetwork() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        if (cm == null || networkCallback != null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                scheduleNetworkReconciliation();
            }

            @Override
            public void onCapabilitiesChanged(Network network, android.net.NetworkCapabilities capabilities) {
                scheduleNetworkReconciliation();
            }

            @Override
            public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                scheduleNetworkReconciliation();
            }

            @Override
            public void onLost(Network network) {
                scheduleNetworkReconciliation();
            }
        };
        try {
            cm.registerNetworkCallback(new NetworkRequest.Builder().build(), networkCallback);
        } catch (Exception e) {
            Log.w(TAG, "Could not watch the network", e);
            networkCallback = null;
        }
    }

    /** Runs on {@link #LIFECYCLE}. */
    private void stopServer() {
        session = null;
        if (receiver != null) mainHandler.post(this::updateLocks);
        AirPlayServer server = receiver;
        receiver = null;
        if (server == null) return;
        server.stop();
        Log.i(TAG, "AirPlay server stopped");
    }

    // Called on the main looper. Discovery needs multicast only on Wi-Fi.
    private void updateLocks() {
        VideoCallback active = session;
        LockPolicy policy = new LockPolicy(wanted && wifiEndpoint, wanted && active != null && active.streaming);
        if (!policy.multicast && multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (!policy.highPerformance && wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (!policy.cpu && wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (policy.multicast && wifi != null) {
            // mDNS is multicast: without this lock the Wi-Fi stack drops the packets
            if (multicastLock == null) {
                multicastLock = wifi.createMulticastLock("airplay_mdns");
                multicastLock.setReferenceCounted(false);
            }
            if (!multicastLock.isHeld()) multicastLock.acquire();

            if (policy.highPerformance && wifiLock == null) {
                wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "airplay_wifi");
                wifiLock.setReferenceCounted(false);
            }
            if (policy.highPerformance && !wifiLock.isHeld()) wifiLock.acquire();
        }

        PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (policy.cpu && power != null) {
            if (wakeLock == null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "airplay:receiver");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire();
        }
    }

    private void releaseLocks() {
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        multicastLock = null;
        wifiLock = null;
        wakeLock = null;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        wanted = false;
        unregisterReceiver(wakeReceiver);
        publish(ReceiverState.STOPPED);
        mainHandler.removeCallbacksAndMessages(null);
        if (networkCallback != null) {
            ConnectivityManager cm = getSystemService(ConnectivityManager.class);
            try { if (cm != null) cm.unregisterNetworkCallback(networkCallback); } catch (Exception e) { /* ignore */ }
            networkCallback = null;
        }
        LIFECYCLE.execute(this::stopServer);
        releaseLocks();
        Log.i(TAG, "AirPlay service destroyed");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notification_channel_desc));
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(channel);
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification(text));
    }

    private Notification buildNotification(String text) {
        Notification.Builder builder;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder = new Notification.Builder(this, CHANNEL_ID);
        } else {
            builder = new Notification.Builder(this);
        }
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return builder
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(contentIntent)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setOngoing(true)
                .build();
    }

    private final class VideoCallback implements VideoCallbackInterface {
        volatile boolean streaming;

        private volatile boolean video, audio;
        private synchronized void setMedia(boolean isVideo, boolean running) {
            if (isVideo) video = running;
            else audio = running;
            boolean active = video || audio;
            if (streaming == active) return;
            streaming = active;
            mainHandler.post(() -> {
                ReceiverState next = current.onStreamChanged(streaming);
                if (session != this) return;
                if (current != next) publish(next);
                else updateLocks();
            });
        }

        @Override public void onSessionEnded() { setMedia(true, false); }
        @Override public void onAudioEnded() { setMedia(false, false); }

        @Override
        public void onVideo(byte[] video, long ptsUs) {
            VideoHolder.onVideoData(video, ptsUs);
        }

        @Override
        public void onVideoFormat(int width, int height) {
            Log.i("AirPlayService", "Video format: " + width + "x" + height);
            VideoHolder.onVideoFormat(width, height);
        }

        @Override
        public void onAudio(byte[] audio, long rtpTime) {
            if (!this.audio) setMedia(false, true);
            VideoHolder.onAudioData(audio, rtpTime);
        }

        @Override
        public void onAudioFormat(int sampleRate, int channels) {
            Log.i("AirPlayService", "Audio format: " + sampleRate + "Hz " + channels + "ch");
        }

        @Override
        public void onSpsPps(byte[] spsPps) {
            setMedia(true, true);
            VideoHolder.onSpsPpsData(spsPps);
            bringUiForward();
        }
    }
}
