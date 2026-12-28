package com.autoheat.app;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Bundle;
import android.util.Log;

import com.desaysv.ivi.vdb.IVDBusNotify;
import com.desaysv.ivi.vdb.client.VDBus;
import com.desaysv.ivi.vdb.client.bind.VDServiceDef;
import com.desaysv.ivi.vdb.client.listener.VDBindListener;
import com.desaysv.ivi.vdb.client.listener.VDNotifyListener;
import com.desaysv.ivi.vdb.event.VDEvent;

import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thin, defensive wrapper around the Desay SV VDBus client library.
 *
 * <p>Protocol used by the firmware (verified in SVHvac / SVVrControl / SVScenario):
 * <ul>
 *   <li>Read: {@code VDBus.getOnce(new VDEvent(module, {"CMD_ID": cmd}))},
 *       answer payload contains {@code "VALUE"} as {@code int[]}.</li>
 *   <li>Write: {@code VDBus.set(new VDEvent(module, {"CMD_ID": cmd, "VALUE": int[]}))}.</li>
 *   <li>Subscribe: {@code VDBus.subscribe(new VDEvent(module, {"CMD_ID_ARRAY": int[]}), stub)},
 *       callback payload contains {@code "CMD_ID"} and {@code "VALUE"}.</li>
 * </ul>
 *
 * <p>Module IDs:
 * CAR_SETTING=327681, READONLY_INFO=327684, HVAC=327690.
 */
public final class VDBusController {
    private static final String TAG = "AutoHeat.VDBus";

    public static final String CAR_INFO_PACKAGE = "com.desaysv.ivi.vds.carinfo";

    // VDBus "module" IDs (VDEventCarInfo constants).
    public static final int MODULE_CAR_SETTING = 327681;
    public static final int MODULE_READONLY_INFO = 327684;
    public static final int MODULE_HVAC = 327690;

    // MODULE_HVAC commands.
    public static final int CMD_HVAC_AUTO = 4;
    public static final int CMD_HVAC_DRIVER_SEAT_HEAT = 5;
    public static final int CMD_HVAC_PASSENGER_SEAT_HEAT = 6;
    public static final int CMD_HVAC_POWER = 9;
    public static final int CMD_HVAC_AC = 18;
    public static final int CMD_HVAC_OUTSIDE_TEMP_C = 19;
    public static final int CMD_HVAC_OUTSIDE_TEMP_F = 27;
    public static final int CMD_HVAC_FRONT_GLASS_HEAT = 65;

    // MODULE_CAR_SETTING commands.
    public static final int CMD_CAR_DRIVER_SEAT_HEAT = 95;
    public static final int CMD_CAR_PASSENGER_SEAT_HEAT = 96;
    public static final int CMD_CAR_STEERING_WHEEL_HEAT = 160;

    // MODULE_READONLY_INFO commands.
    public static final int CMD_READONLY_CAR_POWER_MODE = 13;
    public static final int CMD_READONLY_IGNITION = 14;
    public static final int CMD_READONLY_REMOTE_START = 60;
    public static final int CMD_READONLY_ENGINE_RPM = 62;
    public static final int CMD_READONLY_ENGINE_STATE = 74;

    // Values.
    /** Value 1 means ON for HVAC 9/4/18/65 and CAR_SETTING 160; 2 means OFF for HVAC 4/18/65. */
    public static final int SWITCH_ON = 1;
    public static final int SEAT_HEAT_LEVEL_1 = 1;
    public static final int SEAT_HEAT_LEVEL_2 = 2;
    public static final int SEAT_HEAT_LEVEL_3 = 3;

    // Raw VEHICLE_HAL (ServiceType 0) event: SV_MCU_POWER_MODE = 20758; 10 = entering STR.
    public static final int RAW_VEHICLE_HAL_MCU_POWER_MODE = 20758;
    public static final int MCU_MODE_STR = 10;

    public static final int VALUE_UNKNOWN = Integer.MIN_VALUE;
    public static final int INVALID_TEMP = Integer.MIN_VALUE;

    private static final String KEY_CMD_ID = "CMD_ID";
    private static final String KEY_CMD_ID_ARRAY = "CMD_ID_ARRAY";
    private static final String KEY_VALUE = "VALUE";

