package com.autoheat.app;

import android.app.Application;
import android.util.Log;

public class AutoHeatApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                new AppSettings(this).setLastResult("CRASH: " + Log.getStackTraceString(throwable));
            } catch (Throwable ignored) {}
            System.exit(1);
        });

        try {
            VDBusController.getInstance(this).start();
        } catch (Throwable t) {
            new AppSettings(this).setLastResult("Ошибка старта VDBus: " + t);
        }
    }
}
