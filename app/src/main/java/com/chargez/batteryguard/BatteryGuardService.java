package com.chargez.batteryguard;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.media.audiofx.LoudnessEnhancer;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.service.quicksettings.TileService;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.Locale;
import java.util.Set;

public class BatteryGuardService extends Service {
    public static final String CHANNEL_ID = "chargez_guard_channel";
    public static final String CHANNEL_SILENT_ID = "chargez_guard_silent_channel";
    public static final String PREFS = "chargez_prefs";
    public static final String KEY_GUARD_ENABLED = "guardEnabled";
    public static final String KEY_NOTIF_ENABLED = "notificationsEnabled";
    public static final String ACTION_START = "com.chargez.batteryguard.ACTION_START";
    public static final String ACTION_STOP = "com.chargez.batteryguard.ACTION_STOP";
    public static final String ACTION_STOP_ALARM = "com.chargez.batteryguard.ACTION_STOP_ALARM";
    public static final int NOTIF_ID = 101;

    public static volatile boolean isRunning = false;
    public static volatile boolean startRequested = false;

    private static final Object AUDIO_LOCK = new Object();
    private static final Handler mainHandler = new Handler(Looper.getMainLooper());
    private static Ringtone activeRingtone;
    private static MediaPlayer activeMediaPlayer;
    private static AudioTrack activeChimeTrack;
    private static LoudnessEnhancer activeLoudnessEnhancer;
    private static Vibrator activeVibrator;
    private static TextToSpeech activeTts;
    private static Context appCtxForAudio;
    private static Object activeFocusRequest;
    private static int savedAlarmVol = -1;
    private static float activeToneVolume = 0.95f;
    private static int alarmSessionId = 0;
    private static volatile boolean alarmCurrentlyActive = false;
    private static volatile boolean activeAlarmIsTest = false;
    private static volatile boolean activeAlarmIsVoicePreview = false;
    private static volatile boolean activeHasToneOrVibe = false;
    private static volatile BatteryGuardService activeInstance = null;
    private static String lastTriggeredType = "";
    private static long lastTriggeredMs = 0L;

    private boolean receiverRegistered = false;
    private String lastNotifText = "Monitoring battery & heat...";
    private int lastTriggeredTarget = -1;
    private long lastHeatAlarmTime = 0L;
    private long lastLowAlarmTime = 0L;
    private boolean wasCharging = false;
    private boolean firstBroadcast = true;

    public static boolean isAlarmActive() {
        return alarmCurrentlyActive && !activeAlarmIsVoicePreview;
    }

    public static boolean isNotificationEnabled(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        return sp.getBoolean(KEY_NOTIF_ENABLED, true);
    }