    private static final int[] HVAC_SUB_IDS = {
            1, 3, 4, 5, 6, 9, 18, 19, 24, 27, 65, 80
    };
    private static final int[] CAR_SETTING_SUB_IDS = {
            93, 94, 95, 96, 160
    };
    private static final int[] READONLY_SUB_IDS = {
            13, 14, 60, 62, 74
    };

    public interface Listener {
        /** May be called from a binder/poll thread; listeners must dispatch to their own thread if needed. */
        void onVdbusStateChanged();
    }

    private static volatile VDBusController sInstance;

    private final Context appContext;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Object initLock = new Object();
    private final Object signalLock = new Object();

    private VDBus vdbus;
    private volatile boolean started;
    private volatile boolean inited;
    private volatile boolean carInfoInstalled;
    private volatile boolean carInfoConnected;
    private volatile boolean vehicleHalConnected;
    private volatile int pollCounter;
    private volatile long lastUpdateElapsed;

    // Live signals. VALUE_UNKNOWN / INVALID_TEMP mean "no data".
    private volatile int engineState = VALUE_UNKNOWN;      // READONLY 74, 1 = running
    private volatile int engineRpm = VALUE_UNKNOWN;        // READONLY 62
    private volatile int remoteStart = VALUE_UNKNOWN;      // READONLY 60 (hypothesis/dictionary)
    private volatile int ignition = VALUE_UNKNOWN;         // READONLY 14
    private volatile int carPowerMode = VALUE_UNKNOWN;     // READONLY 13
    private volatile int outsideTempC = INVALID_TEMP;      // HVAC 19 (raw: step 0.5 C, offset +40)
    private volatile int outsideTempF = INVALID_TEMP;      // HVAC 27
    private volatile int strMcuMode = VALUE_UNKNOWN;       // VEHICLE_HAL 20758

    // Read-back state of actuators (for diagnostics).
    private volatile int hvacPower = VALUE_UNKNOWN;        // HVAC 9
    private volatile int hvacAuto = VALUE_UNKNOWN;         // HVAC 4
    private volatile int hvacAc = VALUE_UNKNOWN;           // HVAC 18
    private volatile int frontGlassHeat = VALUE_UNKNOWN;   // HVAC 65
    private volatile int steeringWheelHeat = VALUE_UNKNOWN;// CAR_SETTING 160
    private volatile int driverSeatHeat = VALUE_UNKNOWN;   // HVAC 5
    private volatile int passengerSeatHeat = VALUE_UNKNOWN;// HVAC 6

    private final IVDBusNotify.Stub carInfoNotifyStub = new IVDBusNotify.Stub() {
        @Override
        public void onVDBusNotify(VDEvent event) {
            handleCarInfoEvent(event);
        }
    };

    private final VDNotifyListener rawNotifyListener = new VDNotifyListener() {
        @Override
        public void onVDNotify(VDEvent event, int threadType) {
            handleRawEvent(event);
        }
    };

    private final VDBindListener bindListener = new VDBindListener() {
        @Override
        public void onVDConnected(VDServiceDef.ServiceType serviceType) {
            if (serviceType == VDServiceDef.ServiceType.CAR_INFO) {
                carInfoConnected = true;
                pollCounter = 0;
                Log.i(TAG, "CAR_INFO connected");
                // Re-register on every (re)connect. VDBus drops one-shot local callbacks after
                // the first connection, so subscription has to be renewed after reconnect.
                subscribeCarInfo();
                notifyListeners();
            } else if (serviceType == VDServiceDef.ServiceType.VEHICLE_HAL) {
                vehicleHalConnected = true;
                Log.i(TAG, "VEHICLE_HAL connected");
                notifyListeners();
            }
        }

        @Override
        public void onVDDisconnected(VDServiceDef.ServiceType serviceType) {
            if (serviceType == VDServiceDef.ServiceType.CAR_INFO) {
                carInfoConnected = false;
                resetSignalsLocked();
                Log.w(TAG, "CAR_INFO disconnected");
                notifyListeners();
            } else if (serviceType == VDServiceDef.ServiceType.VEHICLE_HAL) {
                vehicleHalConnected = false;
                boolean changed = false;
                synchronized (signalLock) {
                    if (strMcuMode != VALUE_UNKNOWN) {
                        strMcuMode = VALUE_UNKNOWN;
                        changed = true;
                    }
                }
                if (changed) {
                    notifyListeners();
                }
            }
        }
    };

