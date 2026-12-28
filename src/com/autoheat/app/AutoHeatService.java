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
    private boolean engineWasRunning;
    private long engineStartedAtElapsed;
    private boolean engineCycleLatched;
    private int manualTestRetries;
    private String lastNotificationText = "";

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

    public static boolean isRunning() {
        return sRunning;
    }

    public static void startWithAction(Context context, String action) {
        Intent intent = new Intent(context.getApplicationContext(), AutoHeatService.class);
        intent.setAction(action);
        startIntent(context, intent);
    }

    public static void startTest(Context context) {
        startWithAction(context, ACTION_TEST_HEATERS);
    }

    private static void startIntent(Context context, Intent intent) {
        try {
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

        registerScreenReceiver();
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
                }
            } catch (Throwable t) {
                Log.w(TAG, "requestIgnoreBatteryOptimizations failed", t);
            }
        }
    }

    private void handleAction(String action) {
        Log.i(TAG, "handleAction: " + action);
        if (ACTION_SCREEN_OFF.equals(action)) {
            screenOffFlag = true;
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

    private void ensureWakeLock() {
        if (wakeLock == null || destroyed) {
            return;
        }
        if (isMonitoringActive()) {
            if (!wakeLock.isHeld()) {
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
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
            }
        } catch (Throwable t) {
            Log.w(TAG, "Wake lock release failed", t);
        }
    }

    private void evaluate(String reason) {
        if (destroyed || controller == null) {
            return;
        }
        if (!controller.isCarInfoConnected()) {
            resetEngineCycle("vdbus_disconnected");
            return;
        }

        boolean engineRunning = controller.isEngineRunning();
        if (!engineRunning) {
            resetEngineCycle("engine_off");
            return;
        }

        long now = SystemClock.elapsedRealtime();
        if (!engineWasRunning) {
            engineWasRunning = true;
            engineStartedAtElapsed = now;
            engineCycleLatched = false;
            Log.i(TAG, "Engine start detected (reason=" + reason + "); auto-heat delayed by "
                    + ENGINE_START_DELAY_MS + " ms");
            return;
        }

        if (engineCycleLatched) {
            return;
        }

        long runningForMs = now - engineStartedAtElapsed;
        if (runningForMs < ENGINE_START_DELAY_MS) {
            return;
        }

        if (!isMonitoringActive()) {
            engineCycleLatched = true;
            return;
        }

        int tempC = controller.getOutsideTempC();
        if (tempC == VDBusController.INVALID_TEMP) {
            return;
        }

        int thresholdC = settings.getThresholdC();
        String tempText = Formatters.formatTemp(tempC);
        String thresholdText = Formatters.formatTemp(thresholdC);

        if (tempC < thresholdC) {
            boolean sent = applyHeaters("auto", tempText, thresholdText);
            if (sent) {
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

    private void resetEngineCycle(String why) {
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
     * Force-enables HVAC climate control first (if off), waits 250 ms for the HVAC ECU to wake up,
     * and then sends steering wheel, windshield, and seat heating commands across candidate IDs/formats.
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

        // Step 1: Force-enable climate control (HVAC POWER = 1) first so the HVAC module wakes up.
        boolean ok = true;
        ok &= controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_POWER, VDBusController.SWITCH_ON);

        // Step 2: After 250 ms send AUTO + all enabled heaters.
        final String sourceFinal = source;
        Handler h = worker;
        if (h != null) {
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (destroyed || !controller.isCarInfoConnected()) {
                        return;
                    }
                    // Ensure climate POWER & AUTO are ON.
                    controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                            VDBusController.CMD_HVAC_POWER, VDBusController.SWITCH_ON);
                    controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                            VDBusController.CMD_HVAC_AUTO, VDBusController.SWITCH_ON);

                    if (steering) {
                        controller.sendCarInfoValue(VDBusController.MODULE_CAR_SETTING,
                                VDBusController.CMD_CAR_STEERING_WHEEL_HEAT, VDBusController.SWITCH_ON);
                    }
                    if (windshield) {
                        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                                VDBusController.CMD_HVAC_FRONT_GLASS_HEAT, VDBusController.SWITCH_ON);
                    }
                    if (driverSeat) {
                        sendDriverSeatHeat(VDBusController.SEAT_HEAT_LEVEL_3);
                    }
                    if (passengerSeat) {
                        sendPassengerSeatHeat(VDBusController.SEAT_HEAT_LEVEL_3);
                    }
                    Log.i(TAG, "Climate + heaters sequence sent (" + sourceFinal + ")");
                }
            }, 250L);
        }

        String actions = Formatters.selectedActions(settings);
        String result;
        if ("auto".equals(source)) {
            if (ok) {
                result = "Автозапуск: улица " + tempText + " < " + thresholdText
                        + "; включено: климат + " + actions;
            } else {
                result = "Автозапуск: ошибка отправки команд VDBus";
            }
        } else {
            if (ok) {
                result = "Ручной тест: отправлены команды — климат + " + actions;
            } else {
                result = "Ручной тест: ошибка отправки команд VDBus";
            }
        }
        settings.setLastResult(result);
        Log.i(TAG, result);
        return ok;
    }

    /**
     * Sends driver seat heating across Desay SV Jaecoo/Chery candidate commands & payload formats
     * (single-int and [zone, level] 2-int array) after HVAC power is active.
     */
    private void sendDriverSeatHeat(int level) {
        // Format A: HVAC 5 / 7 / 66 with scalar level
        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_DRIVER_SEAT_HEAT, level);
        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_LEFT_SEAT_HEAT_ALT, level);
        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_SEAT_HEAT_66, level);
        // Format B: [zone=1 (driver), level] 2-element int[] used on newer Desay SV HVAC builds
        controller.sendCarInfoValues(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_DRIVER_SEAT_HEAT, new int[]{1, level});
        // Format C: CAR_SETTING 95
        controller.sendCarInfoValue(VDBusController.MODULE_CAR_SETTING,
                VDBusController.CMD_CAR_DRIVER_SEAT_HEAT, level);
    }

    /**
     * Sends passenger seat heating across Desay SV Jaecoo/Chery candidate commands & payload formats.
     */
    private void sendPassengerSeatHeat(int level) {
        // Format A: HVAC 6 / 8 / 67 with scalar level
        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_PASSENGER_SEAT_HEAT, level);
        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_RIGHT_SEAT_HEAT_ALT, level);
        controller.sendCarInfoValue(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_SEAT_HEAT_67, level);
        // Format B: [zone=2 (passenger), level] 2-element int[]
        controller.sendCarInfoValues(VDBusController.MODULE_HVAC,
                VDBusController.CMD_HVAC_PASSENGER_SEAT_HEAT, new int[]{2, level});
        // Format C: CAR_SETTING 96
        controller.sendCarInfoValue(VDBusController.MODULE_CAR_SETTING,
                VDBusController.CMD_CAR_PASSENGER_SEAT_HEAT, level);
    }

    private void createNotificationChannel() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Мониторинг автозапуска",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Фоновый контроль запуска двигателя и обогревов");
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
                .setContentTitle("AutoHeat")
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
