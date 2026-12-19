package com.techgenius.tvoslauncher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.widget.Toast;

/**
 * Verrouillage invités (actif par défaut une fois la configuration initiale terminée).
 *
 * Verrouillé : seules les touches de navigation et d'usage restent actives (flèches, OK, Retour,
 * Home, Power, Muet, Volume +/-, Lecture/Pause). Toutes les autres touches sont ignorées, les réglages de la TV
 * renvoient à l'accueil, et les réglages du launcher et l'appui long sur les applis sont bloqués.
 *
 * Déverrouillage admin : appui long (7 s) sur OK depuis l'accueil ; un appui de 3 s le referme. Tout est
 * ouvert pendant 10 minutes, ou jusqu'à la mise en veille.
 */
final class GuestLock {
    private static final String PREFS = "guest_lock";
    private static final String K_ENABLED = "enabled";
    private static final long UNLOCK_MS = 10 * 60_000L;
    private static final long HOLD_MS = 7_000L;       // pour entrer en mode admin
    private static final long EXIT_HOLD_MS = 3_000L;  // pour en sortir

    private static volatile long unlockedUntil = 0L;
    private static long lastBounceMs = 0L;

    /** Applis système verrouillées (réglages Android TV / Google TV). */
    static final String[] LOCKED_PACKAGES = {
            "com.android.tv.settings",
            "com.google.android.tv.settings",
            "com.android.settings",
    };

    /** Assistant vocal (bouton micro) : il ouvrirait les réglages de la TV à la voix. */
    static final String[] ASSISTANT_PACKAGES = {
            "com.google.android.katniss",
            "com.google.android.googlequicksearchbox",
    };

    static boolean isAssistantPackage(String pkg) {
        if (pkg == null) return false;
        for (String p : ASSISTANT_PACKAGES) if (p.equals(pkg)) return true;
        return false;
    }

