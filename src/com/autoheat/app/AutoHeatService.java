package com.autoheat.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

/**
 * Foreground monitor which detects engine start while the screen is off / head unit is in STR,
 * reads outside temperature from VDBus and triggers the selected heaters plus climate control.
 */
public class AutoHeatService extends Service {
    private static final String TAG = "AutoHeatService";

    public static final String ACTION_START = "com.autoheat.app.action.START";
    public static final String ACTION_SCREEN_OFF = "com.autoheat.app.action.SCREEN_OFF";
    public static final String ACTION_SCREEN_ON = "com.autoheat.app.action.SCREEN_ON";
    public static final String ACTION_SETTINGS_CHANGED = "com.autoheat.app.action.SETTINGS_CHANGED";
    public static final String ACTION_TEST_HEATERS = "com.autoheat.app.action.TEST_HEATERS";

    private static final String CHANNEL_ID = "autoheat_monitor";
    private static final int NOTIFICATION_ID = 1001;
    private static final long POLL_INTERVAL_ACTIVE_MS = 500L;
    private static final long POLL_INTERVAL_IDLE_MS = 2000L;
    private static final long WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L;
    /** Safety delay: heaters are switched on no earlier than this after engine start. */
    private static final long ENGINE_START_DELAY_MS = 15_000L;
    private static final int MANUAL_TEST_MAX_RETRIES = 10;
    private static final long MANUAL_TEST_RETRY_DELAY_MS = 500L;

    private static volatile boolean sRunning;

    private HandlerThread workerThread;
    private Handler worker;
    private PowerManager powerManager;
    private PowerManager.WakeLock wakeLock;
    private AppSettings settings;
    private VDBusController controller;

    private volatile boolean destroyed;
    private volatile boolean screenOffFlag;
    /** True from the moment a running engine is first observed until it is observed off. */
    private boolean engineWasRunning;
    /** {@link SystemClock#elapsedRealtime()} when the current engine run was first observed. */
    private long engineStartedAtElapsed;
    /**
     * One-shot fuse for the current engine run: once auto-heat has fired (or the temperature was
     * already too warm, or the engine was found running without an active screen-off/STR state),
     * no second activation happens until the engine is observed off and started again.
     */
    private boolean engineCycleLatched;
    private int manualTestRetries;
    private String lastNotificationText = "";

    /** Dynamically registered for SCREEN_OFF / SCREEN_ON (screen state is not statically registerable). */
    private BootAndScreenReceiver screenReceiver;

