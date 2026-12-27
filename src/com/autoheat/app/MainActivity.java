package com.autoheat.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/**
 * Main settings screen for AutoHeat (standard Android View, no AppCompat).
 *
 * <ul>
 *   <li>Opens {@link AutoHeatService#ACTION_START} so the monitor is running.</li>
 *   <li>Shows VDBus connection state (CAR_INFO / VEHICLE_HAL), engine state, outside
 *       temperature, STR/screen mode and the last result from {@link AppSettings}.</li>
 *   <li>Switches for steering wheel / driver seat / passenger seat / windshield heat and
 *       threshold buttons (-/+ from -30 to +20 °C). Changes send
 *       {@link AutoHeatService#ACTION_SETTINGS_CHANGED} to the service.</li>
 *   <li>Big "Тест обогревов сейчас" button starts {@link AutoHeatService#startTest(Context)}.</li>
 * </ul>
 */
public class MainActivity extends Activity implements VDBusController.Listener {
    private static final long STATUS_REFRESH_MS = 2000L;

    private TextView tvVdbus;
    private TextView tvEngine;
    private TextView tvTemp;
    private TextView tvStr;
    private TextView tvLastResult;
    private Switch swSteering;
    private Switch swDriverSeat;
    private Switch swPassengerSeat;
    private Switch swWindshield;
    private TextView tvThreshold;
    private Button btnTest;

    private int thresholdC;
    private final Handler uiHandler = new Handler();
    private final Runnable statusRunnable = this::refreshStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Make sure the monitor service is running when the settings screen opens.
        AutoHeatService.startWithAction(this, AutoHeatService.ACTION_START);

