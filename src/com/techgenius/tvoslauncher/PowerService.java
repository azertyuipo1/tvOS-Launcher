package com.techgenius.tvoslauncher;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.techgenius.tvoslauncher.present.BootReceiver;

import java.util.ArrayList;
import java.util.List;

/**
 * AccessibilityService for:
 *  - Global remote key interception & remapping (Button Mapper: 1x, 2x, 3x tap over any app + Send Key Code)
 *  - Control Panel overlay & Recent Apps overlay over any app
 *  - Fast boot launch & stock launcher interception on boot (when Launch on System Boot is enabled)
 *  - Volume key hold repeat fix (including Android 9 projectors like Magcubic HY320, without ADB getevent)
 *  - Turning the screen off (Android 9+ GLOBAL_ACTION_LOCK_SCREEN)
 *  - Pressing Force stop -> OK when cleaning background apps
 */
public class PowerService extends AccessibilityService {
    static PowerService instance;
    /** Dernière touche de télécommande (heure murale) : sert à savoir si quelqu'un est devant la TV. */
    static volatile long lastKeyWallMs = System.currentTimeMillis();

    private static final List<String> queue = new ArrayList<>();
    private static Runnable onDone;
    private static String current;
    private static boolean clickedStop, clickedOk;
    private static final Handler handler = new Handler(Looper.getMainLooper());
    private static final Runnable timeout = PowerService::advance;

    // Volume hold repeat state (handles both LocalAdb getevent and Android 9 IR projector repeat/pulses)
    private AudioManager audioManager;
    private volatile int volDir = 0;
    private volatile long volDownTime = 0L;
    private volatile long lastKeyActiveTime = 0L;
    private volatile long lastDownTime = 0L;
    private volatile int lastDownDir = 0;
    private volatile long lastPulseDuration = 999L;
    private volatile long lastStepTime = 0L;
    private volatile boolean volWatchActive = false;
    private volatile boolean volLongPressRegistered = false;
    private Object volLongPressProxy;
    private Thread volWatchThread;
    private volatile boolean audioDumpWatchActive = false;
    private Thread audioDumpWatchThread;
    private volatile long serviceConnectedElapsedMs = 0L;
    private static final long VOL_REPEAT_INITIAL_MS = 280L;
    private static final long VOL_REPEAT_INTERVAL_MS = 85L;