    private final VDBusController.Listener vdbusListener = new VDBusController.Listener() {
        @Override
        public void onVdbusStateChanged() {
            Handler h = worker;
            if (!destroyed && h != null) {
                h.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!destroyed) {
                            evaluate("vdbus");
                            updateNotification();
                        }
                    }
                });
            }
        }
    };

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed) {
                return;
            }
            controller.poll();
            evaluate("poll");
            ensureWakeLock();
            updateNotification();
            scheduleNextPoll(isMonitoringActive()
                    ? POLL_INTERVAL_ACTIVE_MS
                    : POLL_INTERVAL_IDLE_MS);
        }
    };

    // ---- Static helpers --------------------------------------------------

    public static boolean isRunning() {
        return sRunning;
    }

    /** Starts (or sends an action to) the foreground service. */
    public static void startWithAction(Context context, String action) {
        Intent intent = new Intent(context.getApplicationContext(), AutoHeatService.class);
        intent.setAction(action);
        startIntent(context, intent);
    }

    /** Starts the service and asks it to run the manual heater test. */
    public static void startTest(Context context) {
        startWithAction(context, ACTION_TEST_HEATERS);
    }

    private static void startIntent(Context context, Intent intent) {
        try {
            // minSdk is 26; startForegroundService is available on O+ (API 26+).
            context.startForegroundService(intent);
        } catch (Throwable t) {
            Log.e(TAG, "startForegroundService failed for " + intent.getAction(), t);
            try {
                context.startService(intent);
            } catch (Throwable t2) {
                Log.e(TAG, "startService fallback failed", t2);
            }
        }
    }

    // ---- Lifecycle -------------------------------------------------------

    @Override
    public void onCreate() {
        super.onCreate();
        sRunning = true;

        settings = new AppSettings(this);
        controller = VDBusController.getInstance(this);
        powerManager = (PowerManager) getSystemService(POWER_SERVICE);

        //noinspection deprecation
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AutoHeat:monitor");
        wakeLock.setReferenceCounted(false);

        createNotificationChannel();
        lastNotificationText = buildNotificationText();
        startForeground(NOTIFICATION_ID, buildNotification(lastNotificationText));

        screenOffFlag = !powerManager.isInteractive();

        workerThread = new HandlerThread("AutoHeatWorker");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        controller.addListener(vdbusListener);

        // React to screen off/on while the service is running.
        registerScreenReceiver();

        // Ask the system to not put this app into battery-optimization doze so the monitor
        // keeps working with the screen off for many hours.
        requestIgnoreBatteryOptimizations();

        worker.post(new Runnable() {
            @Override
            public void run() {
                if (destroyed) {
                    return;
                }
                controller.start();
                controller.poll();
                evaluate("service_created");
                ensureWakeLock();
                updateNotification();
                scheduleNextPoll(0L);
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        final String action = (intent == null || intent.getAction() == null)
                ? ACTION_START
                : intent.getAction();
        Handler h = worker;
        if (h != null) {
            h.post(new Runnable() {
                @Override
                public void run() {
                    if (!destroyed) {
                        handleAction(action);
                    }
                }
            });
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        sRunning = false;
        unregisterScreenReceiver();
        if (controller != null) {
            controller.removeListener(vdbusListener);
        }
        Handler h = worker;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
            worker = null;
        }
        if (workerThread != null) {
            workerThread.quitSafely();
            workerThread = null;
        }
        releaseWakeLock();
        super.onDestroy();
    }

    // ---- Screen receiver (dynamic) --------------------------------------

    private void registerScreenReceiver() {
        if (screenReceiver != null) {
            return;
        }
        screenReceiver = new BootAndScreenReceiver();
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        try {
            registerReceiver(screenReceiver, filter);
            Log.i(TAG, "Screen receiver registered");
        } catch (Throwable t) {
            Log.w(TAG, "registerScreenReceiver failed", t);
        }
    }

    private void unregisterScreenReceiver() {
        if (screenReceiver == null) {
            return;
        }
        try {
            unregisterReceiver(screenReceiver);
        } catch (Throwable t) {
            Log.w(TAG, "unregisterScreenReceiver failed", t);
        }
        screenReceiver = null;
    }

    // ---- Battery optimization -------------------------------------------

    /**
     * On Android 6+ asks the user (or silently, for system-UID apps) to ignore battery
     * optimizations for this package so the monitor is not dozed while the screen is off
     * and the engine is running.
     */
    private void requestIgnoreBatteryOptimizations() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName())) {
                    Intent intent = new Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    intent.setData(Uri.parse("package:" + getPackageName()));
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(intent);
                    Log.i(TAG, "Battery-optimization ignore requested");
                }
            } catch (Throwable t) {
                Log.w(TAG, "requestIgnoreBatteryOptimizations failed", t);
            }
        }
    }

    // ---- Actions ---------------------------------------------------------

    private void handleAction(String action) {
        Log.i(TAG, "handleAction: " + action);
        if (ACTION_SCREEN_OFF.equals(action)) {
            screenOffFlag = true;
            // Evaluate immediately, then poll faster while screen is off.
            evaluate("screen_off");
            ensureWakeLock();
            updateNotification();
            scheduleNextPoll(0L);
        } else if (ACTION_SCREEN_ON.equals(action)) {
            screenOffFlag = false;
            controller.onScreenInteractive(true);
            evaluate("screen_on");
            releaseWakeLock();
            updateNotification();
            scheduleNextPoll(POLL_INTERVAL_IDLE_MS);
        } else if (ACTION_SETTINGS_CHANGED.equals(action)) {
            controller.poll();
            evaluate("settings_changed");
            updateNotification();
            scheduleNextPoll(isMonitoringActive() ? POLL_INTERVAL_ACTIVE_MS : POLL_INTERVAL_IDLE_MS);
        } else if (ACTION_TEST_HEATERS.equals(action)) {
            manualTestRetries = 0;
            runManualTest();
        } else {
            // ACTION_START: BOOT_COMPLETED / app opened / restart.
            screenOffFlag = !powerManager.isInteractive();
            controller.poll();
            evaluate("start");
            ensureWakeLock();
            updateNotification();
            scheduleNextPoll(isMonitoringActive() ? POLL_INTERVAL_ACTIVE_MS : POLL_INTERVAL_IDLE_MS);
        }
    }

    private void scheduleNextPoll(long delayMs) {
        Handler h = worker;
        if (destroyed || h == null) {
            return;
        }
        h.removeCallbacks(pollRunnable);
        h.postDelayed(pollRunnable, delayMs);
    }

    private boolean isMonitoringActive() {
        if (screenOffFlag) {
            return true;
        }
        if (powerManager != null && !powerManager.isInteractive()) {
            return true;
        }
        return controller != null && controller.isStrActive();
    }

    // ---- Wake lock -------------------------------------------------------

    private void ensureWakeLock() {
        if (wakeLock == null || destroyed) {
            return;
        }
        if (isMonitoringActive()) {
            if (!wakeLock.isHeld()) {
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
                Log.i(TAG, "Partial wake lock acquired");
            }
        } else {
            releaseWakeLock();
        }
    }

    private void releaseWakeLock() {
        if (wakeLock == null) {
            return;
        }
        try {
            if (wakeLock.isHeld()) {
                wakeLock.release();
                Log.i(TAG, "Partial wake lock released");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Wake lock release failed", t);
        }
    }

    // ---- Auto-heat logic -------------------------------------------------

    private void evaluate(String reason) {
        if (destroyed || controller == null) {
            return;
        }
        if (!controller.isCarInfoConnected()) {
            // Without a connection the engine state is unknown; start a fresh cycle next time
            // so the 15-second delay and one-shot latch are always applied to the new data.
            resetEngineCycle("vdbus_disconnected");
            return;
        }

        boolean engineRunning = controller.isEngineRunning();
        if (!engineRunning) {
            if (engineWasRunning || engineCycleLatched) {
                Log.i(TAG, "Engine is off (reason=" + reason + "), reset engine-cycle fuses");
            }
            resetEngineCycle("engine_off");
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if (!engineWasRunning) {
            // Rising edge "engine not running -> running": arm both fuses for this engine run.
            engineWasRunning = true;
            engineStartedAtElapsed = now;
            engineCycleLatched = false;
            Log.i(TAG, "Engine start detected (reason=" + reason + "); auto-heat delayed by "
                    + ENGINE_START_DELAY_MS + " ms");
            return;
        }

        if (engineCycleLatched) {
            // Fuse 2: already handled in this engine run, never trigger a second time.
            return;
        }

        long runningForMs = now - engineStartedAtElapsed;
        if (runningForMs < ENGINE_START_DELAY_MS) {
            // Fuse 1: wait 15 seconds after engine start before switching anything on.
            Log.i(TAG, "Engine running for " + runningForMs + " ms; waiting for 15 s delay");
            return;
        }

        if (!isMonitoringActive()) {
            // Engine ran for 15+ s while the screen was on; do not fire retroactively.
            engineCycleLatched = true;
            Log.i(TAG, "Engine start delay elapsed, but screen is on / no STR (reason=" + reason
                    + "); auto-heat is latched off for this engine run");
            return;
        }

        int tempC = controller.getOutsideTempC();
        if (tempC == VDBusController.INVALID_TEMP) {
            Log.i(TAG, "Engine running while monitoring active, but outside temperature is unknown");
            return;
        }

        int thresholdC = settings.getThresholdC();
        String tempText = Formatters.formatTemp(tempC);
        String thresholdText = Formatters.formatTemp(thresholdC);

        if (tempC < thresholdC) {
            Log.i(TAG, "Trigger: engine=on for " + runningForMs + " ms, outside=" + tempText
                    + " < " + thresholdText + ", reason=" + reason);
            boolean sent = applyHeaters("auto", tempText, thresholdText);
            if (sent) {
                // Fuse 2: block any repeated activation until the engine is restarted.
                engineCycleLatched = true;
            }
        } else {
            engineCycleLatched = true;
            String msg = "ДВС работает, но на улице " + tempText
                    + " (порог " + thresholdText + ") — обогревы не включены";
            settings.setLastResult(msg);
            Log.i(TAG, msg);
        }
    }

    /** Clears the engine-run tracking so the next observed start gets a fresh 15 s delay + latch. */
    private void resetEngineCycle(String why) {
        if (engineWasRunning || engineCycleLatched) {
            Log.i(TAG, "resetEngineCycle(" + why + ")");
        }
        engineWasRunning = false;
        engineStartedAtElapsed = 0L;
        engineCycleLatched = false;
    }

    private void runManualTest() {
        if (destroyed) {
            return;
        }
        if (!controller.isCarInfoInstalled()) {
            manualTestRetries = 0;
            settings.setLastResult("Тест не выполнен: пакет " + VDBusController.CAR_INFO_PACKAGE + " не найден");
            updateNotification();
            return;
        }
        if (!controller.isCarInfoConnected()) {
            if (manualTestRetries < MANUAL_TEST_MAX_RETRIES) {
                manualTestRetries++;
                if (manualTestRetries == 1) {
                    settings.setLastResult("Тест: ожидание подключения VDBus CAR_INFO…");
                    updateNotification();
                }
                Handler h = worker;
                if (h != null) {
                    h.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (!destroyed) {
                                runManualTest();
                            }
                        }
                    }, MANUAL_TEST_RETRY_DELAY_MS);
                }
                return;
            }
            manualTestRetries = 0;
            settings.setLastResult("Тест не выполнен: нет соединения с VDBus CAR_INFO");
            updateNotification();
            return;
        }
        manualTestRetries = 0;
        applyHeaters("manual", null, null);
        updateNotification();
    }

    /**
     * Sends the heater / climate command sequence. Mirrors firmware sequences:
     * SVHvac HvacModel.i() (HVAC 9=1 then steering 160=1),
     * SVVrControl (HVAC 18=1, 150 ms later AUTO 4=1 / front glass heat 65=1).
     *
     * @param source "auto" or "manual"
     * @return true when all immediate commands were handed to VDBus
     */
    private boolean applyHeaters(String source, String tempText, String thresholdText) {
        if (controller == null || !controller.isCarInfoConnected()) {
            settings.setLastResult(("auto".equals(source) ? "Автозапуск: " : "Тест: ")
                    + "нет соединения с VDBus CAR_INFO");
            return false;
        }

        final boolean steering = settings.isSteeringEnabled();
        final boolean driverSeat = settings.isDriverSeatEnabled();
        final boolean passengerSeat = settings.isPassengerSeatEnabled();
        final boolean windshield = settings.isWindshieldEnabled();

        boolean ok = true;
        // Climate control is always enabled on trigger.
        ok &= controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_POWER, 1);
        ok &= controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_AC, 1);
        if (steering) {
            ok &= controller.sendCarInfoValue(VDBusController.MODULE_CAR_SETTING,
                    VDBusController.CMD_CAR_STEERING_WHEEL_HEAT, 1);
        }
        if (driverSeat) {
            ok &= controller.sendCarInfoValue(VDBusController.MODULE_CAR_SETTING,
                    VDBusController.CMD_CAR_DRIVER_SEAT_HEAT, VDBusController.SEAT_HEAT_LEVEL_1);
        }
        if (passengerSeat) {
            ok &= controller.sendCarInfoValue(VDBusController.MODULE_CAR_SETTING,
                    VDBusController.CMD_CAR_PASSENGER_SEAT_HEAT, VDBusController.SEAT_HEAT_LEVEL_1);
        }

        // Second group after 150 ms, same as SVVrControl's FRONT_WINDOW_HEAT / AUTO sequences.
        final String sourceFinal = source;
        Handler h = worker;
        if (h != null) {
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !controller.isCarInfoConnected()) {
                        return;
                    }
                    controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                            VDBusController.CMD_HVAC_AUTO, 1);
                    if (windshield) {
                        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                                VDBusController.CMD_HVAC_FRONT_GLASS_HEAT, 1);
                    }
                    Log.i(TAG, "Delayed climate tail sent (" + sourceFinal + ")");
                }
            }, 150L);
        }

        String actions = Formatters.selectedActions(settings);
        String result;
        if ("auto".equals(source)) {
            if (ok) {
                result = "Автозапуск: улица " + tempText + " < " + thresholdText
                        + "; включено: " + actions;
            } else {
                result = "Автозапуск: ошибка отправки команд VDBus";
            }
        } else {
            if (ok) {
                result = "Ручной тест: отправлены команды — " + actions;
            } else {
                result = "Ручной тест: ошибка отправки команд VDBus";
            }
        }
        settings.setLastResult(result);
        Log.i(TAG, result);
        return ok;
    }

    // ---- Notification ----------------------------------------------------

    private void createNotificationChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription(getString(R.string.notif_channel_desc));
        channel.setShowBadge(false);
        channel.enableLights(false);
        channel.enableVibration(false);
        nm.createNotificationChannel(channel);
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.BigTextStyle style = new Notification.BigTextStyle().bigText(text);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_heat)
                .setContentTitle(getString(R.string.notif_title))
                .setContentText(text)
                .setStyle(style)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private String buildNotificationText() {
        String engine;
        if (!controller.isCarInfoConnected()) {
            engine = "нет связи VDBus";
        } else if (controller.isEngineRunning()) {
            engine = "работает";
        } else if (controller.hasEngineData()) {
            engine = "не работает";
        } else {
            engine = "нет данных";
        }

        String temp;
        if (controller.isCarInfoConnected() && controller.hasOutsideTemp()) {
            temp = Formatters.formatTemp(controller.getOutsideTempC());
        } else {
            temp = "н/д";
        }

        String mode;
        if (controller.isStrActive()) {
            mode = "STR (40)";
        } else if (isMonitoringActive()) {
            mode = "экран выключен";
        } else {
            mode = "ожидание";
        }

        return "Режим: " + mode
                + " • ДВС: " + engine
                + " • Улица: " + temp
                + " • Порог: " + Formatters.formatTemp(settings.getThresholdC())
                + " • " + Formatters.selectedActions(settings);
    }

    private void updateNotification() {
        String text = buildNotificationText();
        if (text.equals(lastNotificationText)) {
            return;
        }
        lastNotificationText = text;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) {
            nm.notify(NOTIFICATION_ID, buildNotification(text));
        }
    }
}