    public static void setNotificationEnabled(Context ctx, boolean enabled) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        sp.edit().putBoolean(KEY_NOTIF_ENABLED, enabled).apply();
        ensureChannels(appCtx);
        refreshNotificationSafe();
    }

    private static boolean shouldStopOnUnplug(boolean justUnplugged, boolean charging) {
        synchronized (AUDIO_LOCK) {
            if (!alarmCurrentlyActive || activeAlarmIsTest || activeAlarmIsVoicePreview) return false;
            if (justUnplugged && !"low".equals(lastTriggeredType)) return true;
            return !charging && "full".equals(lastTriggeredType);
        }
    }

    public static void refreshNotificationSafe() {
        final BatteryGuardService svc = activeInstance;
        if (svc == null) return;
        mainHandler.post(() -> {
            if (!isRunning || !isGuardEnabled(svc)) return;
            try {
                svc.createChannel();
                svc.startForegroundCompat(svc.buildNotification(svc.lastNotifText));
            } catch (Exception ignored) {
                try {
                    NotificationManager nm = (NotificationManager) svc.getSystemService(NOTIFICATION_SERVICE);
                    if (nm != null) nm.notify(NOTIF_ID, svc.buildNotification(svc.lastNotifText));
                } catch (Exception ignored2) {}
            }
        });
    }

    public static boolean isGuardEnabled(Context ctx) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!sp.contains(KEY_GUARD_ENABLED)) {
            return sp.getBoolean("fullAlarm", true);
        }
        return sp.getBoolean(KEY_GUARD_ENABLED, true);
    }

    public static void setGuardEnabled(Context ctx, boolean enabled) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        SharedPreferences.Editor ed = sp.edit().putBoolean(KEY_GUARD_ENABLED, enabled);
        if (enabled) {
            boolean full = sp.getBoolean("fullAlarm", true);
            boolean heat = sp.getBoolean("heatAlarm", true);
            boolean low = sp.getBoolean("lowAlarm", false);
            if (!full && !heat && !low) {
                ed.putBoolean("fullAlarm", true);
            }
        }
        ed.commit();
        requestTileRefresh(ctx);
    }

    public static void requestTileRefresh(Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                TileService.requestListeningState(
                    ctx.getApplicationContext(),
                    new ComponentName(ctx.getApplicationContext(), ChargeZTileService.class)
                );
            }
        } catch (Exception ignored) {}
    }

    public static boolean startGuard(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        try {
            Intent svc = new Intent(appCtx, BatteryGuardService.class);
            svc.setAction(ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appCtx.startForegroundService(svc);
            } else {
                appCtx.startService(svc);
            }
            startRequested = true;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static void stopGuard(Context ctx) {
        Context appCtx = ctx.getApplicationContext();
        isRunning = false;
        startRequested = false;
        stopAlarm();
        try {
            Intent svc = new Intent(appCtx, BatteryGuardService.class);
            svc.setAction(ACTION_STOP);
            appCtx.stopService(svc);
        } catch (Exception ignored) {}
        try {
            NotificationManager nm = (NotificationManager) appCtx.getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
        requestTileRefresh(appCtx);
    }

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (!isGuardEnabled(context)) {
                shutdownSelfCleanly();
                return;
            }
            String action = intent.getAction();
            SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);

            if (Intent.ACTION_POWER_CONNECTED.equals(action)) {
                if (sp.getBoolean("autoOpenOnPlug", true)) {
                    openMainActivity(context);
                }
                return;
            }

            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level < 0 || scale <= 0) return;
            int pct = Math.max(0, Math.min(100, Math.round((level * 100f) / scale)));
            float tempC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) / 10f;
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;

            int targetPct = sp.getInt("targetPct", 80);
            boolean fullAlarm = sp.getBoolean("fullAlarm", true);
            boolean heatAlarm = sp.getBoolean("heatAlarm", true);
            int heatLimit = sp.getInt("heatLimit", 42);
            boolean lowAlarm = sp.getBoolean("lowAlarm", false);
            int lowLimit = sp.getInt("lowLimit", 20);
            boolean autoStopUnplug = sp.getBoolean("autoStopUnplug", true);
            boolean autoOpenOnPlug = sp.getBoolean("autoOpenOnPlug", true);

            boolean justUnplugged = !firstBroadcast && wasCharging && !charging;
            if (!firstBroadcast && charging && !wasCharging && autoOpenOnPlug) {
                openMainActivity(context);
            }
            wasCharging = charging;
            firstBroadcast = false;

            updateNotification(pct, tempC, targetPct, charging);

            if (autoStopUnplug && shouldStopOnUnplug(justUnplugged, charging)) {
                stopAlarm();
            }

            if (!charging || pct < targetPct) {
                lastTriggeredTarget = -1;
            }
            if (charging || pct > lowLimit + 2) {
                lastLowAlarmTime = 0L;
            }

            long now = System.currentTimeMillis();
            if (fullAlarm && charging && pct >= targetPct && lastTriggeredTarget != targetPct) {
                lastTriggeredTarget = targetPct;
                String msg = buildVoiceMessage(context, "full", pct, tempC);
                playAlarmInternal(context, msg, "full", false, false);
            } else if (heatAlarm && tempC >= heatLimit && (now - lastHeatAlarmTime > 180000L)) {
                lastHeatAlarmTime = now;
                String msg = buildVoiceMessage(context, "heat", pct, tempC);
                playAlarmInternal(context, msg, "heat", false, false);
            } else if (lowAlarm && !charging && pct > 0 && pct <= lowLimit && (now - lastLowAlarmTime > 300000L)) {
                lastLowAlarmTime = now;
                String msg = buildVoiceMessage(context, "low", pct, tempC);
                playAlarmInternal(context, msg, "low", false, false);
            }
        }
    };

    private void openMainActivity(Context context) {
        try {
            Intent launch = new Intent(context, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            context.startActivity(launch);
        } catch (Exception ignored) {}
    }

    public static String normalizeStyle(String raw) {
        if (raw == null) return "classic";
        switch (raw) {
            case "jarvis": return "butler";
            case "trendy": return "bestie";
            case "funny": return "kid";
            case "boss": return "hero";
            case "bhai":
            case "hero":
            case "reel":
            case "bestie":
            case "butler":
            case "squeak":
            case "chipmunk":
            case "kid":
            case "bot":
            case "notify_ping":
            case "notify_pop":
            case "notify_game":
            case "notify_soft":
            case "classic":
            case "tamil":
            case "tanglish":
                return raw;
            default:
                return "classic";
        }
    }

    public static String normalizeBoostLevel(String raw) {
        if ("normal".equals(raw)) return "normal";
        if ("high".equals(raw)) return "high";
        return "max";
    }

    private static int defaultPitchPct(String style) {
        switch (style) {
            case "bhai": return 88;
            case "hero": return 80;
            case "reel": return 106;
            case "bestie": return 114;
            case "butler": return 82;
            case "squeak": return 148;
            case "chipmunk": return 152;
            case "kid": return 134;
            case "bot": return 124;
            case "notify_ping": return 102;
            case "notify_pop": return 108;
            case "notify_game": return 104;
            case "notify_soft": return 98;
            case "tanglish": return 104;
            default: return 100;
        }
    }

    private static int defaultRatePct(String style) {
        switch (style) {
            case "bhai": return 100;
            case "hero": return 95;
            case "reel": return 104;
            case "bestie": return 103;
            case "butler": return 96;
            case "squeak": return 112;
            case "chipmunk": return 116;
            case "kid": return 106;
            case "bot": return 104;
            case "notify_ping": return 100;
            case "notify_pop": return 102;
            case "notify_game": return 104;
            case "notify_soft": return 96;
            case "tamil": return 95;
            case "tanglish": return 100;
            default: return 96;
        }
    }

    public static String buildVoiceMessage(Context ctx, String alarmType, int pct, float tempC) {
        SharedPreferences sp = ctx.getApplicationContext().getSharedPreferences(PREFS, MODE_PRIVATE);
        String style = normalizeStyle(sp.getString("voiceStyle", "classic"));
        String slot = ("heat".equals(alarmType) || "low".equals(alarmType)) ? alarmType : "full";
        String t = String.format(Locale.US, "%.1f", tempC);

        switch (style) {
            case "bhai":
                if ("heat".equals(slot)) return "Alert bhai! " + t + " degree full heat! Charger-a odane kalatti vidu!";
                if ("low".equals(slot)) return "Bhai, battery " + pct + " percent down! Seekiram charger podu bhai!";
                return "Ae bhai! Charge full aayiduchu, " + pct + " percent! Mass-aa charger-a unplug pannu bhai!";
            case "hero":
                if ("heat".equals(slot)) return "Warning! " + t + " degree heat. Switch off the charger right now, stay cool!";
                if ("low".equals(slot)) return "Battery " + pct + " percent. Power back panna neram vandhuduchu. Plug in the charger!";
                return "Attention! " + pct + " percent charge full. One time sonna maari, unplug the charger now!";
            case "reel":
                if ("heat".equals(slot)) return "Whoa, stop everything! " + t + " degrees hot! Unplug and let me chill!";
                if ("low".equals(slot)) return "Quick check! Battery " + pct + " percent! Plug in the charger right now!";
                return "Yo! " + pct + " percent unlocked! Charge full, unplug the charger right now!";
            case "bestie":
                if ("heat".equals(slot)) return "Bestie, I am way too warm at " + t + " degrees! Unplug me right now!";
                if ("low".equals(slot)) return "Bestie, only " + pct + " percent left! Plug in the charger right now!";
                return "Bestie! Charge is full at " + pct + " percent! Please unplug the charger now!";
            case "butler":
                if ("heat".equals(slot)) return "Alert, sir. Battery temperature is " + t + " degrees. Please disconnect and cool down.";
                if ("low".equals(slot)) return "Sir, power reserves are at " + pct + " percent. Please connect your charger.";
                return "Sir, battery is full at " + pct + " percent. Please unplug the charger now.";
            case "squeak":
                if ("heat".equals(slot)) return "Aiyaya! Hot hot! " + t + " degrees! Take off the charger right now!";
                if ("low".equals(slot)) return "Oh no! Only " + pct + " percent! Tiny battery! Plug me in, please!";
                return "Woohoo! Haha! " + pct + " percent full! Unplug, unplug the charger now! Yay!";
            case "chipmunk":
                if ("heat".equals(slot)) return "Hot hot hot! " + t + " degrees! Pull the charger right now!";
                if ("low".equals(slot)) return "Uh oh! Only " + pct + " percent left! Quick, plug in the charger!";
                return "Hey hey! Super charged at " + pct + " percent! Unplug the charger, let us go!";
            case "kid":
                if ("heat".equals(slot)) return "Ayyo amma! " + t + " degree romba hot! Charger edunga!";
                if ("low".equals(slot)) return "Oh no! " + pct + " percent dhaan irukku! Charge podunga please!";
                return "Hehe! Charge full aayiduchu, " + pct + " percent! Charger-a unplug pannunga!";
            case "bot":
                if ("heat".equals(slot)) return "Beep warning! Temperature " + t + " degrees! Unplug and cool down!";
                if ("low".equals(slot)) return "Beep! Low energy, " + pct + " percent! Please recharge me now!";
                return "Beep boop! Mission complete! Battery " + pct + " percent full. Please unplug the charger!";
            case "notify_ping":
                if ("heat".equals(slot)) return "Heat alert. " + t + " degrees. Cool phone.";
                if ("low".equals(slot)) return "Low battery. " + pct + " percent. Plug in.";
                return "Charge full. " + pct + " percent. Unplug charger.";
            case "notify_pop":
                if ("heat".equals(slot)) return "Warning! " + t + " degrees. Unplug charger.";
                if ("low".equals(slot)) return pct + " percent left. Time to charge.";
                return pct + " percent! Charge complete. Please unplug.";
            case "notify_game":
                if ("heat".equals(slot)) return "Overheat warning! " + t + " degrees! Unplug now!";
                if ("low".equals(slot)) return "Low energy! " + pct + " percent! Connect charger!";
                return "Level up! " + pct + " percent full! Unplug your charger!";
            case "notify_soft":
                if ("heat".equals(slot)) return "Battery is warm at " + t + " degrees. Please unplug for a moment.";
                if ("low".equals(slot)) return "Battery is at " + pct + " percent. Please plug in when ready.";
                return "Battery is " + pct + " percent full. You may unplug your charger now.";
            case "tamil":
                if ("heat".equals(slot)) {
                    return "\u0b8e\u0b9a\u0bcd\u0b9a\u0bb0\u0bbf\u0b95\u0bcd\u0b95\u0bc8! \u0baa\u0bc7\u0b9f\u0bcd\u0b9f\u0bb0\u0bbf \u0bb5\u0bc6\u0baa\u0bcd\u0baa\u0bae\u0bcd " + t + " \u0b9f\u0bbf\u0b95\u0bbf\u0bb0\u0bbf \u0b85\u0ba4\u0bbf\u0b95\u0bae\u0bbe\u0b95 \u0b89\u0bb3\u0bcd\u0bb3\u0ba4\u0bc1. \u0baa\u0bcb\u0ba9\u0bc8 \u0b95\u0bc1\u0bb3\u0bbf\u0bb0 \u0bb5\u0bc8\u0b95\u0bcd\u0b95\u0bb5\u0bc1\u0bae\u0bcd.";
                }
                if ("low".equals(slot)) {
                    return "\u0baa\u0bc7\u0b9f\u0bcd\u0b9f\u0bb0\u0bbf " + pct + " \u0b9a\u0ba4\u0bb5\u0bc0\u0ba4\u0bae\u0bcd \u0b95\u0bc1\u0bb1\u0bc8\u0bb5\u0bbe\u0b95 \u0b89\u0bb3\u0bcd\u0bb3\u0ba4\u0bc1. \u0b89\u0b9f\u0ba9\u0bc7 \u0b9a\u0bbe\u0bb0\u0bcd\u0b9c\u0bcd \u0baa\u0bcb\u0b9f\u0bb5\u0bc1\u0bae\u0bcd.";
                }
                return "\u0baa\u0bc7\u0b9f\u0bcd\u0b9f\u0bb0\u0bbf " + pct + " \u0b9a\u0ba4\u0bb5\u0bc0\u0ba4\u0bae\u0bcd \u0ba8\u0bbf\u0bb0\u0bae\u0bcd\u0baa\u0bbf\u0bb5\u0bbf\u0b9f\u0bcd\u0b9f\u0ba4\u0bc1. \u0ba4\u0baf\u0bb5\u0bc1\u0b9a\u0bc6\u0baf\u0bcd\u0ba4\u0bc1 \u0b9a\u0bbe\u0bb0\u0bcd\u0b9c\u0bb0\u0bc8 \u0b85\u0b95\u0bb1\u0bcd\u0bb1\u0bb5\u0bc1\u0bae\u0bcd.";
            case "tanglish":
                if ("heat".equals(slot)) return "Ayyo machan! Phone " + t + " degree romba sooda irukku! Charger kalatti vidu!";
                if ("low".equals(slot)) return "Dei machan! Battery " + pct + " percent gaali aaguthu! Charger podu seekiram!";
                return "Machan! Battery " + pct + " percent full aayiduchu! Charger-a odane unplug pannu!";
            default:
                if ("heat".equals(slot)) return "Warning! Battery temperature is " + t + " degrees. Please cool down your phone.";
                if ("low".equals(slot)) return "Battery is low at " + pct + " percent. Please plug in your charger.";
                return "Charge full. " + pct + " percent. Please unplug your charger.";
        }
    }

    private static Locale resolveVoiceLocale(String style) {
        if ("tamil".equals(style)) return new Locale("ta", "IN");
        if ("butler".equals(style) || "notify_soft".equals(style)) return Locale.UK;
        if ("reel".equals(style) || "bestie".equals(style) || "squeak".equals(style)
            || "chipmunk".equals(style) || "notify_pop".equals(style) || "notify_game".equals(style)) {
            return Locale.US;
        }
        return new Locale("en", "IN");
    }

    private static void selectBestOfflineVoice(TextToSpeech tts, Locale target) {
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null || voices.isEmpty()) return;
            Voice best = null;
            int bestScore = -1;
            String wantLang = target.getLanguage();
            String wantCountry = target.getCountry();
            for (Voice v : voices) {
                if (v == null || v.getLocale() == null) continue;
                if (!wantLang.equalsIgnoreCase(v.getLocale().getLanguage())) continue;
                if (v.isNetworkConnectionRequired()) continue;
                Set<String> feats = v.getFeatures();
                if (feats != null && feats.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                int score = v.getQuality();
                if (wantCountry != null && !wantCountry.isEmpty() && wantCountry.equalsIgnoreCase(v.getLocale().getCountry())) {
                    score += 1000;
                }
                if (score > bestScore) {
                    bestScore = score;
                    best = v;
                }
            }
            if (best != null) {
                tts.setVoice(best);
            }
        } catch (Exception ignored) {}
    }

    private static long playNotificationChimeLocked(String style) {
        double[] freqs;
        double[] starts;
        double[] durs;
        int totalMs;
        if ("notify_ping".equals(style)) {
            freqs = new double[]{1046.5, 1567.98};
            starts = new double[]{0.0, 0.095};
            durs = new double[]{0.18, 0.24};
            totalMs = 360;
        } else if ("notify_pop".equals(style)) {
            freqs = new double[]{880.0, 1174.66, 1760.0};
            starts = new double[]{0.0, 0.065, 0.13};
            durs = new double[]{0.12, 0.14, 0.22};
            totalMs = 370;
        } else if ("notify_game".equals(style)) {
            freqs = new double[]{587.33, 880.0, 1174.66, 1760.0};
            starts = new double[]{0.0, 0.06, 0.12, 0.18};
            durs = new double[]{0.09, 0.09, 0.09, 0.22};
            totalMs = 420;
        } else if ("notify_soft".equals(style)) {
            freqs = new double[]{659.25, 987.77};
            starts = new double[]{0.0, 0.12};
            durs = new double[]{0.22, 0.26};
            totalMs = 400;
        } else {
            return 120L;
        }

        try {
            releaseChimeLocked();
            int sr = 22050;
            int samples = (sr * totalMs) / 1000;
            short[] pcm = new short[samples];
            for (int i = 0; i < samples; i++) {
                double sec = i / (double) sr;
                double sum = 0.0;
                for (int n = 0; n < freqs.length; n++) {
                    double dt = sec - starts[n];
                    if (dt >= 0.0 && dt < durs[n]) {
                        double env = dt < 0.008 ? (dt / 0.008) : Math.exp(-6.5 * (dt - 0.008) / durs[n]);
                        sum += Math.sin(2.0 * Math.PI * freqs[n] * dt) * env * 0.42;
                    }
                }
                if (sum > 0.92) sum = 0.92;
                if (sum < -0.92) sum = -0.92;
                pcm[i] = (short) (sum * 32767.0);
            }
            AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build())
                .setAudioFormat(new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(pcm.length * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build();
            track.write(pcm, 0, pcm.length);
            track.setVolume(0.95f);
            track.play();
            activeChimeTrack = track;
            return totalMs - 20L;
        } catch (Throwable ignored) {
            releaseChimeLocked();
            return 120L;
        }
    }

    private static void releaseChimeLocked() {
        if (activeChimeTrack != null) {
            try { activeChimeTrack.stop(); } catch (Exception ignored) {}
            try { activeChimeTrack.release(); } catch (Exception ignored) {}
            activeChimeTrack = null;
        }
    }

    private static void releaseLoudnessLocked() {
        if (activeLoudnessEnhancer != null) {
            try { activeLoudnessEnhancer.setEnabled(false); } catch (Throwable ignored) {}
            try { activeLoudnessEnhancer.release(); } catch (Throwable ignored) {}
            activeLoudnessEnhancer = null;
        }
    }

    private static void attachLoudnessEnhancerLocked(int audioSessionId, String boostLevel) {
        releaseLoudnessLocked();
        if (audioSessionId <= 0 || audioSessionId == AudioManager.ERROR) return;
        int gainMb = 0;
        if ("max".equals(boostLevel)) gainMb = 650;
        else if ("high".equals(boostLevel)) gainMb = 350;
        if (gainMb <= 0) return;
        try {
            LoudnessEnhancer le = new LoudnessEnhancer(audioSessionId);
            le.setTargetGain(gainMb);
            le.setEnabled(true);
            activeLoudnessEnhancer = le;
        } catch (Throwable ignored) {
            releaseLoudnessLocked();
        }
    }

    public static void playAlarm(Context ctx, String fallbackMessage, String alarmType) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        int pct = sp.getInt("targetPct", 80);
        float tempC = (float) sp.getInt("heatLimit", 42);
        try {
            Intent sticky = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) {
                int level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (level >= 0 && scale > 0) pct = Math.round((level * 100f) / scale);
                tempC = sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 300) / 10f;
            }
        } catch (Exception ignored) {}
        String personaMsg = buildVoiceMessage(appCtx, alarmType, pct, tempC);
        playAlarmInternal(appCtx, personaMsg, alarmType, false, false);
    }

    public static void playAlarmTest(Context ctx, String alarmType) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        int pct = "low".equals(alarmType) ? sp.getInt("lowLimit", 20) : sp.getInt("targetPct", 80);
        float tempC = (float) sp.getInt("heatLimit", 42);
        String personaMsg = buildVoiceMessage(appCtx, alarmType, pct, tempC);
        playAlarmInternal(appCtx, personaMsg, alarmType, true, false);
    }

    public static void speakVoiceOnly(Context ctx, String alarmType) {
        Context appCtx = ctx.getApplicationContext();
        SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
        int pct = "low".equals(alarmType) ? sp.getInt("lowLimit", 20) : sp.getInt("targetPct", 80);
        float tempC = (float) sp.getInt("heatLimit", 42);
        String personaMsg = buildVoiceMessage(appCtx, alarmType, pct, tempC);
        playAlarmInternal(appCtx, personaMsg, alarmType, true, true);
    }

    @SuppressWarnings("deprecation")
    private static void playAlarmInternal(Context ctx, String voiceMessage, String alarmType, boolean isTest, boolean voicePreviewOnly) {
        synchronized (AUDIO_LOCK) {
            try {
                Context appCtx = ctx.getApplicationContext();
                appCtxForAudio = appCtx;
                String slot = ("heat".equals(alarmType) || "low".equals(alarmType)) ? alarmType : "full";
                long now = System.currentTimeMillis();
                if (!isTest && !voicePreviewOnly && alarmCurrentlyActive && slot.equals(lastTriggeredType) && (now - lastTriggeredMs) < 4000L) {
                    return;
                }
                lastTriggeredType = slot;
                lastTriggeredMs = now;

                stopAlarmLocked(false);
                final int mySession = ++alarmSessionId;
                alarmCurrentlyActive = true;
                activeAlarmIsTest = isTest;
                activeAlarmIsVoicePreview = voicePreviewOnly;

                SharedPreferences sp = appCtx.getSharedPreferences(PREFS, MODE_PRIVATE);
                String alertMode = sp.getString("alertMode", "voice_only");
                if ("sound_vibrate".equals(alertMode)) alertMode = "voice_vibrate";
                int volumePct = sp.getInt("alarmVolume", 100);
                String boostLevel = normalizeBoostLevel(sp.getString("voiceBoostLevel", "max"));
                int voiceVolPct = sp.getInt("voiceVolume", 100);
                float voiceVol = Math.max(0.5f, Math.min(1.0f, voiceVolPct / 100f));
                activeToneVolume = Math.max(0.25f, Math.min(1.0f, volumePct / 100f));

                boolean playTone = !voicePreviewOnly && "sound_only".equals(alertMode);
                boolean voiceAlert = voicePreviewOnly || "voice_only".equals(alertMode) || "voice_vibrate".equals(alertMode);
                boolean doVibrate = !voicePreviewOnly && ("voice_vibrate".equals(alertMode) || "vibrate_only".equals(alertMode));

                if (!"vibrate_only".equals(alertMode) || voicePreviewOnly) {
                    requestAlarmAudioFocus(appCtx);
                    boostAlarmStreamIfNeeded(appCtx, boostLevel, voiceVol);
                }

                if (playTone) {
                    String customUriStr = sp.getString("toneUri_" + slot, "");
                    boolean startedCustom = false;
                    if (customUriStr != null && !customUriStr.isEmpty()) {
                        try {
                            Uri customUri = Uri.parse(customUriStr);
                            activeMediaPlayer = new MediaPlayer();
                            activeMediaPlayer.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build());
                            activeMediaPlayer.setDataSource(appCtx, customUri);
                            activeMediaPlayer.setLooping(true);
                            activeMediaPlayer.setVolume(activeToneVolume, activeToneVolume);
                            activeMediaPlayer.prepare();
                            attachLoudnessEnhancerLocked(activeMediaPlayer.getAudioSessionId(), boostLevel);
                            activeMediaPlayer.start();
                            startedCustom = true;
                        } catch (Exception ignored) {
                            if (activeMediaPlayer != null) {
                                try { activeMediaPlayer.release(); } catch (Exception e2) {}
                                activeMediaPlayer = null;
                            }
                            startedCustom = false;
                        }
                    }
                    if (!startedCustom) {
                        Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
                        if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
                        activeRingtone = RingtoneManager.getRingtone(appCtx, uri);
                        if (activeRingtone != null) {
                            activeRingtone.setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ALARM)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build());
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                activeRingtone.setLooping(true);
                                activeRingtone.setVolume(activeToneVolume);
                            }
                            activeRingtone.play();
                        }
                    }
                }

                activeHasToneOrVibe = playTone || doVibrate;
                if (!voicePreviewOnly) {
                    refreshNotificationSafe();
                }
                if (doVibrate) {
                    activeVibrator = (Vibrator) appCtx.getSystemService(Context.VIBRATOR_SERVICE);
                    if (activeVibrator != null && activeVibrator.hasVibrator()) {
                        long[] pattern = {0, 450, 320, 450, 600};
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            activeVibrator.vibrate(VibrationEffect.createWaveform(pattern, 0));
                        } else {
                            activeVibrator.vibrate(pattern, 0);
                        }
                    }
                }

                if (voiceAlert && voiceMessage != null && !voiceMessage.isEmpty()) {
                    startVoiceAnnouncement(appCtx, sp, voiceMessage, boostLevel, voiceVol, mySession, voicePreviewOnly);
                }
            } catch (Exception ignored) {}
        }
    }

    @SuppressWarnings("deprecation")
    private static void requestAlarmAudioFocus(Context appCtx) {
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                AudioFocusRequest req = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                    .setAcceptsDelayedFocusGain(false)
                    .build();
                activeFocusRequest = req;
                am.requestAudioFocus(req);
            } else {
                am.requestAudioFocus(null, AudioManager.STREAM_ALARM, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT);
            }
        } catch (Exception ignored) {}
    }

    @SuppressWarnings("deprecation")
    private static void abandonAlarmAudioFocus(Context appCtx) {
        try {
            if (appCtx == null) return;
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && activeFocusRequest instanceof AudioFocusRequest) {
                am.abandonAudioFocusRequest((AudioFocusRequest) activeFocusRequest);
                activeFocusRequest = null;
            } else {
                am.abandonAudioFocus(null);
            }
        } catch (Exception ignored) {}
    }

    private static void boostAlarmStreamIfNeeded(Context appCtx, String boostLevel, float voiceVol) {
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            int curVol = am.getStreamVolume(AudioManager.STREAM_ALARM);
            if (savedAlarmVol < 0) {
                savedAlarmVol = curVol;
            }
            float ratio = "max".equals(boostLevel) ? 1.0f : ("high".equals(boostLevel) ? 0.90f : 0.75f);
            int targetVol = Math.max(curVol, Math.min(maxVol, Math.round(maxVol * Math.max(ratio, voiceVol * ratio))));
            if ("max".equals(boostLevel)) {
                targetVol = maxVol;
            }
            if (targetVol > curVol) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, targetVol, 0);
            }
        } catch (Exception ignored) {}
    }

    private static void restoreAlarmStreamVolume(Context appCtx) {
        if (savedAlarmVol < 0 || appCtx == null) return;
        try {
            AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.setStreamVolume(AudioManager.STREAM_ALARM, savedAlarmVol, 0);
            }
        } catch (Exception ignored) {}
        savedAlarmVol = -1;
    }

    private static void startVoiceAnnouncement(
        Context appCtx,
        SharedPreferences sp,
        String message,
        String boostLevel,
        float voiceVol,
        int mySession,
        boolean voicePreviewOnly
    ) {
        final String style = normalizeStyle(sp.getString("voiceStyle", "classic"));
        final int defPitch = defaultPitchPct(style);
        final int defRate = defaultRatePct(style);
        final float pitch = Math.max(0.65f, Math.min(1.60f, sp.getInt("voicePitchPct", defPitch) / 100f));
        final float rate = Math.max(0.80f, Math.min(1.25f, sp.getInt("voiceRatePct", defRate) / 100f));
        final int maxRepeats = voicePreviewOnly ? 1 : 6;
        final int[] spokenCount = {0};

        final TextToSpeech[] holder = new TextToSpeech[1];
        holder[0] = new TextToSpeech(appCtx, status -> {
            synchronized (AUDIO_LOCK) {
                if (status != TextToSpeech.SUCCESS || mySession != alarmSessionId || !alarmCurrentlyActive) {
                    if (holder[0] != null) {
                        try { holder[0].shutdown(); } catch (Exception ignored) {}
                    }
                    if (voicePreviewOnly && mySession == alarmSessionId) {
                        stopAlarmLocked(true);
                    }
                    return;
                }
                TextToSpeech tts = holder[0];
                activeTts = tts;
                try {
                    tts.setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());

                    Locale targetLocale = resolveVoiceLocale(style);
                    int langRes = tts.setLanguage(targetLocale);
                    if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                        targetLocale = new Locale("en", "IN");
                        int inRes = tts.setLanguage(targetLocale);
                        if (inRes == TextToSpeech.LANG_MISSING_DATA || inRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            targetLocale = Locale.US;
                            tts.setLanguage(targetLocale);
                        }
                    }
                    selectBestOfflineVoice(tts, targetLocale);

                    tts.setPitch(pitch);
                    tts.setSpeechRate(rate);

                    final Bundle params = new Bundle();
                    params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_ALARM);
                    params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, voiceVol);

                    try {
                        AudioManager am = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
                        if (am != null) {
                            int ttsSessionId = am.generateAudioSessionId();
                            if (ttsSessionId > 0 && ttsSessionId != AudioManager.ERROR) {
                                params.putInt(TextToSpeech.Engine.KEY_PARAM_SESSION_ID, ttsSessionId);
                                attachLoudnessEnhancerLocked(ttsSessionId, boostLevel);
                            }
                        }
                    } catch (Throwable ignored) {}

                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override
                        public void onStart(String utteranceId) {}

                        @Override
                        public void onDone(String utteranceId) {
                            if (utteranceId == null || utteranceId.endsWith("_lead")) return;
                            handleUtteranceFinished(mySession, voicePreviewOnly, style, spokenCount, maxRepeats, message, params);
                        }

                        @SuppressWarnings("deprecation")
                        @Override
                        public void onError(String utteranceId) {
                            if (utteranceId == null || utteranceId.endsWith("_lead")) return;
                            handleUtteranceFinished(mySession, voicePreviewOnly, style, spokenCount, maxRepeats, message, params);
                        }

                        @Override
                        public void onError(String utteranceId, int errorCode) {
                            if (utteranceId == null || utteranceId.endsWith("_lead")) return;
                            handleUtteranceFinished(mySession, voicePreviewOnly, style, spokenCount, maxRepeats, message, params);
                        }
                    });

                    spokenCount[0] = 1;
                    long leadMs = playNotificationChimeLocked(style);
                    String prefix = "chargez_tts_" + mySession + "_1";
                    tts.playSilentUtterance(leadMs, TextToSpeech.QUEUE_FLUSH, prefix + "_lead");
                    tts.speak(message, TextToSpeech.QUEUE_ADD, params, prefix);
                } catch (Exception ignored) {
                    if ((voicePreviewOnly || !activeHasToneOrVibe) && mySession == alarmSessionId) {
                        stopAlarmLocked(true);
                    }
                }
            }
        });
    }

    private static void handleUtteranceFinished(
        int mySession,
        boolean voicePreviewOnly,
        String style,
        int[] spokenCount,
        int maxRepeats,
        String message,
        Bundle params
    ) {
        if (voicePreviewOnly || (spokenCount[0] >= maxRepeats && !activeHasToneOrVibe)) {
            mainHandler.postDelayed(() -> {
                synchronized (AUDIO_LOCK) {
                    if (mySession == alarmSessionId) {
                        stopAlarmLocked(true);
                    }
                }
            }, 200L);
            return;
        }
        if (spokenCount[0] >= maxRepeats) return;
        mainHandler.postDelayed(() -> {
            synchronized (AUDIO_LOCK) {
                if (mySession != alarmSessionId || !alarmCurrentlyActive || activeTts == null) return;
                spokenCount[0]++;
                try {
                    long leadMs = playNotificationChimeLocked(style);
                    String prefix = "chargez_tts_" + mySession + "_" + spokenCount[0];
                    if (leadMs > 120L) {
                        activeTts.playSilentUtterance(leadMs, TextToSpeech.QUEUE_FLUSH, prefix + "_lead");
                        activeTts.speak(message, TextToSpeech.QUEUE_ADD, params, prefix);
                    } else {
                        activeTts.speak(message, TextToSpeech.QUEUE_FLUSH, params, prefix);
                    }
                } catch (Exception ignored) {}
            }
        }, 3200L);
    }

    public static void stopAlarm() {
        synchronized (AUDIO_LOCK) {
            stopAlarmLocked(true);
        }
    }

    private static void stopAlarmLocked(boolean restoreAudio) {
        boolean wasActive = alarmCurrentlyActive && !activeAlarmIsVoicePreview;
        alarmSessionId++;
        alarmCurrentlyActive = false;
        activeAlarmIsTest = false;
        activeAlarmIsVoicePreview = false;
        activeHasToneOrVibe = false;
        mainHandler.removeCallbacksAndMessages(null);
        try {
            releaseLoudnessLocked();
            releaseChimeLocked();
            if (activeMediaPlayer != null) {
                try {
                    if (activeMediaPlayer.isPlaying()) activeMediaPlayer.stop();
                } catch (Exception ignored) {}
                activeMediaPlayer.release();
                activeMediaPlayer = null;
            }
            if (activeRingtone != null) {
                try {
                    if (activeRingtone.isPlaying()) activeRingtone.stop();
                } catch (Exception ignored) {}
                activeRingtone = null;
            }
            if (activeVibrator != null) {
                activeVibrator.cancel();
                activeVibrator = null;
            }
            if (activeTts != null) {
                try { activeTts.stop(); } catch (Exception ignored) {}
                try { activeTts.shutdown(); } catch (Exception ignored) {}
                activeTts = null;
            }
        } catch (Exception ignored) {}
        if (restoreAudio) {
            restoreAlarmStreamVolume(appCtxForAudio);
            abandonAlarmAudioFocus(appCtxForAudio);
            if (wasActive) {
                refreshNotificationSafe();
            }
        }
    }

    private void startForegroundCompat(Notification notif) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void shutdownSelfCleanly() {
        isRunning = false;
        startRequested = false;
        if (activeInstance == this) activeInstance = null;
        stopAlarm();
        try {
            if (receiverRegistered) {
                unregisterReceiver(batteryReceiver);
                receiverRegistered = false;
            }
        } catch (Exception ignored) {}
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {}
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
        requestTileRefresh(this);
        stopSelf();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        startForegroundCompat(buildNotification("Monitoring battery & heat..."));
        if (!isGuardEnabled(this)) {
            shutdownSelfCleanly();
            return;
        }
        isRunning = true;
        startRequested = false;
        activeInstance = this;
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        ContextCompat.registerReceiver(this, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        requestTileRefresh(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_ALARM.equals(action)) {
            stopAlarm();
            if (!isGuardEnabled(this)) {
                shutdownSelfCleanly();
                return START_NOT_STICKY;
            }
            refreshNotificationSafe();
            return START_STICKY;
        }
        if (ACTION_STOP.equals(action) || !isGuardEnabled(this)) {
            setGuardEnabled(this, false);
            shutdownSelfCleanly();
            return START_NOT_STICKY;
        }
        createChannel();
        isRunning = true;
        startRequested = false;
        activeInstance = this;
        startForegroundCompat(buildNotification(lastNotifText));
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_BATTERY_CHANGED);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            ContextCompat.registerReceiver(this, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
            receiverRegistered = true;
        }
        requestTileRefresh(this);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        isRunning = false;
        startRequested = false;
        if (activeInstance == this) activeInstance = null;
        try {
            if (receiverRegistered) {
                unregisterReceiver(batteryReceiver);
                receiverRegistered = false;
            }
        } catch (Exception ignored) {}
        stopAlarm();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Exception ignored) {}
        requestTileRefresh(this);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static void ensureChannels(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = ctx.getApplicationContext().getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "ChargeZ Battery Monitor", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);

            NotificationChannel silent = new NotificationChannel(CHANNEL_SILENT_ID, "ChargeZ Silent Guard", NotificationManager.IMPORTANCE_MIN);
            silent.setShowBadge(false);
            silent.setSound(null, null);
            silent.enableVibration(false);
            silent.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(silent);
        } catch (Exception ignored) {}
    }

    private void createChannel() {
        ensureChannels(this);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        boolean showNotif = isNotificationEnabled(this);
        if (!showNotif) {
            return new NotificationCompat.Builder(this, CHANNEL_SILENT_ID)
                .setContentTitle("ChargeZ")
                .setContentText("Running quietly in background")
                .setSmallIcon(R.drawable.ic_tile_chargez)
                .setContentIntent(pi)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .setSilent(true)
                .setShowWhen(false)
                .setOngoing(false)
                .setOnlyAlertOnce(true)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
                .build();
        }

        Intent stopGuardIntent = new Intent(this, BatteryGuardService.class);
        stopGuardIntent.setAction(ACTION_STOP);
        PendingIntent stopGuardPi = PendingIntent.getService(this, 102, stopGuardIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        boolean ringing = isAlarmActive();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(ringing ? "ChargeZ Alarm Ringing" : "ChargeZ Guard Active")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_tile_chargez)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true);

        if (ringing) {
            Intent stopAlarmIntent = new Intent(this, BatteryGuardService.class);
            stopAlarmIntent.setAction(ACTION_STOP_ALARM);
            PendingIntent stopAlarmPi = PendingIntent.getService(this, 103, stopAlarmIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            builder.addAction(0, "Stop Alarm", stopAlarmPi);
        }
        return builder.addAction(0, "Turn Off", stopGuardPi).build();
    }

    private void updateNotification(int pct, float tempC, int targetPct, boolean charging) {
        if (!isRunning || !isGuardEnabled(this)) return;
        String msg = pct + "% \u00b7 " + String.format(Locale.US, "%.1f", tempC) + "\u00b0C \u00b7 " + (charging ? "Alarm at " + targetPct + "%" : "On Battery");
        lastNotifText = msg;
        if (!isNotificationEnabled(this)) return;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(msg));
        } catch (Exception ignored) {}
    }
}