        buildUi();
        refreshStatus();
    }

    @Override
    protected void onStart() {
        super.onStart();
        VDBusController.getInstance(this).addListener(this);
        uiHandler.postDelayed(statusRunnable, STATUS_REFRESH_MS);
    }

    @Override
    protected void onStop() {
        super.onStop();
        VDBusController.getInstance(this).removeListener(this);
        uiHandler.removeCallbacks(statusRunnable);
    }

    // ---- UI build -------------------------------------------------------

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(20, 20, 20, 20);

        // ---- Title ----
        TextView title = new TextView(this);
        title.setText("AutoHeat — обогрев при автозапуске");
        title.setTextSize(20f);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("Статус VDBus, двигателя, температуры и последнего действия обновляется автоматически.");
        sub.setTextSize(14f);
        sub.setTextColor(0xFF666666);
        root.addView(sub);

        root.addView(makeSpacer());

        // ---- Status block ----
        TextView statusHeader = new TextView(this);
        statusHeader.setText("Статус");
        statusHeader.setTextSize(16f);
        statusHeader.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(statusHeader);

        tvVdbus = new TextView(this);
        tvVdbus.setTextSize(15f);
        root.addView(tvVdbus);

        tvEngine = new TextView(this);
        tvEngine.setTextSize(15f);
        root.addView(tvEngine);

        tvTemp = new TextView(this);
        tvTemp.setTextSize(15f);
        root.addView(tvTemp);

        tvStr = new TextView(this);
        tvStr.setTextSize(15f);
        root.addView(tvStr);

        tvLastResult = new TextView(this);
        tvLastResult.setTextSize(15f);
        tvLastResult.setTextColor(0xFF1A73E8);
        root.addView(tvLastResult);

        root.addView(makeSpacer());

        // ---- Heater zones ----
        TextView zonesHeader = new TextView(this);
        zonesHeader.setText("Обогреваемые зоны");
        zonesHeader.setTextSize(16f);
        zonesHeader.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(zonesHeader);

        final AppSettings settings = new AppSettings(this);

        swSteering = makeSwitch("Руль", settings.isSteeringEnabled());
        swSteering.setOnCheckedChangeListener((button, checked) -> {
            settings.setSteeringEnabled(checked);
            sendSettingsChanged();
        });
        root.addView(swSteering);

        swDriverSeat = makeSwitch("Сиденье водителя", settings.isDriverSeatEnabled());
        swDriverSeat.setOnCheckedChangeListener((button, checked) -> {
            settings.setDriverSeatEnabled(checked);
            sendSettingsChanged();
        });
        root.addView(swDriverSeat);

        swPassengerSeat = makeSwitch("Сиденье пассажира", settings.isPassengerSeatEnabled());
        swPassengerSeat.setOnCheckedChangeListener((button, checked) -> {
            settings.setPassengerSeatEnabled(checked);
            sendSettingsChanged();
        });
        root.addView(swPassengerSeat);

        swWindshield = makeSwitch("Лобовое стекло", settings.isWindshieldEnabled());
        swWindshield.setOnCheckedChangeListener((button, checked) -> {
            settings.setWindshieldEnabled(checked);
            sendSettingsChanged();
        });
        root.addView(swWindshield);

        root.addView(makeSpacer());

        // ---- Threshold ----
        TextView thrHeader = new TextView(this);
        thrHeader.setText("Порог включения (улица ниже этого значения, °C)");
        thrHeader.setTextSize(16f);
        thrHeader.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(thrHeader);

        LinearLayout thrRow = new LinearLayout(this);
        thrRow.setOrientation(LinearLayout.HORIZONTAL);
        thrRow.setGravity(Gravity.CENTER_VERTICAL);

        Button btnMinus = new Button(this);
        btnMinus.setText("−");
        btnMinus.setTextSize(20f);
        btnMinus.setPadding(16, 8, 16, 8);
        btnMinus.setOnClickListener(v -> {
            thresholdC = Math.max(AppSettings.MIN_THRESHOLD_C, thresholdC - 1);
            settings.setThresholdC(thresholdC);
            tvThreshold.setText(Formatters.formatTemp(thresholdC));
            sendSettingsChanged();
        });
        thrRow.addView(btnMinus);

        tvThreshold = new TextView(this);
        tvThreshold.setTextSize(22f);
        tvThreshold.setTypeface(null, android.graphics.Typeface.BOLD);
        tvThreshold.setPadding(16, 0, 16, 0);
        thrRow.addView(tvThreshold);

        Button btnPlus = new Button(this);
        btnPlus.setText("+");
        btnPlus.setTextSize(20f);
        btnPlus.setPadding(16, 8, 16, 8);
        btnPlus.setOnClickListener(v -> {
            thresholdC = Math.min(AppSettings.MAX_THRESHOLD_C, thresholdC + 1);
            settings.setThresholdC(thresholdC);
            tvThreshold.setText(Formatters.formatTemp(thresholdC));
            sendSettingsChanged();
        });
        thrRow.addView(btnPlus);
        root.addView(thrRow);

        root.addView(makeSpacer());

        // ---- Test button ----
        btnTest = new Button(this);
        btnTest.setText("Тест обогревов сейчас");
        btnTest.setTextSize(18f);
        btnTest.setPadding(0, 16, 0, 16);
        btnTest.setBackgroundColor(0xFF1A73E8);
        btnTest.setTextColor(0xFFFFFFFF);
        btnTest.setOnClickListener(v -> {
            btnTest.setEnabled(false);
            btnTest.setText("Тест выполняется…");
            AutoHeatService.startTest(this);
            // Re-enable and refresh status after the test has had time to complete.
            uiHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    btnTest.setEnabled(true);
                    btnTest.setText("Тест обогревов сейчас");
                    refreshStatus();
                }
            }, 6000L);
        });
        root.addView(btnTest);

        scroll.addView(root);
        setContentView(scroll);
    }

    private Switch makeSwitch(String label, boolean checked) {
        Switch sw = new Switch(this);
        sw.setText(label);
        sw.setChecked(checked);
        sw.setTextSize(16f);
        return sw;
    }

    private View makeSpacer() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 14));
        return v;
    }

    // ---- Actions --------------------------------------------------------

    private void sendSettingsChanged() {
        Intent intent = new Intent(this, AutoHeatService.class);
        intent.setAction(AutoHeatService.ACTION_SETTINGS_CHANGED);
        try {
            startForegroundService(intent);
        } catch (Throwable t) {
            startService(intent);
        }
    }

    // ---- Status refresh -------------------------------------------------

    private void refreshStatus() {
        VDBusController c = VDBusController.getInstance(this);
        if (c == null) {
            return;
        }

        AppSettings settings = new AppSettings(this);

        // VDBus connection state.
        StringBuilder vdbus = new StringBuilder("VDBus: ");
        if (!c.isStarted()) {
            vdbus.append("не инициализирован");
        } else if (!c.isCarInfoInstalled()) {
            vdbus.append("CAR_INFO не установлен");
        } else if (!c.isCarInfoConnected()) {
            vdbus.append("CAR_INFO не подключён");
        } else if (!c.isVehicleHalConnected()) {
            vdbus.append("CAR_INFO подключён, VEHICLE_HAL нет");
        } else {
            vdbus.append("CAR_INFO + VEHICLE_HAL подключены");
        }
        tvVdbus.setText(vdbus.toString());

        // Engine state.
        boolean running = c.isEngineRunning();
        boolean hasData = c.hasEngineData();
        StringBuilder engine = new StringBuilder("Двигатель: ");
        if (!hasData) {
            engine.append("нет данных");
        } else if (running) {
            engine.append("работает (READONLY 74 = 1 или об/мин > 0)");
        } else {
            engine.append("остановлен");
        }
        tvEngine.setText(engine.toString());

        // Outside temperature.
        StringBuilder temp = new StringBuilder("Улица: ");
        if (c.hasOutsideTemp()) {
            temp.append(Formatters.formatTemp(c.getOutsideTempC()));
        } else {
            temp.append("н/д");
        }
        tvTemp.setText(temp.toString());

        // STR / screen mode.
        StringBuilder str = new StringBuilder("Режим: ");
        if (c.isStrActive()) {
            str.append("STR (сон ГУ, состояние 40)");
        } else if (c.isVehicleHalConnected() && c.getStrPowerState() == 40) {
            str.append("STR (состояние 40)");
        } else {
            str.append("экран вкл / бодрствование");
        }
        tvStr.setText(str.toString());

        // Last result.
        tvLastResult.setText("Последний результат: " + settings.getLastResult());

        // Threshold display.
        thresholdC = settings.getThresholdC();
        tvThreshold.setText(Formatters.formatTemp(thresholdC));

        // Re-schedule periodic refresh.
        if (!isFinishing()) {
            uiHandler.postDelayed(statusRunnable, STATUS_REFRESH_MS);
        }
    }

    @Override
    public void onVdbusStateChanged() {
        // VDBus callbacks may arrive on a binder thread — switch to the UI thread.
        uiHandler.post(this::refreshStatus);
    }
}
