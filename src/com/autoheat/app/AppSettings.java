package com.autoheat.app;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persistent user settings and last operation result.
 */
public final class AppSettings {
    private static final String PREFS_NAME = "autoheat_settings";

    public static final int DEFAULT_THRESHOLD_C = 5;
    public static final int MIN_THRESHOLD_C = -30;
    public static final int MAX_THRESHOLD_C = 20;

    private static final String KEY_STEERING = "steering_wheel_heat";
    private static final String KEY_DRIVER_SEAT = "driver_seat_heat";
    private static final String KEY_PASSENGER_SEAT = "passenger_seat_heat";
    private static final String KEY_WINDSHIELD = "windshield_heat";
    private static final String KEY_THRESHOLD_C = "threshold_c";
    private static final String KEY_LAST_RESULT = "last_result";
    private static final String KEY_LAST_RESULT_TIME = "last_result_time";

    private final SharedPreferences prefs;

    public AppSettings(Context context) {
        this.prefs = context.getApplicationContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isSteeringEnabled() {
        return prefs.getBoolean(KEY_STEERING, true);
    }

    public void setSteeringEnabled(boolean value) {
        prefs.edit().putBoolean(KEY_STEERING, value).apply();
    }

    public boolean isDriverSeatEnabled() {
        return prefs.getBoolean(KEY_DRIVER_SEAT, true);
    }

    public void setDriverSeatEnabled(boolean value) {
        prefs.edit().putBoolean(KEY_DRIVER_SEAT, value).apply();
    }

    public boolean isPassengerSeatEnabled() {
        return prefs.getBoolean(KEY_PASSENGER_SEAT, false);
    }

    public void setPassengerSeatEnabled(boolean value) {
        prefs.edit().putBoolean(KEY_PASSENGER_SEAT, value).apply();
    }

    public boolean isWindshieldEnabled() {
        return prefs.getBoolean(KEY_WINDSHIELD, true);
    }

    public void setWindshieldEnabled(boolean value) {
        prefs.edit().putBoolean(KEY_WINDSHIELD, value).apply();
    }

    public int getThresholdC() {
        int value = prefs.getInt(KEY_THRESHOLD_C, DEFAULT_THRESHOLD_C);
        return clampThreshold(value);
    }

    public boolean setThresholdC(int value) {
        if (value < MIN_THRESHOLD_C || value > MAX_THRESHOLD_C) {
            return false;
        }
        prefs.edit().putInt(KEY_THRESHOLD_C, value).apply();
        return true;
    }

    public String getLastResult() {
        return prefs.getString(KEY_LAST_RESULT, "");
    }

    public long getLastResultTime() {
        return prefs.getLong(KEY_LAST_RESULT_TIME, 0L);
    }

    public void setLastResult(String text) {
        prefs.edit()
                .putString(KEY_LAST_RESULT, text == null ? "" : text)
                .putLong(KEY_LAST_RESULT_TIME, System.currentTimeMillis())
                .apply();
    }

    public static int clampThreshold(int value) {
        if (value < MIN_THRESHOLD_C) {
            return MIN_THRESHOLD_C;
        }
        if (value > MAX_THRESHOLD_C) {
            return MAX_THRESHOLD_C;
        }
        return value;
    }
}
