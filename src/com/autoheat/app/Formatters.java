package com.autoheat.app;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Small formatting helpers shared by the UI, service and notification.
 */
public final class Formatters {
    private Formatters() {
    }

    /** Formats a temperature in degrees Celsius, for example "+5 °C" or "-12 °C". */
    public static String formatTemp(int celsius) {
        if (celsius > 0) {
            return "+" + celsius + " °C";
        }
        return celsius + " °C";
    }

    /** Human-readable list of what will be switched on. Climate is always included. */
    public static String selectedActions(AppSettings settings) {
        List<String> parts = new ArrayList<>();
        parts.add("климат");
        if (settings.isSteeringEnabled()) {
            parts.add("руль");
        }
        if (settings.isDriverSeatEnabled()) {
            parts.add("сиденье водителя");
        }
        if (settings.isPassengerSeatEnabled()) {
            parts.add("сиденье пассажира");
        }
        if (settings.isWindshieldEnabled()) {
            parts.add("лобовое стекло");
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    public static String formatTime(long millis) {
        if (millis <= 0L) {
            return "—";
        }
        SimpleDateFormat format = new SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault());
        return format.format(new Date(millis));
    }
}