    private GuestLock() { }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context c) { return prefs(c).getBoolean(K_ENABLED, true); }

    static void setEnabled(Context c, boolean on) {
        prefs(c).edit().putBoolean(K_ENABLED, on).apply();
        unlockedUntil = on ? System.currentTimeMillis() + UNLOCK_MS : 0L;
    }

    private static boolean setupDone(Context c) {
        return c.getApplicationContext().getSharedPreferences("setup", Context.MODE_PRIVATE)
                .getBoolean(SetupActivity.K_DONE, false);
    }

    static boolean isLocked(Context c) {
        return isEnabled(c) && setupDone(c) && System.currentTimeMillis() > unlockedUntil;
    }

    static void lock() { unlockedUntil = 0L; }

    static boolean isLockedPackage(String pkg) {
        if (pkg == null || pkg.startsWith("com.techgenius.")) return false;
        for (String p : LOCKED_PACKAGES) if (p.equals(pkg)) return true;
        // Panneaux de réglages des fabricants (ex. réglages rapides Sony).
        return pkg.toLowerCase(java.util.Locale.ROOT).contains("settings");
    }

    /** Touches toujours autorisées pour les invités. */
    private static boolean isAllowedKey(int k) {
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BACK: case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_POWER:
            // Télécommandes de TV (Sony…) : Power arrive souvent sous un autre code que KEYCODE_POWER.
            case KeyEvent.KEYCODE_TV_POWER: case KeyEvent.KEYCODE_SLEEP:
            case KeyEvent.KEYCODE_WAKEUP: case KeyEvent.KEYCODE_SOFT_SLEEP:
            case KeyEvent.KEYCODE_VOLUME_UP: case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                return true;
            default:
                // Toute touche d'alimentation, quel que soit son code (TV, boîtier, ampli, veille, réveil).
                String n = KeyEvent.keyCodeToString(k);
                return n.contains("POWER") || n.contains("SLEEP") || n.contains("WAKEUP");
        }
    }

    /** Dernières touches de la télécommande (code, scancode, ce qu'il en est advenu), pour identifier une touche. */
    static void noteKey(Context c, KeyEvent e, String what) {
        if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() > 0) return;
        try {
            SharedPreferences p = c.getSharedPreferences("villa", Context.MODE_PRIVATE);
            String entry = KeyEvent.keyCodeToString(e.getKeyCode()).replace("KEYCODE_", "") + " (" + e.getKeyCode()
                    + ", scan " + e.getScanCode() + ") " + what + " — "
                    + new java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.FRANCE).format(new java.util.Date());
            String old = p.getString("keys_blocked", "");
            String[] parts = old.isEmpty() ? new String[0] : old.split("\n");
            StringBuilder sb = new StringBuilder(entry);
            for (int i = 0; i < Math.min(parts.length, 5); i++) sb.append('\n').append(parts[i]);
            p.edit().putString("keys_blocked", sb.toString()).apply();
        } catch (Throwable ignored) { }
    }

    /** Ajoute l'appli ouverte à la dernière touche notée. */
    private static void noteKeyResult(Context c, String what) {
        try {
            SharedPreferences p = c.getSharedPreferences("villa", Context.MODE_PRIVATE);
            String old = p.getString("keys_blocked", "");
            if (old.isEmpty()) return;
            int nl = old.indexOf('\n');
            String first = nl < 0 ? old : old.substring(0, nl);
            int dash = first.lastIndexOf(" — ");
            if (dash > 0) first = first.substring(0, dash) + " " + what + first.substring(dash);
            p.edit().putString("keys_blocked", first + (nl < 0 ? "" : old.substring(nl))).apply();
        } catch (Throwable ignored) { }
    }

    private static boolean isNavKey(int k) {
        switch (k) {
            case KeyEvent.KEYCODE_DPAD_UP: case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_LEFT: case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_CENTER: case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_BACK:
                return true;
            default:
                return false;
        }
    }

    /** Boîtier branché sur une TV (Mecool, Chromecast…) : pas d'entrée HDMI, donc pas de vraie touche « Source ». */
    private static Boolean box;
    static boolean estBoitier(Context c) { return isBox(c); }

    private static boolean isBox(Context c) {
        if (box == null) {
            boolean hdmi = false;
            try {
                android.media.tv.TvInputManager tim = (android.media.tv.TvInputManager) c.getSystemService(Context.TV_INPUT_SERVICE);
                if (tim != null) for (android.media.tv.TvInputInfo i : tim.getTvInputList())
                    if (i.getType() == android.media.tv.TvInputInfo.TYPE_HDMI) { hdmi = true; break; }
            } catch (Throwable ignored) { }
            box = !hdmi;
        }
        return box;
    }

    /** Touche « TV » : selon les télécommandes, TV, Guide (programme TV), ou Source sur un boîtier. */
    private static boolean isTvKey(Context c, int k) {
        return k == KeyEvent.KEYCODE_TV || k == KeyEvent.KEYCODE_GUIDE
                || (k == KeyEvent.KEYCODE_TV_INPUT && isBox(c));
    }

    private static boolean onHome() {
        MainActivity m = MainActivity.activeInstance;
        return m != null && m.resumed;
    }

    /** Touches système toujours bloquées (réglages, sources, chaînes, chiffres, recherche, assistant…). */
    private static boolean isSystemKey(int k) {
        if (k >= KeyEvent.KEYCODE_0 && k <= KeyEvent.KEYCODE_9) return true;
        if (k >= KeyEvent.KEYCODE_CHANNEL_UP && k <= KeyEvent.KEYCODE_APP_SWITCH) return true;   // 166-187
        // Touches BUTTON_1 à 16 : les récepteurs IR de TV (Sony…) y mettent menu, réglages rapides, etc.
        if (k >= KeyEvent.KEYCODE_BUTTON_1 && k <= KeyEvent.KEYCODE_BUTTON_16) return true;     // 188-203
        if (k >= KeyEvent.KEYCODE_PAIRING && k <= KeyEvent.KEYCODE_ALL_APPS) return true;        // 225-284
        switch (k) {
            case KeyEvent.KEYCODE_MENU: case KeyEvent.KEYCODE_NOTIFICATION:
            case KeyEvent.KEYCODE_SEARCH: case KeyEvent.KEYCODE_ASSIST:
            case KeyEvent.KEYCODE_SETTINGS: case KeyEvent.KEYCODE_EXPLORER:
            case KeyEvent.KEYCODE_VIDEO_APP_3:   // Sony Pictures Core (télécommande Sony)
                return true;
            default:
                return false;
        }
    }

    /**
     * Touche d'appli de la télécommande (Netflix, Prime Video, YouTube…) : chaque marque a ses propres codes,
     * on la laisse donc passer et on regarde l'appli qui s'ouvre. Si c'est une appli de l'accueil installée,
     * elle reste ouverte ; sinon (appli absente → Play Store, appli non proposée) retour à l'accueil.
     */
    private static volatile long appKeyUntil = 0L;

    /** Appelée pour chaque touche par le service d'accessibilité. Renvoie true si la touche est avalée. */
    /** Ce que fait une touche en mode client (écran de test des touches). */
    static String describeKey(Context c, int code) {
        if (isNavKey(code)) return "navigation";
        if (code == KeyEvent.KEYCODE_HOME) return "retour à l'accueil";
        String n = KeyEvent.keyCodeToString(code);
        if (n.contains("POWER") || n.contains("SLEEP") || n.contains("WAKEUP")) return "alimentation (passe)";
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE)
            return "volume (passe au système)";
        if (isAllowedKey(code)) return "passe";
        if (isTvKey(c, code)) return "ouvre Next";
        if (isSystemKey(code)) return "bloquée";
        return "touche d'appli : passe, l'appli doit être sur l'accueil";
    }

    static boolean onAnyKey(Context c, KeyEvent e) {
        int code = e.getKeyCode();
        boolean locked = isLocked(c);
        if (!locked) {
            if (!isNavKey(code)) noteKey(c, e, "(mode admin)");
            return false;
        }
        trackOkHold(c, e);
        if (isNavKey(code)) return false;
        if (isAllowedKey(code)) { noteKey(c, e, "passe"); return false; }
        if (isTvKey(c, code)) {
            // Touche TV : ouvre Next (ITVSTREAM).
            noteKey(c, e, "→ Next");
            if (e.getAction() == KeyEvent.ACTION_UP) launchNext(c);
            return true;
        }
        if (isSystemKey(code)) { noteKey(c, e, "bloquée"); return true; }
        noteKey(c, e, "touche d'appli");
        if (e.getAction() == KeyEvent.ACTION_DOWN) appKeyUntil = SystemClock.uptimeMillis() + 5000L;
        return false;
    }

    private static void launchNext(Context c) {
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            Intent i = pm.getLeanbackLaunchIntentForPackage(ItvTile.PKG);
            if (i == null) i = pm.getLaunchIntentForPackage(ItvTile.PKG);
            if (i != null) c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable ignored) { }
    }

    /** Écran ouvert (service d'accessibilité) : vérifie ce qu'a ouvert une touche d'appli. */
    static void onForeground(Context c, String pkg) {
        if (appKeyUntil == 0L || pkg == null) return;
        if (SystemClock.uptimeMillis() > appKeyUntil || !isLocked(c)) { appKeyUntil = 0L; return; }
        // Écrans de passage (barre système, clavier) : on attend l'appli elle-même.
        if (pkg.equals("com.android.systemui") || pkg.contains("inputmethod") || pkg.equals("android")) return;
        // Écran de passage d'un service système (gestionnaire de touches du fabricant…) : pas une appli, on attend.
        if (!pkg.equals(c.getPackageName()) && !launchable(c, pkg)) return;
        appKeyUntil = 0L;
        if (pkg.equals(c.getPackageName()) || MainActivity.villaRank("", pkg) >= 0) { noteKeyResult(c, "ouvre " + pkg); return; }
        noteKeyResult(c, "a ouvert " + pkg + " → accueil");
        bounceHome(c);
    }

    private static boolean launchable(Context c, String pkg) {
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            return pm.getLeanbackLaunchIntentForPackage(pkg) != null || pm.getLaunchIntentForPackage(pkg) != null;
        } catch (Throwable t) {
            return true;
        }
    }

    private static long okDownAt = 0L;

    /**
     * Mode admin : OK maintenu 7 secondes sur l'accueil. Mesuré avec notre propre horloge, au fil
     * des répétitions comme au relâchement (certaines télécommandes n'envoient pas de répétitions).
     * Appelée par le service d'accessibilité et par l'accueil lui-même.
     */
    static void trackOkHold(Context c, KeyEvent e) {
        int code = e.getKeyCode();
        if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) return;
        if (!isEnabled(c) || !onHome()) return;
        long now = SystemClock.uptimeMillis();
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            okDownAt = now;
            return;
        }
        if (okDownAt > 0 && now - okDownAt >= (isLocked(c) ? HOLD_MS : EXIT_HOLD_MS)) {
            okDownAt = 0L;
            if (isLocked(c)) {
                unlockedUntil = System.currentTimeMillis() + UNLOCK_MS;
                MainActivity.onAdminUnlocked();
            } else {
                lock();
                Toast.makeText(c, "Mode admin désactivé", Toast.LENGTH_SHORT).show();
                MainActivity.onAdminLocked();
            }
        }
        if (e.getAction() == KeyEvent.ACTION_UP) okDownAt = 0L;
    }

    /** Réglages de la TV ouverts alors que c'est verrouillé : retour à l'accueil. */
    static void bounceHome(Context c) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastBounceMs < 1500L) return;
        lastBounceMs = now;
        try {
            c.startActivity(new Intent(c, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        } catch (Throwable ignored) {
        }
    }

    /** Lance onOk si déverrouillé ; sinon onCancel (peut être null). */
    static void require(Activity a, Runnable onOk, Runnable onCancel) {
        if (!isLocked(a)) {
            onOk.run();
        } else if (onCancel != null) {
            onCancel.run();
        }
    }
}
