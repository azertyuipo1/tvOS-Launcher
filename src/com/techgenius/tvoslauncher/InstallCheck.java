package com.techgenius.tvoslauncher;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.List;

/** Ce qui manque à l'installation de la TV (liste vide = installation complète). */
final class InstallCheck {
    private InstallCheck() { }

    static boolean accessibilityEnabled(Context c) {
        try {
            String on = android.provider.Settings.Secure.getString(c.getContentResolver(),
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            return on != null && on.contains(c.getPackageName() + "/")
                    && android.provider.Settings.Secure.getInt(c.getContentResolver(),
                            android.provider.Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1;
        } catch (Throwable t) {
            return false;
        }
    }

    static List<String> missing(Context c) {
        List<String> miss = new ArrayList<>();
        // Service activé dans les réglages mais pas encore relancé (juste après une mise à jour, au réveil) : pas un souci.
        if (PowerService.instance == null && !accessibilityEnabled(c)) miss.add("service d'accessibilité");
        if (!LocalAdb.isPaired(c)) miss.add("ADB local");
        try {
            ResolveInfo home = c.getPackageManager().resolveActivity(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY);
            if (home == null || home.activityInfo == null || !c.getPackageName().equals(home.activityInfo.packageName)) {
                miss.add("accueil d'origine à désactiver");
            }
        } catch (Throwable ignored) { }
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26 && !c.getPackageManager().canRequestPackageInstalls()) {
                miss.add("autorisation de mise à jour");
            }
        } catch (Throwable ignored) { }
        if (!GuestLock.isEnabled(c)) miss.add("verrou clients");
        if (!VillaFolder.isConfigured(c)) miss.add("villa non configurée");
        return miss;
    }

    /** Applis de l'accueil de la villa qui ne sont pas encore installées (noms). */
    static List<String> missingApps(Context c) {
        List<String> out = new ArrayList<>();
        try {
            MainActivity.refreshVillaApps(c);
            PackageManager pm = c.getPackageManager();
            for (String[] app : MainActivity.VILLA_APPS) {
                boolean found = false;
                for (String pkg : app[2].split("\\|")) {
                    try { pm.getPackageInfo(pkg, 0); found = true; break; } catch (Exception ignored) { }
                }
                if (!found) out.add(app[0]);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    static String summary(Context c) {
        List<String> miss = missing(c);
        return miss.isEmpty() ? "✓ complète" : "✗ manque : " + android.text.TextUtils.join(", ", miss);
    }

    /** Applications de mise à jour système présentes sur la box (nom exact et état). Une mise à
     *  jour du fabricant peut remettre la box à zéro : on les identifie avant de les couper. */
    static String majSysteme(android.content.Context c) {
        StringBuilder b = new StringBuilder();
        try {
            android.content.pm.PackageManager pm = c.getPackageManager();
            java.util.regex.Pattern motif = java.util.regex.Pattern.compile(
                    "(^|[._])(ota|fota)([._]|$)|update|upgrade");
            for (android.content.pm.ApplicationInfo ai
                    : pm.getInstalledApplications(android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS)) {
                String p = ai.packageName;
                if (p.equals(c.getPackageName())) continue;
                if (!motif.matcher(p.toLowerCase(java.util.Locale.ROOT)).find()) continue;
                if (b.length() > 0) b.append(", ");
                b.append(p).append(ai.enabled ? "" : " (désactivée)");
            }
        } catch (Throwable ignored) { }
        int coupe = android.provider.Settings.Global.getInt(c.getContentResolver(), "ota_disable_automatic_update", 0);
        String attente = c.getSharedPreferences("villa", android.content.Context.MODE_PRIVATE).getString("maj_attente", "");
        return (attente.isEmpty() ? "" : "✗ mise à jour en attente (" + attente + ") · ")
                + (coupe == 1 ? "installation automatique coupée" : "✗ installation automatique active")
                + (b.length() > 0 ? " · " + b : "");
    }

    /** Composants de la porte dérobée XCPE trouvée par Google en novembre 2026 dans le firmware de
     *  boîtiers Mecool (Videostrong) : x.cpe, com.oemservice, com.abc.nexus. Liste ceux présents. */
    static String porteDerobee(android.content.Context c) {
        StringBuilder b = new StringBuilder();
        for (String p : new String[]{"x.cpe", "com.oemservice", "com.abc.nexus"}) {
            try {
                android.content.pm.ApplicationInfo ai = c.getPackageManager().getApplicationInfo(p,
                        android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS);
                if (b.length() > 0) b.append(", ");
                b.append(p).append(ai.enabled ? "" : " (désactivée)");
            } catch (Throwable absent) { }
        }
        return b.toString();
    }
}