    private void stepVolume(int dir) {
        if (dir == 0) return;
        if (audioManager == null) {
            audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        }
        if (audioManager == null) return;
        lastStepTime = SystemClock.uptimeMillis();
        int adjust = dir > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
        try {
            int before = -1;
            if (Build.VERSION.SDK_INT <= 28) {
                try {
                    before = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                } catch (Throwable ignored) {
                }
            }
            audioManager.adjustSuggestedStreamVolume(
                    adjust,
                    AudioManager.USE_DEFAULT_STREAM_TYPE,
                    AudioManager.FLAG_SHOW_UI);
            if (Build.VERSION.SDK_INT <= 28) {
                int after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                if (before >= 0 && after == before) {
                    audioManager.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC,
                            adjust,
                            AudioManager.FLAG_SHOW_UI);
                }
            }
        } catch (Throwable t) {
            try {
                audioManager.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC,
                        adjust,
                        AudioManager.FLAG_SHOW_UI);
            } catch (Throwable ignored) {
            }
        }
    }

    private final Runnable volRepeatRunnable = new Runnable() {
        @Override
        public void run() {
            int d = volDir;
            if (d == 0) return;
            long activeRef = Math.max(volDownTime, lastKeyActiveTime);
            if (SystemClock.uptimeMillis() - activeRef > 4500L) {
                volDir = 0;
                return;
            }
            stepVolume(d);
            if (volDir == d) {
                handler.postDelayed(this, VOL_REPEAT_INTERVAL_MS);
            }
        }
    };

    private void onVolumeKeyState(int dir, boolean down, boolean isRepeat) {
        if (!ButtonMapper.isVolumeHoldFixEnabled(this)) {
            volDir = 0;
            handler.removeCallbacks(volRepeatRunnable);
            return;
        }
        int mode = ButtonMapper.getVolumeHoldFixMode(this);
        if (mode == ButtonMapper.VOLUME_FIX_MODE_1) {
            // Mode 1 (Standard - Default): Original v2.0.5 timing & behavior (320ms initial delay, no pulse-burst/repeat injection)
            if (isRepeat) {
                return;
            }
            if (!down) {
                handler.removeCallbacks(volRepeatRunnable);
                if (dir == 0 || volDir == dir) {
                    volDir = 0;
                }
                return;
            }
            if (volDir == dir) {
                return;
            }
            handler.removeCallbacks(volRepeatRunnable);
            volDir = dir;
            long now = SystemClock.uptimeMillis();
            volDownTime = now;
            lastKeyActiveTime = now;
            handler.postDelayed(volRepeatRunnable, 320L);
            return;
        }

        // Mode 2 (HY320 / Projector): 280ms initial delay + IR repeat & pulse-burst handling
        long now = SystemClock.uptimeMillis();
        if (down) {
            lastKeyActiveTime = now;
            if (volDir != dir) {
                volDownTime = now;
            }
            if (isRepeat) {
                if (now - lastStepTime >= 70L) {
                    stepVolume(dir);
                }
                volDir = dir;
                handler.removeCallbacks(volRepeatRunnable);
                handler.postDelayed(volRepeatRunnable, VOL_REPEAT_INTERVAL_MS);
                return;
            }
            // Magcubic HY320 rapid DOWN/UP pulse burst when holding volume button:
            // if the previous press was a short IR pulse (<110ms) and a new DOWN in the same direction arrives within 240ms
            if (lastDownDir == dir && lastPulseDuration < 110L && (now - lastDownTime) < 240L) {
                lastDownTime = now;
                if (now - lastStepTime >= 70L) {
                    stepVolume(dir);
                }
                volDir = dir;
                handler.removeCallbacks(volRepeatRunnable);
                handler.postDelayed(volRepeatRunnable, VOL_REPEAT_INTERVAL_MS);
                return;
            }
            lastDownDir = dir;
            lastDownTime = now;
            if (volDir != dir) {
                volDir = dir;
                volDownTime = now;
                handler.removeCallbacks(volRepeatRunnable);
                handler.postDelayed(volRepeatRunnable, VOL_REPEAT_INITIAL_MS);
            }
        } else {
            if (volDownTime > 0L) {
                lastPulseDuration = Math.max(0L, now - volDownTime);
            }
            if (dir == 0 || volDir == dir) {
                volDir = 0;
                handler.removeCallbacks(volRepeatRunnable);
            }
        }
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        NightlyWake.schedule(this);
        serviceConnectedElapsedMs = SystemClock.elapsedRealtime();
        UsageStats.init(this);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                        | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
                setServiceInfo(info);
            }
        } catch (Throwable ignored) {
        }
        syncVolumeHoldFix();
        LocalAdb.ensureKeepAliveWatchdog(this);
        MediaWatchService.ensureSessionTracking(this);
        RentalReset.check(this);
        ButtonMapper.applyVillaDefaults(this);
        applyVillaNoSleep(getApplicationContext());

        // If "Launch Automatically on System Boot" is enabled and the system just booted,
        // AccessibilityService connects much earlier than BOOT_COMPLETED on many TVs: launch Home immediately!
        if (SystemClock.elapsedRealtime() < 150_000L && BootReceiver.isLaunchOnBootEnabled(this)) {
            BootReceiver.triggerFastBootSequenceIfNeeded(this);
        }
    }

    /**
     * Villa : pas d'écran de veille Google TV et pas de mise en veille automatique (le client
     * éteint la TV lui-même). Réappliqué à chaque démarrage du service.
     */
    static void applyVillaNoSleep(Context c) {
        new Thread(() -> {
            try {
                android.content.ContentResolver cr = c.getContentResolver();
                android.provider.Settings.Secure.putInt(cr, "screensaver_enabled", 0);
                android.provider.Settings.Secure.putInt(cr, "screensaver_activate_on_sleep", 0);
                android.provider.Settings.Secure.putInt(cr, "screensaver_activate_on_dock", 0);
                android.provider.Settings.Secure.putInt(cr, "sleep_timeout", -1);
                android.provider.Settings.Secure.putInt(cr, "attentive_timeout", -1);
            } catch (Throwable ignored) {
            }
            // Délai d'extinction de l'écran : réglage « system », modifiable seulement par ADB.
            try {
                LocalAdb.execShellOutput(c, "settings put system screen_off_timeout 2147483647");
            } catch (Throwable ignored) {
            }
            AppUpdater.grantInstallPermission(c); // mises à jour par la pastille, même sur un boîtier neuf
            applyEnglishApps(c);
            applyVillaTimeZone(c);
            disableAssistant(c);
            // Écran « appairer la télécommande » des boîtiers : neutralisé dès le démarrage.
            for (String p : PAIRING_PKGS) neutralizePairingApp(c, p);
            String seen = c.getSharedPreferences("villa", Context.MODE_PRIVATE).getString("pairing_pkg", "");
            if (!seen.isEmpty()) neutralizePairingApp(c, seen);
        }, "villa-no-sleep").start();
    }

    /**
     * Toute la TV en anglais (menus, Netflix, Prime…). Le changement se fait par ADB avec les droits
     * du shell, via app_process sur la classe LocaleSetter de cet APK. Rien n'est fait si la TV est
     * déjà en anglais. Le launcher garde sa propre langue.
     */
    /** Fuseau horaire imposé (config.txt « fuseau_horaire: », sinon America/La_Paz = GMT-4), quel que soit le réglage de la TV. */
    static void applyVillaTimeZone(Context c) {
        String status;
        try {
            String tz = VillaFolder.timeZoneId(c);
            VillaFolder.applyProcessTimeZone(c);
            if (tz.equals(java.util.TimeZone.getDefault().getID())) {
                status = "✓ " + tz;
            } else {
                String apk = c.getApplicationInfo().sourceDir;
                String out = LocalAdb.execShellOutput(c, "settings put global auto_time_zone 0; CLASSPATH=" + apk
                        + " app_process /system/bin com.techgenius.tvoslauncher.TimeZoneSetter " + tz);
                status = out != null && out.contains("TZ_OK") ? "✓ réglé sur " + tz
                        : "erreur : " + (out == null ? "pas de réponse" : out.trim());
            }
        } catch (Throwable t) {
            status = "erreur : " + t.getMessage();
        }
        c.getSharedPreferences("villa", Context.MODE_PRIVATE).edit().putString("timezone_status", status).apply();
    }

    static void applyEnglishApps(Context c) {
        String status;
        try {
            java.util.Locale cur = android.content.res.Resources.getSystem().getConfiguration().getLocales().get(0);
            if ("en".equals(cur.getLanguage())) {
                status = "✓ TV en anglais (" + cur.toLanguageTag() + ")";
            } else {
                String apk = c.getApplicationInfo().sourceDir;
                String out = LocalAdb.execShellOutput(c, "CLASSPATH=" + apk
                        + " app_process /system/bin com.techgenius.tvoslauncher.LocaleSetter en-US");
                status = out != null && out.contains("LOCALE_OK") ? "✓ TV passée en anglais"
                        : "erreur : " + (out == null ? "pas de réponse" : out.trim());
                if (status.startsWith("✓")) {
                    // Les applis déjà ouvertes gardent l'ancienne langue : on les ferme pour qu'elles repartent en anglais.
                    for (String pkg : new String[]{"com.netflix.ninja", "com.amazon.amazonvideo.livingroom",
                            "com.wbd.stream", "com.disney.disneyplus", "com.android.vending"}) {
                        try { LocalAdb.execShellOutput(c, "am force-stop " + pkg); } catch (Throwable ignored) { }
                    }
                }
            }
        } catch (Throwable t) {
            status = "erreur : " + t.getMessage();
        }
        c.getSharedPreferences("villa", Context.MODE_PRIVATE).edit().putString("english_apps", status).apply();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        unregisterVolumeLongPressListener();
        stopVolumeWatcher();
        stopAudioDumpVolumeWatcher();
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        unregisterVolumeLongPressListener();
        stopVolumeWatcher();
        stopAudioDumpVolumeWatcher();
        if (instance == this) instance = null;
        Context appCtx = getApplicationContext();
        if (LocalAdb.shouldAutoRepairAccessibility(appCtx)) {
            LocalAdb.scheduleKeepAliveRepair(appCtx, 1000L);
        }
        super.onDestroy();
    }

    void syncVolumeHoldFix() {
        volDir = 0;
        handler.removeCallbacks(volRepeatRunnable);
        if (ButtonMapper.isVolumeHoldFixEnabled(this)) {
            int mode = ButtonMapper.getVolumeHoldFixMode(this);
            boolean persistentAdbMode = LocalAdb.getAdbMode(this) == LocalAdb.ADB_MODE_PERSISTENT;
            registerVolumeLongPressListener();
            // Only connect to Local ADB in the background when Persistent ADB Mode is selected
            if (persistentAdbMode && (!LocalAdb.hasDumpPermission(this) || !LocalAdb.hasVolumeLongPressPermission(this))) {
                LocalAdb.grantVolumeLongPressPermissionIfNeeded(this, () -> {
                    if (instance == this && ButtonMapper.isVolumeHoldFixEnabled(this)) {
                        registerVolumeLongPressListener();
                        startAudioDumpVolumeWatcher();
                        if (ButtonMapper.getVolumeHoldFixMode(this) == ButtonMapper.VOLUME_FIX_MODE_2
                                && LocalAdb.hasDumpPermission(this)) {
                            stopVolumeWatcher();
                        }
                    }
                });
            }
            if (mode == ButtonMapper.VOLUME_FIX_MODE_2) {
                // Mode 2 (HY320 / Projector): AudioService binder dump watcher for both Secure & Persistent modes
                startAudioDumpVolumeWatcher();
                if (persistentAdbMode && !LocalAdb.hasDumpPermission(this)) {
                    startVolumeWatcher();
                } else {
                    stopVolumeWatcher();
                }
            } else {
                // Mode 1 (Standard - Default): LocalAdb getevent only in Persistent ADB Mode; AudioService + InputReader dump in Secure Mode
                if (persistentAdbMode) {
                    startVolumeWatcher();
                } else {
                    stopVolumeWatcher();
                }
                startAudioDumpVolumeWatcher();
            }
        } else {
            unregisterVolumeLongPressListener();
            stopVolumeWatcher();
            stopAudioDumpVolumeWatcher();
        }
    }

    private synchronized boolean registerVolumeLongPressListener() {
        if (volLongPressRegistered) return true;
        if (!LocalAdb.hasVolumeLongPressPermission(this)) return false;
        try {
            if (LocalAdb.hasWriteSecureSettings(this)) {
                try {
                    android.content.ContentResolver cr = getContentResolver();
                    Settings.Global.putInt(cr, "hidden_api_policy", 1);
                    Settings.Global.putInt(cr, "hidden_api_policy_p_apps", 1);
                    Settings.Global.putInt(cr, "hidden_api_policy_pre_p_apps", 1);
                } catch (Throwable ignored) {
                }
            }
            android.media.session.MediaSessionManager msm =
                    (android.media.session.MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return false;
            Class<?> listenerClass = Class.forName(
                    "android.media.session.MediaSessionManager$OnVolumeKeyLongPressListener");
            java.lang.reflect.Method setMethod = android.media.session.MediaSessionManager.class
                    .getMethod("setOnVolumeKeyLongPressListener", listenerClass, Handler.class);
            if (volLongPressProxy == null) {
                volLongPressProxy = java.lang.reflect.Proxy.newProxyInstance(
                        listenerClass.getClassLoader(),
                        new Class<?>[]{listenerClass},
                        (proxy, method, args) -> {
                            String mName = method.getName();
                            if ("onVolumeKeyLongPress".equals(mName)
                                    && args != null && args.length == 1 && args[0] instanceof KeyEvent) {
                                onSystemVolumeKeyLongPress((KeyEvent) args[0]);
                                return null;
                            }
                            if ("equals".equals(mName) && args != null && args.length == 1) {
                                return proxy == args[0];
                            }
                            if ("hashCode".equals(mName)) {
                                return System.identityHashCode(proxy);
                            }
                            if ("toString".equals(mName)) {
                                return "PowerServiceVolumeKeyLongPressListener";
                            }
                            return null;
                        });
            }
            setMethod.invoke(msm, volLongPressProxy, handler);
            volLongPressRegistered = true;
            return true;
        } catch (Throwable t) {
            volLongPressRegistered = false;
            return false;
        }
    }

    private synchronized void unregisterVolumeLongPressListener() {
        volDir = 0;
        handler.removeCallbacks(volRepeatRunnable);
        if (!volLongPressRegistered) return;
        volLongPressRegistered = false;
        try {
            android.media.session.MediaSessionManager msm =
                    (android.media.session.MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm != null) {
                Class<?> listenerClass = Class.forName(
                        "android.media.session.MediaSessionManager$OnVolumeKeyLongPressListener");
                java.lang.reflect.Method setMethod = android.media.session.MediaSessionManager.class
                        .getMethod("setOnVolumeKeyLongPressListener", listenerClass, Handler.class);
                setMethod.invoke(msm, null, null);
            }
        } catch (Throwable ignored) {
        }
    }

    private void onSystemVolumeKeyLongPress(KeyEvent event) {
        if (event == null || !ButtonMapper.isVolumeHoldFixEnabled(this)) {
            volDir = 0;
            handler.removeCallbacks(volRepeatRunnable);
            return;
        }
        int code = event.getKeyCode();
        if (ButtonMapper.isKeyCustomMapped(this, code)) {
            return;
        }
        int dir = (code == KeyEvent.KEYCODE_VOLUME_UP) ? 1
                : (code == KeyEvent.KEYCODE_VOLUME_DOWN ? -1 : 0);
        if (dir == 0) return;
        int action = event.getAction();
        if (action == KeyEvent.ACTION_DOWN) {
            volDownTime = SystemClock.uptimeMillis();
            if (volDir != dir) {
                volDir = dir;
                stepVolume(dir);
                handler.removeCallbacks(volRepeatRunnable);
                handler.postDelayed(volRepeatRunnable, VOL_REPEAT_INTERVAL_MS);
            }
        } else if (action == KeyEvent.ACTION_UP) {
            volDir = 0;
            handler.removeCallbacks(volRepeatRunnable);
        }
    }

    private synchronized void startVolumeWatcher() {
        if (volWatchActive && volWatchThread != null && volWatchThread.isAlive()) {
            return;
        }
        volWatchActive = true;
        final Context appCtx = getApplicationContext();
        volWatchThread = new Thread(() -> {
            LocalAdb.watchVolumeKeys(
                    appCtx,
                    (dir, down, isRepeat) -> handler.post(() -> onVolumeKeyState(dir, down, isRepeat)),
                    () -> instance == this && volWatchActive
                            && LocalAdb.getAdbMode(appCtx) == LocalAdb.ADB_MODE_PERSISTENT
                            && ButtonMapper.isVolumeHoldFixEnabled(appCtx)
                            && (ButtonMapper.getVolumeHoldFixMode(appCtx) == ButtonMapper.VOLUME_FIX_MODE_1
                                || !LocalAdb.hasDumpPermission(appCtx))
            );
        }, "vol-hold-watch");
        volWatchThread.setDaemon(true);
        volWatchThread.start();
    }

    private synchronized void stopVolumeWatcher() {
        volWatchActive = false;
        volDir = 0;
        handler.removeCallbacks(volRepeatRunnable);
        if (volWatchThread != null) {
            volWatchThread.interrupt();
            volWatchThread = null;
        }
    }

    /**
     * Queries InputManagerService ("input" binder) InputReader state in-process using DUMP permission.
     * Returns:
     *   1 if at least one hardware input device reports KeyDowns > 0 ("KeyDowns: 1 keys currently down", etc.)
     *   0 if InputReader state was read and all devices report "KeyDowns: 0 keys currently down"
     *  -1 if inputBinder is unavailable or dump could not be parsed
     */
    private static int checkHardwareKeyDownState(android.os.IBinder inputBinder) {
        if (inputBinder == null) return -1;
        android.os.ParcelFileDescriptor[] pipe = null;
        try {
            pipe = android.os.ParcelFileDescriptor.createPipe();
            final android.os.ParcelFileDescriptor readPfd = pipe[0];
            final android.os.ParcelFileDescriptor writePfd = pipe[1];
            Thread writer = new Thread(() -> {
                try {
                    inputBinder.dump(writePfd.getFileDescriptor(), new String[0]);
                } catch (Throwable ignored) {
                } finally {
                    try {
                        writePfd.close();
                    } catch (Throwable ignored) {
                    }
                }
            }, "input-dump-writer");
            writer.setDaemon(true);
            writer.start();

            boolean sawAnyKeyDownsLine = false;
            boolean anyDown = false;
            try (java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(
                            new android.os.ParcelFileDescriptor.AutoCloseInputStream(readPfd),
                            java.nio.charset.StandardCharsets.UTF_8), 4096)) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.contains("KeyDowns:")) {
                        sawAnyKeyDownsLine = true;
                        if (!line.contains("KeyDowns: 0 ")) {
                            anyDown = true;
                            break;
                        }
                    } else if (line.startsWith("Input Dispatcher State:")) {
                        break;
                    }
                }
            }
            if (!sawAnyKeyDownsLine) return -1;
            return anyDown ? 1 : 0;
        } catch (Throwable ignored) {
            if (pipe != null) {
                try { pipe[0].close(); } catch (Throwable ignored2) {}
                try { pipe[1].close(); } catch (Throwable ignored2) {}
            }
            return -1;
        }
    }

    /**
     * Volume Hold Fix Engine using AudioService + InputManagerService Binder dumps:
     * - Mode 1 (Standard - Default): Active when LocalAdb getevent is NOT connected (Secure Mode).
     *   Matches both "Audio event log: volume changes" (Android 9-12) and "Events log: volume changes"
     *   (Android 13-14+), and uses InputManagerService InputReader ("KeyDowns: N keys currently down")
     *   for instant, deterministic key-hold and key-release detection.
     * - Mode 2 (HY320 / Projector): Active in both Secure Mode and Persistent ADB Mode, matching
     *   "volume changes" plus IR pulse-burst handling.
     */
    private synchronized void startAudioDumpVolumeWatcher() {
        if (audioDumpWatchActive && audioDumpWatchThread != null && audioDumpWatchThread.isAlive()) {
            return;
        }
        audioDumpWatchActive = true;
        final Context appCtx = getApplicationContext();
        audioDumpWatchThread = new Thread(() -> {
            android.os.IBinder audioBinder = null;
            android.os.IBinder inputBinder = null;
            android.os.PowerManager pm = (android.os.PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            String prevLastWmLine = null;
            boolean baselineInitialized = false;
            boolean wmKeyIsDown = false;
            int zeroKeyDownTicks = 0;
            long lastFastPulseMs = 0L;
            int lastFastPulseDir = 0;

            while (instance == this && audioDumpWatchActive && ButtonMapper.isVolumeHoldFixEnabled(appCtx)) {
                try {
                    int mode = ButtonMapper.getVolumeHoldFixMode(appCtx);
                    // In Mode 1 (Standard), when Persistent ADB Mode is active and getevent stream is connected, let getevent handle it
                    if (mode == ButtonMapper.VOLUME_FIX_MODE_1 && LocalAdb.volWatchConnected) {
                        if (wmKeyIsDown) {
                            wmKeyIsDown = false;
                            handler.post(() -> onVolumeKeyState(0, false, false));
                        }
                        prevLastWmLine = null;
                        baselineInitialized = false;
                        Thread.sleep(1000L);
                        continue;
                    }
                    // Require android.permission.DUMP and interactive screen
                    if (!LocalAdb.hasDumpPermission(appCtx) || (pm != null && !pm.isInteractive())) {
                        if (wmKeyIsDown) {
                            wmKeyIsDown = false;
                            handler.post(() -> onVolumeKeyState(0, false, false));
                        }
                        prevLastWmLine = null;
                        baselineInitialized = false;
                        Thread.sleep(1200L);
                        continue;
                    }
                    if (audioBinder == null || inputBinder == null) {
                        try {
                            Class<?> sm = Class.forName("android.os.ServiceManager");
                            java.lang.reflect.Method getService = sm.getMethod("getService", String.class);
                            if (audioBinder == null) {
                                audioBinder = (android.os.IBinder) getService.invoke(null, Context.AUDIO_SERVICE);
                            }
                            if (inputBinder == null) {
                                inputBinder = (android.os.IBinder) getService.invoke(null, Context.INPUT_SERVICE);
                            }
                        } catch (Throwable ignored) {
                        }
                        if (audioBinder == null) {
                            Thread.sleep(2000L);
                            continue;
                        }
                    }

                    android.os.ParcelFileDescriptor[] pipe = android.os.ParcelFileDescriptor.createPipe();
                    final android.os.ParcelFileDescriptor readPfd = pipe[0];
                    final android.os.ParcelFileDescriptor writePfd = pipe[1];
                    final android.os.IBinder binderRef = audioBinder;

                    // Run dump() on a helper thread and read lines on this thread
                    Thread writer = new Thread(() -> {
                        try {
                            binderRef.dump(writePfd.getFileDescriptor(), new String[0]);
                        } catch (Throwable ignored) {
                        } finally {
                            try {
                                writePfd.close();
                            } catch (Throwable ignored) {
                            }
                        }
                    }, "audio-dump-writer");
                    writer.setDaemon(true);
                    writer.start();

                    String secondLastWmLine = null;
                    String lastWmLine = null;
                    try (java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(
                                    new android.os.ParcelFileDescriptor.AutoCloseInputStream(readPfd),
                                    java.nio.charset.StandardCharsets.UTF_8), 8192)) {
                        String line;
                        boolean inVolumeEvents = false;
                        while ((line = br.readLine()) != null) {
                            if (!inVolumeEvents) {
                                if (line.contains("volume changes")) {
                                    inVolumeEvents = true;
                                }
                                continue;
                            }
                            if (line.contains("from android/WindowManager")
                                    && line.contains("adjustSuggestedStreamVolume")) {
                                secondLastWmLine = lastWmLine;
                                lastWmLine = line;
                            } else if (line.startsWith("Events log:") || line.startsWith("Audio event log:")) {
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                    }

                    if (!baselineInitialized) {
                        prevLastWmLine = lastWmLine;
                        baselineInitialized = true;
                    } else if (lastWmLine == null) {
                        if (!wmKeyIsDown) {
                            prevLastWmLine = null;
                        }
                    } else if (!lastWmLine.equals(prevLastWmLine)) {
                        int dir = 0;
                        if (lastWmLine.contains("dir:ADJUST_RAISE")) {
                            dir = 1;
                        } else if (lastWmLine.contains("dir:ADJUST_LOWER")) {
                            dir = -1;
                        }
                        if (mode == ButtonMapper.VOLUME_FIX_MODE_1) {
                            // Mode 1 (Standard): Use InputReader hardware key-down state to distinguish active hold vs released tap
                            boolean singleNewEvent = (prevLastWmLine == null && secondLastWmLine == null)
                                    || (prevLastWmLine != null && secondLastWmLine != null && secondLastWmLine.equals(prevLastWmLine));
                            if (dir != 0) {
                                int kd = checkHardwareKeyDownState(inputBinder);
                                if (kd == 1 || (kd == -1 && !wmKeyIsDown && singleNewEvent)) {
                                    wmKeyIsDown = true;
                                    zeroKeyDownTicks = 0;
                                    lastKeyActiveTime = SystemClock.uptimeMillis();
                                    prevLastWmLine = lastWmLine;
                                    final int d = dir;
                                    handler.post(() -> onVolumeKeyState(d, true, false));
                                } else {
                                    prevLastWmLine = lastWmLine;
                                    if (wmKeyIsDown) {
                                        wmKeyIsDown = false;
                                        zeroKeyDownTicks = 0;
                                        handler.post(() -> onVolumeKeyState(0, false, false));
                                    }
                                }
                            } else {
                                // dir == 0 (e.g. dir:ADJUST_SAME logged on ACTION_UP)
                                prevLastWmLine = lastWmLine;
                                if (wmKeyIsDown) {
                                    wmKeyIsDown = false;
                                    zeroKeyDownTicks = 0;
                                    handler.post(() -> onVolumeKeyState(0, false, false));
                                }
                            }
                        } else {
                            // Mode 2 (HY320 / Projector): Combine AudioService dump with InputReader hardware key state
                            // so holding longer than ~1.5s never gets out-of-phase or mistakes ACTION_UP for ACTION_DOWN
                            int kd = checkHardwareKeyDownState(inputBinder);
                            if (dir == 0 || kd == 0) {
                                // Hardware key is already UP (released) or dir is ADJUST_SAME
                                prevLastWmLine = lastWmLine;
                                if (wmKeyIsDown) {
                                    wmKeyIsDown = false;
                                    zeroKeyDownTicks = 0;
                                    handler.post(() -> onVolumeKeyState(0, false, false));
                                } else if (dir != 0) {
                                    long nowMs = SystemClock.uptimeMillis();
                                    if (lastFastPulseDir == dir && (nowMs - lastFastPulseMs) < 220L) {
                                        final int d = dir;
                                        handler.post(() -> stepVolume(d));
                                    }
                                    lastFastPulseDir = dir;
                                    lastFastPulseMs = nowMs;
                                }
                            } else if (kd == 1) {
                                // Hardware key is physically held DOWN right now
                                zeroKeyDownTicks = 0;
                                lastKeyActiveTime = SystemClock.uptimeMillis();
                                prevLastWmLine = lastWmLine;
                                if (!wmKeyIsDown) {
                                    wmKeyIsDown = true;
                                    final int d = dir;
                                    handler.post(() -> onVolumeKeyState(d, true, false));
                                }
                            } else {
                                // Fallback when InputReader state is unavailable (kd == -1)
                                if (!wmKeyIsDown) {
                                    boolean singleNewEvent = (prevLastWmLine == null && secondLastWmLine == null)
                                            || (prevLastWmLine != null && secondLastWmLine != null && secondLastWmLine.equals(prevLastWmLine));
                                    if (singleNewEvent && dir != 0) {
                                        wmKeyIsDown = true;
                                        zeroKeyDownTicks = 0;
                                        lastKeyActiveTime = SystemClock.uptimeMillis();
                                        prevLastWmLine = lastWmLine;
                                        final int d = dir;
                                        handler.post(() -> onVolumeKeyState(d, true, false));
                                    } else {
                                        long nowMs = SystemClock.uptimeMillis();
                                        if (dir != 0 && lastFastPulseDir == dir && (nowMs - lastFastPulseMs) < 250L) {
                                            final int d = dir;
                                            handler.post(() -> stepVolume(d));
                                        }
                                        lastFastPulseDir = dir;
                                        lastFastPulseMs = nowMs;
                                        prevLastWmLine = lastWmLine;
                                    }
                                } else {
                                    wmKeyIsDown = false;
                                    zeroKeyDownTicks = 0;
                                    prevLastWmLine = lastWmLine;
                                    handler.post(() -> onVolumeKeyState(0, false, false));
                                }
                            }
                        }
                    }

                    // While wmKeyIsDown is true (both Mode 1 & Mode 2), poll InputReader hardware KeyDowns every 45ms
                    // so releasing the button after a short or long hold always stops volume adjustment immediately.
                    if (wmKeyIsDown) {
                        int kd = checkHardwareKeyDownState(inputBinder);
                        if (kd == 0) {
                            zeroKeyDownTicks++;
                            if (mode == ButtonMapper.VOLUME_FIX_MODE_1 || zeroKeyDownTicks >= 2) {
                                wmKeyIsDown = false;
                                zeroKeyDownTicks = 0;
                                handler.post(() -> onVolumeKeyState(0, false, false));
                            }
                        } else if (kd == 1) {
                            zeroKeyDownTicks = 0;
                            lastKeyActiveTime = SystemClock.uptimeMillis();
                        }
                    }

                    Thread.sleep(wmKeyIsDown ? 45L : 60L);
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable t) {
                    try {
                        Thread.sleep(500L);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
            }
            if (wmKeyIsDown) {
                handler.post(() -> onVolumeKeyState(0, false, false));
            }
        }, "vol-audio-dump-watch");
        audioDumpWatchThread.setDaemon(true);
        audioDumpWatchThread.start();
    }

    private synchronized void stopAudioDumpVolumeWatcher() {
        audioDumpWatchActive = false;
        volDir = 0;
        handler.removeCallbacks(volRepeatRunnable);
        if (audioDumpWatchThread != null) {
            audioDumpWatchThread.interrupt();
            audioDumpWatchThread = null;
        }
    }

    private long backDownAt = 0;
    private boolean backHomeFired = false;

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        lastKeyWallMs = System.currentTimeMillis();
        int code = event.getKeyCode();
        if (KeyTestActivity.capture(event)) return true; // écran de test des touches
        if (GuestLock.onAnyKey(this, event)) return true;
        // Appui long de 2 s sur Retour = Accueil (pratique avec la télécommande de la TV, dont le bouton
        // Accueil n'arrive pas toujours au boîtier).
        if (code == KeyEvent.KEYCODE_BACK) {
            long now = android.os.SystemClock.uptimeMillis();
            if (event.getAction() == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) { backDownAt = now; backHomeFired = false; }
                else if (!backHomeFired && now - backDownAt >= 2000) { backHomeFired = true; GuestLock.bounceHome(this); return true; }
                if (backHomeFired) return true;
            } else if (event.getAction() == KeyEvent.ACTION_UP) {
                if (backHomeFired) { backHomeFired = false; return true; }
                if (backDownAt > 0 && now - backDownAt >= 2000) { backDownAt = 0; GuestLock.bounceHome(this); return true; }
            }
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0
                && (code == KeyEvent.KEYCODE_BACK
                    || code == KeyEvent.KEYCODE_HOME
                    || code == KeyEvent.KEYCODE_ESCAPE
                    || code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                    || code == KeyEvent.KEYCODE_MEDIA_STOP
                    || code == KeyEvent.KEYCODE_MEDIA_PAUSE
                    || code == KeyEvent.KEYCODE_DPAD_CENTER)) {
            MediaWatchService.pollActiveSessionsImmediate(this);
        }
        // Fallback when LocalAdb getevent watcher is not connected (Mode 1 or when DUMP permission is not active)
        if (!LocalAdb.volWatchConnected
                && (ButtonMapper.getVolumeHoldFixMode(this) == ButtonMapper.VOLUME_FIX_MODE_1 || !LocalAdb.hasDumpPermission(this))
                && (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN)
                && ButtonMapper.isVolumeHoldFixEnabled(this)
                && !ButtonMapper.isKeyCustomMapped(this, code)) {
            int dir = (code == KeyEvent.KEYCODE_VOLUME_UP) ? 1 : -1;
            int action = event.getAction();
            if (action == KeyEvent.ACTION_DOWN) {
                onVolumeKeyState(dir, true, event.getRepeatCount() > 0);
            } else if (action == KeyEvent.ACTION_UP) {
                onVolumeKeyState(dir, false, false);
            }
            return false;
        }
        if (ButtonMapper.handleKeyEvent(this, event)) {
            return true;
        }
        return super.onKeyEvent(event);
    }

    static boolean sleep() {
        PowerService s = instance;
        return s != null && Build.VERSION.SDK_INT >= 28 && s.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    static boolean sendGlobalAction(int action) {
        PowerService s = instance;
        return s != null && s.performGlobalAction(action);
    }

    static void forceStop(Context c, List<String> pkgs, Runnable done) {
        if (instance == null || pkgs.isEmpty()) {
            if (done != null) done.run();
            return;
        }
        queue.clear();
        queue.addAll(pkgs);
        onDone = done;
        next(c);
    }

    private static void next(Context c) {
        handler.removeCallbacks(timeout);
        if (queue.isEmpty() || instance == null) {
            current = null;
            Runnable r = onDone;
            onDone = null;
            if (c != null) {
                c.startActivity(new Intent(c, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            }
            if (r != null) r.run();
            return;
        }
        current = queue.remove(0);
        clickedStop = false;
        clickedOk = false;
        try {
            c.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + current))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
            handler.postDelayed(timeout, 2500);
        } catch (Exception e) {
            next(c);
        }
    }

    private static void advance() {
        if (instance != null) next(instance);
    }

    /** Appli d'appairage du fabricant (ex. com.mft.rcupair sur Mecool) : on la désactive pour qu'elle ne revienne plus. */
    private void disablePairingApp(String pkg) {
        if (!pkg.toLowerCase(java.util.Locale.ROOT).matches(".*(rcupair|remotepair|rcpair|btremote|remotecontrolpair).*")) return;
        final android.content.Context c = getApplicationContext();
        c.getSharedPreferences("villa", MODE_PRIVATE).edit().putString("pairing_pkg", pkg).apply();
        new Thread(() -> neutralizePairingApp(c, pkg), "disable-pairing").start();
    }

    /**
     * Bouton micro de la télécommande : l'assistant vocal Google est désactivé (il permettrait d'ouvrir
     * les réglages de la TV à la voix). Réversible : « pm enable com.google.android.katniss ».
     */
    static void disableAssistant(Context c) {
        if (!GuestLock.isEnabled(c)) return;
        String pkg = "com.google.android.katniss";
        String status;
        try {
            android.content.pm.ApplicationInfo ai;
            try { ai = c.getPackageManager().getApplicationInfo(pkg, 0); } catch (Exception notInstalled) { return; }
            if (!ai.enabled) return; // déjà fait
            String out = LocalAdb.execShellOutput(c, "pm disable-user --user 0 " + pkg + " 2>&1");
            status = out != null && out.contains("disabled") ? "✓ assistant vocal désactivé"
                    : "✗ assistant vocal : " + (out == null ? "pas de réponse" : out.trim());
        } catch (Throwable t) {
            status = "✗ assistant vocal : " + t.getMessage();
        }
        c.getSharedPreferences("villa", Context.MODE_PRIVATE).edit().putString("assistant_disabled", status).apply();
    }

    /** Applis d'appairage connues des boîtiers (Mecool / Skyworth). */
    static final String[] PAIRING_PKGS = {"com.mft.rcupair", "com.skyworthdigital.rcupair"};

    /**
     * Désactive l'appli d'appairage ; si le fabricant l'interdit, on la retire pour l'utilisateur
     * (réversible : « cmd package install-existing <paquet> »). Résultat affiché dans Maison.
     */
    static void neutralizePairingApp(Context c, String pkg) {
        String status;
        try {
            try { c.getPackageManager().getPackageInfo(pkg, 0); } catch (Exception notInstalled) { return; }
            String out = LocalAdb.execShellOutput(c, "pm disable-user --user 0 " + pkg + " 2>&1; pm list packages -d | grep -c " + pkg);
            boolean disabled = out != null && out.trim().endsWith("1");
            if (disabled) {
                status = "✓ " + pkg + " désactivée";
            } else {
                String out2 = LocalAdb.execShellOutput(c, "pm uninstall -k --user 0 " + pkg + " 2>&1");
                status = out2 != null && out2.contains("Success") ? "✓ " + pkg + " retirée (réversible)"
                        : "✗ " + pkg + " : " + (out == null ? "" : out.trim()) + " / " + (out2 == null ? "" : out2.trim());
            }
        } catch (Throwable t) {
            status = "✗ " + pkg + " : " + t.getMessage();
        }
        c.getSharedPreferences("villa", Context.MODE_PRIVATE).edit().putString("pairing_disabled", status).apply();
    }

    static boolean isRemotePairingScreen(String pkg, String cls) {
        String s = (pkg + "/" + cls).toLowerCase(java.util.Locale.ROOT);
        if (s.startsWith("com.techgenius.")) return false;
        return s.matches(".*(remote.?pair|pair.?remote|rcu.?pair|pair.?rcu|remotecontrol.?pair|btremote|bt_remote"
                + "|remote.?setup|pairing.?activity|remotepair|pairremote|rcpair|tvpairing).*");
    }

    /** Derniers écrans affichés (pour identifier un écran gênant depuis Maison). */
    private void logScreen(String pkg, String cls) {
        if (pkg.startsWith("com.techgenius.") || cls.isEmpty() || cls.startsWith("android.widget")) return;
        android.content.SharedPreferences p = getSharedPreferences("villa", MODE_PRIVATE);
        String entry = pkg + "/" + cls;
        String old = p.getString("last_screens", "");
        if (old.startsWith(entry)) return;
        String[] parts = old.isEmpty() ? new String[0] : old.split("\n");
        StringBuilder sb = new StringBuilder(entry);
        for (int i = 0; i < Math.min(parts.length, 7); i++) sb.append('\n').append(parts[i]);
        p.edit().putString("last_screens", sb.toString()).apply();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e != null && e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getPackageName() != null) {
            String fgPkg = e.getPackageName().toString();
            RecentAppsOverlay.recordAppUsed(this, fgPkg);
            UsageStats.onForeground(this, fgPkg);
            GuestLock.onForeground(this, fgPkg);
            if (GuestLock.isLockedPackage(fgPkg) && GuestLock.isLocked(this)) {
                GuestLock.bounceHome(this);
            }
            // Bouton micro : l'assistant vocal est refermé aussitôt pour les clients.
            if (GuestLock.isAssistantPackage(fgPkg) && GuestLock.isLocked(this)) {
                try { performGlobalAction(GLOBAL_ACTION_BACK); } catch (Throwable ignored) { }
                GuestLock.bounceHome(this);
            }
            // Boîtiers (Mecool…) : l'écran « appairer la télécommande » revient quand on utilise la
            // télécommande de la TV (HDMI-CEC). On le ferme toujours (l'appairage reste possible
            // depuis Réglages TV → Télécommandes et accessoires).
            String fgCls = e.getClassName() == null ? "" : e.getClassName().toString();
            logScreen(fgPkg, fgCls);
            // TV sans port 5555 (Sony…) : dans les Paramètres, on guette le code d'association du débogage sans fil.
            if (fgPkg.contains("settings") && AdbSansFil.disponible() && !LocalAdb.hasWriteSecureSettings(this)) {
                AdbSansFil.armer(this);
            }
            // Écran de mise à jour système (Google ou fabricant) : fermé pour les clients, pour qu'une
            // mise à jour qui remet la box à zéro ne puisse pas être lancée d'un simple « OK ».
            if (GuestLock.isLocked(this) && (fgCls.contains("SystemUpdate") || fgPkg.startsWith("com.sdt."))) {
                try { performGlobalAction(GLOBAL_ACTION_BACK); } catch (Throwable ignored) { }
                GuestLock.bounceHome(this);
            }
            if (GuestLock.isEnabled(this) && isRemotePairingScreen(fgPkg, fgCls)) {
                getSharedPreferences("villa", MODE_PRIVATE).edit().putString("pairing_blocked",
                        fgPkg + "/" + fgCls + " — " + new java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE)
                                .format(new java.util.Date())).apply();
                GuestLock.bounceHome(this);
                disablePairingApp(fgPkg);
            }
            MediaWatchService.pollActiveSessionsAsync(this);

            // Fire TV Stick ("Home on Fire" style) & OEM Home Button Fix:
            // On Fire OS 7/8, Amazon intercepts KEYCODE_HOME before onKeyEvent and launches com.amazon.tv.launcher
            // or com.amazon.firehomestarter. When Home Button Fix is enabled, intercept its window immediately!
            if (ButtonMapper.isHomeFixEnabled(this)
                    && ("com.amazon.tv.launcher".equals(fgPkg) || "com.amazon.firehomestarter".equals(fgPkg))) {
                BootReceiver.launchHomeImmediately(this);
                return;
            }

            // Fast boot guard: during the first 40s after system boot, if "Launch on System Boot" is enabled
            // and a stock OEM/Chinese TV launcher pops to the foreground, immediately bring tvOS Launcher to front!
            if (SystemClock.elapsedRealtime() < 160_000L
                    && (SystemClock.elapsedRealtime() - serviceConnectedElapsedMs) < 40_000L
                    && BootReceiver.isLaunchOnBootEnabled(this)) {
                for (String stockLauncher : Perms.getStockTvHomePackages()) {
                    if (stockLauncher.equals(fgPkg)) {
                        BootReceiver.launchHomeImmediately(this);
                        break;
                    }
                }
            }
        }
        if (current == null) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        try {
            if (!clickedStop) {
                AccessibilityNodeInfo stop = findButton(root,
                        "force stop", "force_stop", "forcestop",
                        "zorla durdur", "durdurmaya zorla",
                        "arr\u00eater", "forzar detenci\u00f3n", "beenden erzwingen", "\u5f3a\u884c\u505c\u6b62");
                if (stop != null) {
                    if (!stop.isEnabled()) {
                        advance();
                        return;
                    }
                    stop.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    clickedStop = true;
                    handler.removeCallbacks(timeout);
                    handler.postDelayed(timeout, 1500);
                    return;
                }
            }
            if (clickedStop && !clickedOk) {
                AccessibilityNodeInfo ok = findButton(root,
                        "android:id/button1", "ok", "tamam", "force stop", "zorla durdur");
                if (ok != null && ok.isEnabled()) {
                    ok.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                    clickedOk = true;
                    handler.removeCallbacks(timeout);
                    handler.postDelayed(timeout, 250);
                }
            }
        } finally {
            root.recycle();
        }
    }

    private static AccessibilityNodeInfo findButton(AccessibilityNodeInfo n, String... needles) {
        if (n == null) return null;
        String id = n.getViewIdResourceName() != null ? n.getViewIdResourceName().toLowerCase() : "";
        String txt = n.getText() != null ? n.getText().toString().toLowerCase() : "";
        String desc = n.getContentDescription() != null ? n.getContentDescription().toString().toLowerCase() : "";
        for (String s : needles) {
            if (id.contains(s) || txt.equals(s) || desc.equals(s)) {
                for (AccessibilityNodeInfo p = n; p != null; p = p.getParent()) {
                    if (p.isClickable()) return p;
                }
            }
        }
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo r = findButton(n.getChild(i), needles);
            if (r != null) return r;
        }
        return null;
    }

    @Override
    public void onInterrupt() {
    }
}