    private VDBusController(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public static VDBusController getInstance(Context context) {
        if (sInstance == null) {
            synchronized (VDBusController.class) {
                if (sInstance == null) {
                    sInstance = new VDBusController(context);
                }
            }
        }
        return sInstance;
    }

    /**
     * Initializes VDBus once per process, keeps CAR_INFO bound and starts subscriptions.
     * Safe to call from Application, Service and Activity.
     */
    public void start() {
        synchronized (initLock) {
            if (started) {
                return;
            }
            started = true;
            try {
                vdbus = VDBus.getDefault();
                // Passing the CAR_INFO service name keeps it bound and lets VDConnector
                // reconnect automatically after binder death (important during screen off).
                ArrayList<String> keepBound = new ArrayList<>();
                keepBound.add(VDServiceDef.CAR_INFO_SERVICE_NAME);
                vdbus.init(appContext, null, keepBound);
                inited = true;
            } catch (Throwable t) {
                Log.e(TAG, "VDBus init failed", t);
                inited = false;
            }

            carInfoInstalled = isPackageInstalled(CAR_INFO_PACKAGE);
            if (!inited) {
                return;
            }

            try {
                vdbus.registerVDBindListener(bindListener);
            } catch (Throwable t) {
                Log.w(TAG, "registerVDBindListener failed", t);
            }

            if (carInfoInstalled) {
                try {
                    boolean bound = vdbus.bindService(VDServiceDef.ServiceType.CAR_INFO);
                    Log.i(TAG, "bindService(CAR_INFO)=" + bound);
                } catch (Throwable t) {
                    Log.e(TAG, "bindService(CAR_INFO) failed", t);
                }
            } else {
                Log.w(TAG, CAR_INFO_PACKAGE + " is not installed; VDBus CAR_INFO unavailable");
            }

            // Optional raw VEHICLE_HAL channel for the MCU power mode (STR) flag.
            try {
                vdbus.addSubscribe(RAW_VEHICLE_HAL_MCU_POWER_MODE);
                vdbus.registerVDNotifyListener(rawNotifyListener);
                vdbus.subscribeCommit();
            } catch (Throwable t) {
                Log.w(TAG, "VEHICLE_HAL subscription failed", t);
            }
        }
        notifyListeners();
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    private void subscribeCarInfo() {
        if (!inited || vdbus == null) {
            return;
        }
        try {
            vdbus.subscribe(new VDEvent(MODULE_HVAC, bundleWithIds(HVAC_SUB_IDS)), carInfoNotifyStub);
            vdbus.subscribe(new VDEvent(MODULE_CAR_SETTING, bundleWithIds(CAR_SETTING_SUB_IDS)), carInfoNotifyStub);
            vdbus.subscribe(new VDEvent(MODULE_READONLY_INFO, bundleWithIds(READONLY_SUB_IDS)), carInfoNotifyStub);
            Log.i(TAG, "CAR_INFO subscriptions registered");
        } catch (Throwable t) {
            Log.w(TAG, "subscribeCarInfo failed", t);
        }
    }

    private static Bundle bundleWithIds(int[] ids) {
        Bundle bundle = new Bundle();
        bundle.putIntArray(KEY_CMD_ID_ARRAY, ids);
        return bundle;
    }

    /**
     * Polls critical signals synchronously. Must be called from a background thread only
     * (the service worker thread).
     */
    public void poll() {
        if (!started || !inited || vdbus == null) {
            return;
        }
        boolean changed = false;
        int step = pollCounter++;

        if (carInfoConnected) {
            // Critical for the auto-heat decision: refresh every poll.
            changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_ENGINE_STATE);
            changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_ENGINE_RPM);
            changed |= pollValue(MODULE_HVAC, CMD_HVAC_OUTSIDE_TEMP_C);

            // Diagnostics / read-back values: every 4th poll.
            if (step % 4 == 0) {
                changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_IGNITION);
                changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_CAR_POWER_MODE);
                changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_REMOTE_START);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_OUTSIDE_TEMP_F);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_POWER);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_AC);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_AUTO);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_FRONT_GLASS_HEAT);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_DRIVER_SEAT_HEAT);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_PASSENGER_SEAT_HEAT);
                changed |= pollValue(MODULE_CAR_SETTING, CMD_CAR_STEERING_WHEEL_HEAT);
            }
        }

        // Raw MCU power mode (STR = 10 -> Android state 40). Best effort; may be absent.
        if (vehicleHalConnected && step % 8 == 0) {
            changed |= pollRawMcuPowerMode();
        }

        if (changed) {
            lastUpdateElapsed = android.os.SystemClock.elapsedRealtime();
            notifyListeners();
        }
    }

    private boolean pollValue(int module, int cmd) {
        try {
            Bundle request = new Bundle();
            request.putInt(KEY_CMD_ID, cmd);
            VDEvent response = vdbus.getOnce(new VDEvent(module, request));
            if (response == null) {
                return false;
            }
            Bundle payload = response.getPayload();
            if (payload == null) {
                return false;
            }
            int[] values = readValues(payload);
            if (values == null || values.length == 0) {
                return false;
            }
            return applyValue(module, cmd, values[0]);
        } catch (Throwable t) {
            Log.w(TAG, "getOnce(" + module + "," + cmd + ") failed: " + t);
            return false;
        }
    }

    private boolean pollRawMcuPowerMode() {
        try {
            VDEvent response = vdbus.getOnce(new VDEvent(RAW_VEHICLE_HAL_MCU_POWER_MODE));
            if (response == null) {
                return false;
            }
            Bundle payload = response.getPayload();
            if (payload == null) {
                return false;
            }
            int[] values = readValues(payload);
            if (values == null || values.length == 0) {
                return false;
            }
            return applyStrMcuMode(values[0]);
        } catch (Throwable t) {
            Log.w(TAG, "getOnce(VEHICLE_HAL," + RAW_VEHICLE_HAL_MCU_POWER_MODE + ") failed: " + t);
            return false;
        }
    }

    private void handleCarInfoEvent(VDEvent event) {
        if (event == null) {
            return;
        }
        Bundle payload = event.getPayload();
        if (payload == null) {
            return;
        }
        int module = event.getId();
        int cmd;
        try {
            cmd = payload.getInt(KEY_CMD_ID, VALUE_UNKNOWN);
        } catch (Throwable t) {
            Log.w(TAG, "Callback without CMD_ID, module=" + module, t);
            return;
        }
        if (cmd == VALUE_UNKNOWN) {
            return;
        }
        int[] values = readValues(payload);
        if (values == null || values.length == 0) {
            return;
        }
        if (applyValue(module, cmd, values[0])) {
            lastUpdateElapsed = android.os.SystemClock.elapsedRealtime();
            notifyListeners();
        }
    }

    private void handleRawEvent(VDEvent event) {
        if (event == null || event.getId() != RAW_VEHICLE_HAL_MCU_POWER_MODE) {
            return;
        }
        Bundle payload = event.getPayload();
        if (payload == null) {
            return;
        }
        int[] values = readValues(payload);
        if (values == null || values.length == 0) {
            return;
        }
        if (applyStrMcuMode(values[0])) {
            lastUpdateElapsed = android.os.SystemClock.elapsedRealtime();
            notifyListeners();
        }
    }

    /** Extracts int[] "VALUE"; falls back to a scalar int "VALUE" just in case. */
    private static int[] readValues(Bundle payload) {
        try {
            int[] values = payload.getIntArray(KEY_VALUE);
            if (values != null && values.length > 0) {
                return values;
            }
        } catch (Throwable ignored) {
            // fall through to scalar parsing
        }
        try {
            int scalar = payload.getInt(KEY_VALUE, VALUE_UNKNOWN);
            if (scalar != VALUE_UNKNOWN) {
                return new int[]{scalar};
            }
        } catch (Throwable ignored) {
            // no usable value
        }
        return null;
    }

    private boolean applyValue(int module, int cmd, int value) {
        synchronized (signalLock) {
            switch (module) {
                case MODULE_READONLY_INFO:
                    switch (cmd) {
                        case CMD_READONLY_ENGINE_STATE:
                            return setIfChanged(engineState, value, v -> engineState = v);
                        case CMD_READONLY_ENGINE_RPM:
                            return setIfChanged(engineRpm, value, v -> engineRpm = v);
                        case CMD_READONLY_REMOTE_START:
                            return setIfChanged(remoteStart, value, v -> remoteStart = v);
                        case CMD_READONLY_IGNITION:
                            return setIfChanged(ignition, value, v -> ignition = v);
                        case CMD_READONLY_CAR_POWER_MODE:
                            return setIfChanged(carPowerMode, value, v -> carPowerMode = v);
                        default:
                            return false;
                    }
                case MODULE_HVAC:
                    switch (cmd) {
                        case CMD_HVAC_OUTSIDE_TEMP_C:
                            return setIfChanged(outsideTempC, value, v -> outsideTempC = v);
                        case CMD_HVAC_OUTSIDE_TEMP_F:
                            return setIfChanged(outsideTempF, value, v -> outsideTempF = v);
                        case CMD_HVAC_POWER:
                            return setIfChanged(hvacPower, value, v -> hvacPower = v);
                        case CMD_HVAC_AC:
                            return setIfChanged(hvacAc, value, v -> hvacAc = v);
                        case CMD_HVAC_AUTO:
                            return setIfChanged(hvacAuto, value, v -> hvacAuto = v);
                        case CMD_HVAC_DRIVER_SEAT_HEAT:
                            return setIfChanged(driverSeatHeat, value, v -> driverSeatHeat = v);
                        case CMD_HVAC_PASSENGER_SEAT_HEAT:
                            return setIfChanged(passengerSeatHeat, value, v -> passengerSeatHeat = v);
                        case CMD_HVAC_FRONT_GLASS_HEAT:
                            return setIfChanged(frontGlassHeat, value, v -> frontGlassHeat = v);
                        default:
                            return false;
                    }
                case MODULE_CAR_SETTING:
                    switch (cmd) {
                        case CMD_CAR_STEERING_WHEEL_HEAT:
                            return setIfChanged(steeringWheelHeat, value, v -> steeringWheelHeat = v);
                        case CMD_CAR_DRIVER_SEAT_HEAT:
                            if (driverSeatHeat == VALUE_UNKNOWN) {
                                return setIfChanged(driverSeatHeat, value, v -> driverSeatHeat = v);
                            }
                            return false;
                        case CMD_CAR_PASSENGER_SEAT_HEAT:
                            if (passengerSeatHeat == VALUE_UNKNOWN) {
                                return setIfChanged(passengerSeatHeat, value, v -> passengerSeatHeat = v);
                            }
                            return false;
                        default:
                            return false;
                    }
                default:
                    return false;
            }
        }
    }

    private interface IntSetter {
        void set(int value);
    }

    private static boolean setIfChanged(int current, int next, IntSetter setter) {
        if (current == next) {
            return false;
        }
        setter.set(next);
        return true;
    }

    private boolean applyStrMcuMode(int mode) {
        synchronized (signalLock) {
            if (strMcuMode == mode) {
                return false;
            }
            strMcuMode = mode;
            return true;
        }
    }

    private void resetSignalsLocked() {
        synchronized (signalLock) {
            engineState = VALUE_UNKNOWN;
            engineRpm = VALUE_UNKNOWN;
            remoteStart = VALUE_UNKNOWN;
            ignition = VALUE_UNKNOWN;
            carPowerMode = VALUE_UNKNOWN;
            outsideTempC = INVALID_TEMP;
            outsideTempF = INVALID_TEMP;
            strMcuMode = VALUE_UNKNOWN;
            hvacPower = VALUE_UNKNOWN;
            hvacAuto = VALUE_UNKNOWN;
            hvacAc = VALUE_UNKNOWN;
            frontGlassHeat = VALUE_UNKNOWN;
            steeringWheelHeat = VALUE_UNKNOWN;
            driverSeatHeat = VALUE_UNKNOWN;
            passengerSeatHeat = VALUE_UNKNOWN;
        }
    }

    /**
     * Sends one command via MODULE_CAR_SETTING / MODULE_HVAC.
     * Redirects legacy seat-heat commands (CAR_SETTING 95/96) to MODULE_HVAC (5/6).
     * Returns false only when VDBus is unavailable or the call threw.
     */
    public boolean sendCarInfoValue(int module, int cmd, int value) {
        if (!started || !inited || !carInfoInstalled || vdbus == null) {
            return false;
        }
        int targetModule = module;
        int targetCmd = cmd;
        if (module == MODULE_CAR_SETTING && cmd == CMD_CAR_DRIVER_SEAT_HEAT) {
            targetModule = MODULE_HVAC;
            targetCmd = CMD_HVAC_DRIVER_SEAT_HEAT;
        } else if (module == MODULE_CAR_SETTING && cmd == CMD_CAR_PASSENGER_SEAT_HEAT) {
            targetModule = MODULE_HVAC;
            targetCmd = CMD_HVAC_PASSENGER_SEAT_HEAT;
        }
        try {
            Bundle payload = new Bundle();
            payload.putInt(KEY_CMD_ID, targetCmd);
            payload.putIntArray(KEY_VALUE, new int[]{value});
            vdbus.set(new VDEvent(targetModule, payload));
            Log.i(TAG, "set(" + targetModule + "," + targetCmd + ")=" + value);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "set(" + targetModule + "," + targetCmd + ") failed", t);
            return false;
        }
    }

    /**
     * Called with true on ACTION_SCREEN_ON: a display that is on cannot be in STR,
     * so drop a possibly stale STR latch until a fresh MCU event arrives.
     */
    public void onScreenInteractive(boolean interactive) {
        if (!interactive) {
            return;
        }
        boolean changed = false;
        synchronized (signalLock) {
            if (strMcuMode != VALUE_UNKNOWN) {
                strMcuMode = VALUE_UNKNOWN;
                changed = true;
            }
        }
        if (changed) {
            notifyListeners();
        }
    }

    private void notifyListeners() {
        for (Listener listener : listeners) {
            try {
                listener.onVdbusStateChanged();
            } catch (Throwable t) {
                Log.w(TAG, "Listener failed", t);
            }
        }
    }

    private boolean isPackageInstalled(String packageName) {
        try {
            PackageInfo info = appContext.getPackageManager().getPackageInfo(packageName, 0);
            return info != null;
        } catch (Throwable t) {
            return false;
        }
    }

    // ---- State accessors -------------------------------------------------

    public boolean isStarted() {
        return started;
    }

    public boolean isInited() {
        return inited;
    }

    public boolean isCarInfoInstalled() {
        return carInfoInstalled;
    }

    public boolean isCarInfoConnected() {
        return carInfoConnected;
    }

    public boolean isVehicleHalConnected() {
        return vehicleHalConnected;
    }

    public long getLastUpdateElapsed() {
        return lastUpdateElapsed;
    }

    public int getEngineState() {
        return engineState;
    }

    public int getEngineRpm() {
        return engineRpm;
    }

    public int getRemoteStart() {
        return remoteStart;
    }

    public int getIgnition() {
        return ignition;
    }

    public int getCarPowerMode() {
        return carPowerMode;
    }

    public boolean hasEngineData() {
        return engineState != VALUE_UNKNOWN || engineRpm != VALUE_UNKNOWN;
    }

    /** Engine is considered running when READONLY 74 == 1 or RPM (62) > 0. */
    public boolean isEngineRunning() {
        return engineState == 1 || engineRpm > 0;
    }

    /**
     * Outside temperature in Celsius: HVAC 19 on Chery/Jaecoo VDBus uses step 0.5 C
     * with +40 offset (raw 76 -> -2 C, raw 80 -> 0 C), falling back to HVAC 27.
     * Returns {@link #INVALID_TEMP} when no reliable value is available.
     */
    public int getOutsideTempC() {
        int rawC = outsideTempC;
        if (rawC != INVALID_TEMP && rawC >= 0 && rawC <= 260) {
            return (int) Math.round(rawC * 0.5d) - 40;
        }
        int f = outsideTempF;
        if (f != INVALID_TEMP && f >= -76 && f <= 212) {
            return (int) Math.round((f - 32.0d) * 5.0d / 9.0d);
        }
        return INVALID_TEMP;
    }

    /** Raw VDBus value for HVAC 19 (diagnostics). */
    public int getRawOutsideTempC() {
        return outsideTempC;
    }

    public boolean hasOutsideTemp() {
        return getOutsideTempC() != INVALID_TEMP;
    }

    public boolean isStrActive() {
        return strMcuMode == MCU_MODE_STR;
    }

    /** Android power state corresponding to MCU mode: 10 -> 40 (STR), otherwise -1. */
    public int getStrPowerState() {
        return isStrActive() ? 40 : -1;
    }

    public int getStrMcuMode() {
        return strMcuMode;
    }

    public int getHvacPower() {
        return hvacPower;
    }

    public int getHvacAuto() {
        return hvacAuto;
    }

    public int getHvacAc() {
        return hvacAc;
    }

    public int getFrontGlassHeat() {
        return frontGlassHeat;
    }

    public int getSteeringWheelHeat() {
        return steeringWheelHeat;
    }

    public int getDriverSeatHeat() {
        return driverSeatHeat;
    }

    public int getPassengerSeatHeat() {
        return passengerSeatHeat;
    }
}
