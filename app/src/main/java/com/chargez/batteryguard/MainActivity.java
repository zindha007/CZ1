package com.chargez.batteryguard;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.Display;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.OnBackPressedCallback;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {
    private WebView webView;
    private boolean pageReady = false;
    private boolean launchedAsTrampoline = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExecutor = Executors.newSingleThreadExecutor();

    private Intent lastBatteryIntent = null;
    private int pollIntervalMs = 2500;
    private String pendingToneSlot = "full";
    private volatile String lastBatteryPayload = "";
    private volatile long lastBatteryPushMs = 0L;

    private int lastInsetTop = 0;
    private int lastInsetRight = 0;
    private int lastInsetBottom = 0;
    private int lastInsetLeft = 0;
    private int lastCutoutTop = 0;
    private boolean lastHasCutout = false;
    private String lastInsetSig = "";

    private void runBg(Runnable task) {
        if (bgExecutor.isShutdown() || task == null) return;
        try {
            bgExecutor.execute(task);
        } catch (Exception ignored) {}
    }

    private final OnBackPressedCallback backCallback = new OnBackPressedCallback(true) {
        @Override
        public void handleOnBackPressed() {
            if (pageReady && webView != null && !launchedAsTrampoline) {
                webView.evaluateJavascript("window.handleAndroidBack ? window.handleAndroidBack() : 'exit';", value -> {
                    if (!isEnabled() || isFinishing() || isDestroyed()) return;
                    if (value == null || !value.contains("handled")) {
                        setEnabled(false);
                        getOnBackPressedDispatcher().onBackPressed();
                    }
                });
            } else {
                setEnabled(false);
                getOnBackPressedDispatcher().onBackPressed();
            }
        }
    };

    private final ActivityResultLauncher<Intent> audioPickerLauncher =
        registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                Uri uri = result.getData().getData();
                if (uri != null) {
                    try {
                        getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Exception ignored) {}
                    String displayName = getFileDisplayName(uri);
                    SharedPreferences.Editor ed = getSharedPreferences(BatteryGuardService.PREFS, MODE_PRIVATE).edit();
                    String slot = ("heat".equals(pendingToneSlot) || "low".equals(pendingToneSlot)) ? pendingToneSlot : "full";
                    ed.putString("toneUri_" + slot, uri.toString());
                    ed.putString("toneName_" + slot, displayName);
                    ed.apply();
                    final String js = "window.onCustomToneSelected && window.onCustomToneSelected(" + JSONObject.quote(slot) + ", " + JSONObject.quote(displayName) + ");";
                    runOnUiThread(() -> { if (webView != null) webView.evaluateJavascript(js, null); });
                }
            }
        });

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            lastBatteryIntent = intent;
            pushBatteryUpdate(intent, false);
        }
    };

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            if (lastBatteryIntent != null) {
                pushBatteryUpdate(lastBatteryIntent, true);
            }
            handler.postDelayed(this, pollIntervalMs);
        }
    };

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (getIntent() != null && getIntent().getBooleanExtra("tile_start_guard", false)) {
            getIntent().removeExtra("tile_start_guard");
            launchedAsTrampoline = true;
            BatteryGuardService.setGuardEnabled(this, true);
            BatteryGuardService.startGuard(this);
            moveTaskToBack(true);
            finish();
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                overridePendingTransition(0, 0);
            }
            return;
        }

        setupEdgeToEdge();
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, R.anim.origin_open_enter, R.anim.origin_open_exit);
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, R.anim.origin_close_enter, R.anim.origin_close_exit);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            handler.postDelayed(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!BatteryGuardService.isNotificationEnabled(this)) return;
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 201);
                }
            }, 300);
        }

        webView = new WebView(this);
        setContentView(webView);
        attachSafeInsetsListener();
        getOnBackPressedDispatcher().addCallback(this, backCallback);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);
        webView.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
        webView.setBackgroundColor(Color.parseColor("#0B0B0D"));
        s.setCacheMode(WebSettings.LOAD_CACHE_ELSE_NETWORK);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        requestMaxRefreshRate();

        webView.addJavascriptInterface(new AndroidBatteryBridge(), "AndroidBatteryBridge");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                pageReady = true;
                pushSafeInsetsToWeb(true);
                pushGuardStateToWeb();
                pushHardwareProfile();
                Intent sticky = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (sticky != null) {
                    lastBatteryIntent = sticky;
                    pushBatteryUpdate(sticky, false);
                }
            }
        });

        webView.loadUrl("file:///android_asset/index.html");
        if (BatteryGuardService.isGuardEnabled(this)) {
            BatteryGuardService.startGuard(this);
        } else {
            BatteryGuardService.stopGuard(this);
        }
    }

    private void setupEdgeToEdge() {
        try {
            Window window = getWindow();
            if (window == null) return;
            WindowCompat.setDecorFitsSystemWindows(window, false);
            window.setStatusBarColor(Color.TRANSPARENT);
            window.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.setStatusBarContrastEnforced(false);
                window.setNavigationBarContrastEnforced(false);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                window.setAttributes(lp);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WindowManager.LayoutParams lp = window.getAttributes();
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                window.setAttributes(lp);
            }
            applySystemBarAppearance(false);
        } catch (Exception ignored) {}
    }

    private void applySystemBarAppearance(boolean lightBackground) {
        try {
            Window window = getWindow();
            if (window == null) return;
            WindowInsetsControllerCompat ctrl = WindowCompat.getInsetsController(window, window.getDecorView());
            if (ctrl != null) {
                ctrl.setAppearanceLightStatusBars(lightBackground);
                ctrl.setAppearanceLightNavigationBars(lightBackground);
            }
        } catch (Exception ignored) {}
    }

    private void attachSafeInsetsListener() {
        if (webView == null) return;
        ViewCompat.setOnApplyWindowInsetsListener(webView, (v, windowInsets) -> {
            try {
                Insets bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                Insets cut = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout());
                float density = getResources().getDisplayMetrics().density;
                if (density <= 0f) density = 1f;
                lastInsetTop = Math.max(0, Math.round(bars.top / density));
                lastInsetRight = Math.max(0, Math.round(bars.right / density));
                lastInsetBottom = Math.max(0, Math.round(bars.bottom / density));
                lastInsetLeft = Math.max(0, Math.round(bars.left / density));
                lastCutoutTop = Math.max(0, Math.round(cut.top / density));
                lastHasCutout = (cut.top > 0 || cut.bottom > 0 || cut.left > 0 || cut.right > 0);
                pushSafeInsetsToWeb(false);
            } catch (Exception ignored) {}
            return windowInsets;
        });
        ViewCompat.requestApplyInsets(webView);
    }

    private void pushSafeInsetsToWeb(boolean force) {
        if (!pageReady || webView == null || launchedAsTrampoline) return;
        String sig = lastInsetTop + ":" + lastInsetRight + ":" + lastInsetBottom + ":" + lastInsetLeft + ":" + lastCutoutTop + ":" + lastHasCutout;
        if (!force && sig.equals(lastInsetSig)) return;
        lastInsetSig = sig;
        final String js = "window.onNativeSafeInsets && window.onNativeSafeInsets("
            + lastInsetTop + "," + lastInsetRight + "," + lastInsetBottom + ","
            + lastInsetLeft + "," + lastCutoutTop + "," + lastHasCutout + ");";
        runOnUiThread(() -> {
            if (webView != null && !isFinishing() && !isDestroyed()) {
                webView.evaluateJavascript(js, null);
            }
        });
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!launchedAsTrampoline && webView != null) {
            ViewCompat.requestApplyInsets(webView);
            if (pageReady) {
                pushHardwareProfile();
            }
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra("tile_start_guard", false)) {
            intent.removeExtra("tile_start_guard");
            BatteryGuardService.setGuardEnabled(this, true);
            BatteryGuardService.startGuard(this);
            pushGuardStateToWeb();
            moveTaskToBack(true);
            return;
        }
        if (webView != null && !launchedAsTrampoline) {
            ViewCompat.requestApplyInsets(webView);
            pushGuardStateToWeb();
            pushAlarmStateToWeb();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (launchedAsTrampoline) return;
        backCallback.setEnabled(true);
        Intent sticky = ContextCompat.registerReceiver(this, batteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED);
        if (sticky != null) {
            lastBatteryIntent = sticky;
            pushBatteryUpdate(sticky, false);
        }
        handler.postDelayed(pollRunnable, pollIntervalMs);
        pushGuardStateToWeb();
        pushAlarmStateToWeb();
        if (webView != null) {
            ViewCompat.requestApplyInsets(webView);
        }
        if (pageReady) {
            pushHardwareProfile();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !launchedAsTrampoline) {
            pushGuardStateToWeb();
            pushAlarmStateToWeb();
            if (webView != null) {
                ViewCompat.requestApplyInsets(webView);
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(batteryReceiver); } catch (Exception ignored) {}
        handler.removeCallbacks(pollRunnable);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        try { bgExecutor.shutdownNow(); } catch (Exception ignored) {}
    }

    private void pushGuardStateToWeb() {
        if (!pageReady || webView == null) return;
        boolean enabled = BatteryGuardService.isGuardEnabled(this);
        final String js = "window.onNativeTileSync && window.onNativeTileSync(" + enabled + ");";
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(js, null);
        });
    }

    private void pushAlarmStateToWeb() {
        if (!pageReady || webView == null) return;
        if (!BatteryGuardService.isAlarmActive()) {
            runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript("window.onNativeAlarmStopped && window.onNativeAlarmStopped();", null);
            });
        }
    }

    private String getFileDisplayName(Uri uri) {
        String name = "Custom Storage Audio";
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String found = cursor.getString(idx);
                    if (found != null && !found.trim().isEmpty()) name = found;
                }
            }
        } catch (Exception ignored) {}
        return name;
    }

    @SuppressWarnings("deprecation")
    private void requestMaxRefreshRate() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                Display display = getWindowManager().getDefaultDisplay();
                if (display != null) {
                    Display.Mode[] modes = display.getSupportedModes();
                    float maxHz = display.getRefreshRate();
                    for (Display.Mode m : modes) {
                        if (m.getRefreshRate() > maxHz) maxHz = m.getRefreshRate();
                    }
                    WindowManager.LayoutParams lp = getWindow().getAttributes();
                    lp.preferredRefreshRate = maxHz;
                    getWindow().setAttributes(lp);
                }
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private float readRefreshRateSafe() {
        try {
            Display d = getWindowManager().getDefaultDisplay();
            if (d != null) return d.getRefreshRate();
        } catch (Exception ignored) {}
        return 60f;
    }

    private void pushHardwareProfile() {
        if (!pageReady || webView == null || bgExecutor.isShutdown()) return;
        final float hz = readRefreshRateSafe();
        runBg(() -> {
            try {
                String mfg = Build.MANUFACTURER != null ? Build.MANUFACTURER.trim() : "";
                String mdl = Build.MODEL != null ? Build.MODEL.trim() : "Android";
                String fullModel = mdl.toLowerCase(Locale.ROOT).startsWith(mfg.toLowerCase(Locale.ROOT)) ? mdl : (mfg + " " + mdl).trim();

                double ramGb = 4.0;
                boolean isLowRam = false;
                try {
                    ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
                    if (am != null) {
                        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                        am.getMemoryInfo(mi);
                        ramGb = mi.totalMem / (1024.0 * 1024.0 * 1024.0);
                        isLowRam = am.isLowRamDevice();
                    }
                } catch (Exception ignored) {}

                int cores = Runtime.getRuntime().availableProcessors();
                boolean ignoringOpt = true;
                boolean powerSaveMode = false;
                try {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    if (pm != null) {
                        ignoringOpt = pm.isIgnoringBatteryOptimizations(getPackageName());
                        powerSaveMode = pm.isPowerSaveMode();
                    }
                } catch (Exception ignored) {}

                String soc = "";
                String socMfg = "";
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (Build.SOC_MODEL != null && !Build.UNKNOWN.equalsIgnoreCase(Build.SOC_MODEL)) {
                        soc = Build.SOC_MODEL.trim();
                    }
                    if (Build.SOC_MANUFACTURER != null && !Build.UNKNOWN.equalsIgnoreCase(Build.SOC_MANUFACTURER)) {
                        socMfg = Build.SOC_MANUFACTURER.trim();
                    }
                }
                String hardware = Build.HARDWARE != null ? Build.HARDWARE.trim() : "";
                String board = Build.BOARD != null ? Build.BOARD.trim() : "";

                int webviewMajor = 0;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    try {
                        PackageInfo pkg = WebView.getCurrentWebViewPackage();
                        if (pkg != null && pkg.versionName != null) {
                            String[] parts = pkg.versionName.split("\\.");
                            if (parts.length > 0) {
                                webviewMajor = Integer.parseInt(parts[0].replaceAll("[^0-9]", ""));
                            }
                        }
                    } catch (Exception ignored) {}
                }

                boolean reducedMotion = false;
                try {
                    float scale = Settings.Global.getFloat(getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f);
                    reducedMotion = scale <= 0.0f;
                } catch (Exception ignored) {}

                JSONObject obj = new JSONObject();
                obj.put("model", fullModel);
                obj.put("ramGb", Math.round(ramGb * 10.0) / 10.0);
                obj.put("cpuCores", cores);
                obj.put("refreshHz", Math.round(hz));
                obj.put("androidVer", "Android " + Build.VERSION.RELEASE);
                obj.put("sdkInt", Build.VERSION.SDK_INT);
                obj.put("soc", soc);
                obj.put("socManufacturer", socMfg);
                obj.put("hardware", hardware);
                obj.put("board", board);
                obj.put("isLowRam", isLowRam);
                obj.put("webviewMajor", webviewMajor);
                obj.put("reducedMotion", reducedMotion);
                obj.put("powerSaveMode", powerSaveMode);
                obj.put("ignoringBatteryOpt", ignoringOpt);

                final String js = "window.onNativeHardwareProfile && window.onNativeHardwareProfile(" + JSONObject.quote(obj.toString()) + ");";
                runOnUiThread(() -> {
                    if (webView != null && !isFinishing() && !isDestroyed()) {
                        webView.evaluateJavascript(js, null);
                    }
                });
            } catch (Exception ignored) {}
        });
    }

    private void pushBatteryUpdate(Intent intent, final boolean dedup) {
        if (!pageReady || webView == null || intent == null || bgExecutor.isShutdown()) return;
        final int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
        final int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        final int pct = (scale > 0) ? Math.round((level * 100f) / scale) : 0;
        final float tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) / 10f;
        final int voltageMv = intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 4000);
        final int statusInt = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        final int pluggedInt = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        final int healthInt = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD);
        String rawTech = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
        final String tech = (rawTech == null || rawTech.isEmpty()) ? "Li-ion" : rawTech;

        runBg(() -> {
            try {
                boolean isCharging = statusInt == BatteryManager.BATTERY_STATUS_CHARGING || statusInt == BatteryManager.BATTERY_STATUS_FULL;
                String statusStr = "Discharging";
                if (statusInt == BatteryManager.BATTERY_STATUS_CHARGING) statusStr = "Charging";
                else if (statusInt == BatteryManager.BATTERY_STATUS_FULL) statusStr = "Full";
                else if (statusInt == BatteryManager.BATTERY_STATUS_NOT_CHARGING) statusStr = "Not Charging";

                String pluggedStr = "On Battery";
                if (pluggedInt == BatteryManager.BATTERY_PLUGGED_AC) pluggedStr = "AC Fast Charge";
                else if (pluggedInt == BatteryManager.BATTERY_PLUGGED_USB) pluggedStr = "USB Charge";
                else if (pluggedInt == BatteryManager.BATTERY_PLUGGED_WIRELESS) pluggedStr = "Wireless";

                String healthStr = "Good";
                switch (healthInt) {
                    case BatteryManager.BATTERY_HEALTH_OVERHEAT: healthStr = "Overheat"; break;
                    case BatteryManager.BATTERY_HEALTH_DEAD: healthStr = "Dead"; break;
                    case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE: healthStr = "Over Voltage"; break;
                    case BatteryManager.BATTERY_HEALTH_COLD: healthStr = "Cold"; break;
                    case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE: healthStr = "Failure"; break;
                }

                int currentMa = 0;
                try {
                    BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE);
                    if (bm != null) {
                        int microAmps = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                        currentMa = Math.abs(microAmps) > 10000 ? (microAmps / 1000) : microAmps;
                        if (isCharging && currentMa < 0) currentMa = Math.abs(currentMa);
                    }
                } catch (Exception ignored) {}

                JSONObject obj = new JSONObject();
                obj.put("level", pct);
                obj.put("temperature", tempC);
                obj.put("voltageMv", voltageMv);
                obj.put("currentMa", currentMa);
                obj.put("isCharging", isCharging);
                obj.put("status", statusStr);
                obj.put("plugged", pluggedStr);
                obj.put("health", healthStr);
                obj.put("technology", tech);

                String payload = obj.toString();
                long now = System.currentTimeMillis();
                if (dedup && payload.equals(lastBatteryPayload) && (now - lastBatteryPushMs) < 30000L) {
                    return;
                }
                lastBatteryPayload = payload;
                lastBatteryPushMs = now;

                final String js = "window.onNativeBatteryUpdate && window.onNativeBatteryUpdate(" + JSONObject.quote(payload) + ");";
                runOnUiThread(() -> {
                    if (webView != null && !isFinishing() && !isDestroyed()) {
                        webView.evaluateJavascript(js, null);
                    }
                });
            } catch (Exception ignored) {}
        });
    }

    private class AndroidBatteryBridge {
        @JavascriptInterface
        public boolean isGuardEnabled() {
            return BatteryGuardService.isGuardEnabled(MainActivity.this);
        }

        @JavascriptInterface
        public void updateAlarmSettings(
            int targetPct, boolean fullAlarm, boolean heatAlarm, int heatLimit,
            boolean lowAlarm, int lowLimit, String alertMode, int alarmVolume,
            boolean voiceAlert, boolean autoStopUnplug, boolean autoOpenOnPlug
        ) {
            SharedPreferences.Editor ed = getSharedPreferences(BatteryGuardService.PREFS, MODE_PRIVATE).edit();
            ed.putInt("targetPct", targetPct);
            ed.putBoolean("fullAlarm", fullAlarm);
            ed.putBoolean("heatAlarm", heatAlarm);
            ed.putInt("heatLimit", heatLimit);
            ed.putBoolean("lowAlarm", lowAlarm);
            ed.putInt("lowLimit", lowLimit);
            ed.putString("alertMode", alertMode != null ? alertMode : "voice_only");
            ed.putInt("alarmVolume", Math.max(25, Math.min(100, alarmVolume)));
            ed.putBoolean("voiceAlert", voiceAlert);
            ed.putBoolean("autoStopUnplug", autoStopUnplug);
            ed.putBoolean("autoOpenOnPlug", autoOpenOnPlug);
            ed.apply();
            BatteryGuardService.requestTileRefresh(MainActivity.this);
        }

        @JavascriptInterface
        public void updateVoiceSettings(
            String voiceStyle, String voiceBoostLevel, int voiceVolume,
            int voicePitchPct, int voiceRatePct
        ) {
            SharedPreferences.Editor ed = getSharedPreferences(BatteryGuardService.PREFS, MODE_PRIVATE).edit();
            ed.putString("voiceStyle", BatteryGuardService.normalizeStyle(voiceStyle));
            ed.putString("voiceBoostLevel", BatteryGuardService.normalizeBoostLevel(voiceBoostLevel));
            ed.putInt("voiceVolume", Math.max(50, Math.min(100, voiceVolume)));
            ed.putInt("voicePitchPct", Math.max(65, Math.min(160, voicePitchPct)));
            ed.putInt("voiceRatePct", Math.max(80, Math.min(125, voiceRatePct)));
            ed.apply();
        }

        @JavascriptInterface
        public void testVoiceAnnouncement(String alarmType) {
            String slot = ("heat".equals(alarmType) || "low".equals(alarmType)) ? alarmType : "full";
            BatteryGuardService.speakVoiceOnly(MainActivity.this, slot);
        }

        @JavascriptInterface
        public void setPollIntervalMs(int ms) {
            pollIntervalMs = Math.max(1200, Math.min(8000, ms));
        }

        @JavascriptInterface
        public void setWebBackgroundHex(String hex) {
            if (hex == null || !hex.matches("^#[0-9a-fA-F]{6}$")) return;
            try {
                final int color = Color.parseColor(hex);
                final double lum = (0.299 * Color.red(color)) + (0.587 * Color.green(color)) + (0.114 * Color.blue(color));
                final boolean isLight = lum > 165.0;
                runOnUiThread(() -> {
                    if (webView != null && !isFinishing() && !isDestroyed()) {
                        webView.setBackgroundColor(color);
                        applySystemBarAppearance(isLight);
                    }
                });
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void setNotificationsEnabled(boolean enabled) {
            BatteryGuardService.setNotificationEnabled(MainActivity.this, enabled);
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(() -> {
                try {
                    Intent intent;
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        BatteryGuardService.ensureChannels(MainActivity.this);
                        boolean notifOn = BatteryGuardService.isNotificationEnabled(MainActivity.this);
                        if (!notifOn) {
                            intent = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
                            intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                            intent.putExtra(Settings.EXTRA_CHANNEL_ID, BatteryGuardService.CHANNEL_SILENT_ID);
                        } else {
                            intent = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                            intent.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                        }
                    } else {
                        intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                    }
                    startActivity(intent);
                } catch (Exception ignored) {
                    try {
                        Intent fallback = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                        startActivity(fallback);
                    } catch (Exception ignored2) {}
                }
            });
        }

        @JavascriptInterface
        public void requestIgnoreBatteryOptimization() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    try {
                        Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                        intent.setData(Uri.parse("package:" + getPackageName()));
                        startActivity(intent);
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void ensureAutoLaunchPermission() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(MainActivity.this)) {
                    try {
                        Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
                        startActivity(intent);
                    } catch (Exception ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void pickCustomToneFor(String slot) {
            pendingToneSlot = ("heat".equals(slot) || "low".equals(slot)) ? slot : "full";
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("audio/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/mpeg", "audio/wav", "audio/x-wav", "audio/mp4", "audio/ogg", "audio/aac", "audio/flac", "audio/*"});
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                audioPickerLauncher.launch(intent);
            });
        }

        @JavascriptInterface
        public void clearCustomToneFor(String slot) {
            String s = ("heat".equals(slot) || "low".equals(slot)) ? slot : "full";
            SharedPreferences.Editor ed = getSharedPreferences(BatteryGuardService.PREFS, MODE_PRIVATE).edit();
            ed.remove("toneUri_" + s);
            ed.remove("toneName_" + s);
            ed.apply();
        }

        @JavascriptInterface
        public void startNativeAlarm(String title, String subtitle, String alarmType) {
            String msg = (title != null ? title : "") + ". " + (subtitle != null ? subtitle : "");
            BatteryGuardService.playAlarm(MainActivity.this, msg, alarmType != null ? alarmType : "full");
        }

        @JavascriptInterface
        public void startNativeAlarmTest(String alarmType) {
            BatteryGuardService.playAlarmTest(MainActivity.this, alarmType != null ? alarmType : "full");
        }

        @JavascriptInterface
        public void stopNativeAlarm() {
            BatteryGuardService.stopAlarm();
        }

        @JavascriptInterface
        public void setBackgroundGuard(boolean enabled) {
            BatteryGuardService.setGuardEnabled(MainActivity.this, enabled);
            runOnUiThread(() -> {
                if (enabled) {
                    BatteryGuardService.startGuard(MainActivity.this);
                } else {
                    BatteryGuardService.stopGuard(MainActivity.this);
                }
            });
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void finish() {
        super.finish();
        if (!launchedAsTrampoline && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overridePendingTransition(R.anim.origin_close_enter, R.anim.origin_close_exit);
        }
    }
}
