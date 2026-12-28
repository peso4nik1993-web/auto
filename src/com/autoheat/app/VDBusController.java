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
    public static final int CMD_HVAC_LEFT_SEAT_HEAT_ALT = 7;
    public static final int CMD_HVAC_RIGHT_SEAT_HEAT_ALT = 8;
    public static final int CMD_HVAC_POWER = 9;
    public static final int CMD_HVAC_AC = 18;
    public static final int CMD_HVAC_OUTSIDE_TEMP_C = 19;
    public static final int CMD_HVAC_OUTSIDE_TEMP_20 = 20;
    public static final int CMD_HVAC_OUTSIDE_TEMP_21 = 21;
    public static final int CMD_HVAC_OUTSIDE_TEMP_24 = 24;
    public static final int CMD_HVAC_OUTSIDE_TEMP_F = 27;
    public static final int CMD_HVAC_FRONT_GLASS_HEAT = 65;
    public static final int CMD_HVAC_SEAT_HEAT_66 = 66;
    public static final int CMD_HVAC_SEAT_HEAT_67 = 67;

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
            1, 3, 4, 5, 6, 7, 8, 9, 18, 19, 20, 21, 24, 27, 65, 66, 67, 80
    };
    private static final int[] CAR_SETTING_SUB_IDS = {
            93, 94, 95, 96, 160
    };
    private static final int[] READONLY_SUB_IDS = {
            13, 14, 60, 62, 74
    };

    public interface Listener {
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

    // Live signals.
    private volatile int engineState = VALUE_UNKNOWN;
    private volatile int engineRpm = VALUE_UNKNOWN;
    private volatile int remoteStart = VALUE_UNKNOWN;
    private volatile int ignition = VALUE_UNKNOWN;
    private volatile int carPowerMode = VALUE_UNKNOWN;
    private volatile int outsideTempC = INVALID_TEMP;      // HVAC 19
    private volatile int outsideTemp20 = INVALID_TEMP;     // HVAC 20
    private volatile int outsideTemp21 = INVALID_TEMP;     // HVAC 21
    private volatile int outsideTemp24 = INVALID_TEMP;     // HVAC 24
    private volatile int outsideTempF = INVALID_TEMP;      // HVAC 27
    private volatile int strMcuMode = VALUE_UNKNOWN;

    // Read-back state of actuators.
    private volatile int hvacPower = VALUE_UNKNOWN;
    private volatile int hvacAuto = VALUE_UNKNOWN;
    private volatile int hvacAc = VALUE_UNKNOWN;
    private volatile int frontGlassHeat = VALUE_UNKNOWN;
    private volatile int steeringWheelHeat = VALUE_UNKNOWN;
    private volatile int driverSeatHeat = VALUE_UNKNOWN;
    private volatile int passengerSeatHeat = VALUE_UNKNOWN;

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

    public void start() {
        synchronized (initLock) {
            if (started) {
                return;
            }
            started = true;
            try {
                vdbus = VDBus.getDefault();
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
            }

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
        } catch (Throwable t) {
            Log.w(TAG, "subscribeCarInfo failed", t);
        }
    }

    private static Bundle bundleWithIds(int[] ids) {
        Bundle bundle = new Bundle();
        bundle.putIntArray(KEY_CMD_ID_ARRAY, ids);
        return bundle;
    }

    public void poll() {
        if (!started || !inited || vdbus == null) {
            return;
        }
        boolean changed = false;
        int step = pollCounter++;

        if (carInfoConnected) {
            changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_ENGINE_STATE);
            changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_ENGINE_RPM);
            changed |= pollValue(MODULE_HVAC, CMD_HVAC_OUTSIDE_TEMP_C);
            changed |= pollValue(MODULE_HVAC, CMD_HVAC_OUTSIDE_TEMP_F);

            if (step % 4 == 0) {
                changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_IGNITION);
                changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_CAR_POWER_MODE);
                changed |= pollValue(MODULE_READONLY_INFO, CMD_READONLY_REMOTE_START);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_OUTSIDE_TEMP_20);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_OUTSIDE_TEMP_21);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_OUTSIDE_TEMP_24);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_POWER);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_AC);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_AUTO);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_FRONT_GLASS_HEAT);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_DRIVER_SEAT_HEAT);
                changed |= pollValue(MODULE_HVAC, CMD_HVAC_PASSENGER_SEAT_HEAT);
                changed |= pollValue(MODULE_CAR_SETTING, CMD_CAR_STEERING_WHEEL_HEAT);
            }
        }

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

    private static int[] readValues(Bundle payload) {
        try {
            int[] values = payload.getIntArray(KEY_VALUE);
            if (values != null && values.length > 0) {
                return values;
            }
        } catch (Throwable ignored) {
        }
        try {
            int scalar = payload.getInt(KEY_VALUE, VALUE_UNKNOWN);
            if (scalar != VALUE_UNKNOWN) {
                return new int[]{scalar};
            }
        } catch (Throwable ignored) {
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
                        case CMD_HVAC_OUTSIDE_TEMP_20:
                            return setIfChanged(outsideTemp20, value, v -> outsideTemp20 = v);
                        case CMD_HVAC_OUTSIDE_TEMP_21:
                            return setIfChanged(outsideTemp21, value, v -> outsideTemp21 = v);
                        case CMD_HVAC_OUTSIDE_TEMP_24:
                            return setIfChanged(outsideTemp24, value, v -> outsideTemp24 = v);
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
            outsideTemp20 = INVALID_TEMP;
            outsideTemp21 = INVALID_TEMP;
            outsideTemp24 = INVALID_TEMP;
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

    public boolean sendCarInfoValue(int module, int cmd, int value) {
        return sendCarInfoValues(module, cmd, new int[]{value});
    }

    public boolean sendCarInfoValues(int module, int cmd, int[] values) {
        if (!started || !inited || !carInfoInstalled || vdbus == null) {
            return false;
        }
        try {
            Bundle payload = new Bundle();
            payload.putInt(KEY_CMD_ID, cmd);
            payload.putIntArray(KEY_VALUE, values);
            vdbus.set(new VDEvent(module, payload));
            Log.i(TAG, "set(" + module + "," + cmd + ") len=" + values.length);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "set(" + module + "," + cmd + ") failed", t);
            return false;
        }
    }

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

    public boolean isStarted() { return started; }
    public boolean isInited() { return inited; }
    public boolean isCarInfoInstalled() { return carInfoInstalled; }
    public boolean isCarInfoConnected() { return carInfoConnected; }
    public boolean isVehicleHalConnected() { return vehicleHalConnected; }
    public long getLastUpdateElapsed() { return lastUpdateElapsed; }
    public int getEngineState() { return engineState; }
    public int getEngineRpm() { return engineRpm; }
    public int getRemoteStart() { return remoteStart; }
    public int getIgnition() { return ignition; }
    public int getCarPowerMode() { return carPowerMode; }

    public boolean hasEngineData() {
        return engineState != VALUE_UNKNOWN || engineRpm != VALUE_UNKNOWN;
    }

    public boolean isEngineRunning() {
        return engineState == 1 || engineRpm > 0;
    }

    /**
     * Outside temperature in Celsius: HVAC 19 on Chery/Jaecoo VDBus uses step 0.5 C
     * with +55 offset (raw 120 -> +5 C), or HVAC 20/21/27 if available.
     */
    public int getOutsideTempC() {
        int rawC = outsideTempC;
        if (rawC != INVALID_TEMP && rawC >= 0 && rawC <= 260) {
            return (int) Math.round(rawC * 0.5d) - 55;
        }
        int f = outsideTempF;
        if (f != INVALID_TEMP && f >= -76 && f <= 212) {
            return (int) Math.round((f - 32.0d) * 5.0d / 9.0d);
        }
        return INVALID_TEMP;
    }

    public String getTempDiagnostics() {
        return "raw19=" + fmtRaw(outsideTempC)
                + ", 20=" + fmtRaw(outsideTemp20)
                + ", 21=" + fmtRaw(outsideTemp21)
                + ", 24=" + fmtRaw(outsideTemp24)
                + ", F27=" + fmtRaw(outsideTempF);
    }

    private static String fmtRaw(int v) {
        return v == INVALID_TEMP ? "-" : String.valueOf(v);
    }

    public boolean hasOutsideTemp() {
        return getOutsideTempC() != INVALID_TEMP;
    }

    public boolean isStrActive() {
        return strMcuMode == MCU_MODE_STR;
    }

    public int getStrPowerState() {
        return isStrActive() ? 40 : -1;
    }

    public int getStrMcuMode() { return strMcuMode; }
    public int getHvacPower() { return hvacPower; }
    public int getHvacAuto() { return hvacAuto; }
    public int getHvacAc() { return hvacAc; }
    public int getFrontGlassHeat() { return frontGlassHeat; }
    public int getSteeringWheelHeat() { return steeringWheelHeat; }
    public int getDriverSeatHeat() { return driverSeatHeat; }
    public int getPassengerSeatHeat() { return passengerSeatHeat; }
}
