package fr.cinema.accueil;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.provider.Settings;
import android.util.Log;
import java.util.ArrayList;
import java.util.List;

/**
 * Ouvre les Paramètres Fire TV de façon sûre : Fire OS ne répond pas toujours à l'ouverture
 * « standard » des paramètres, on essaie donc plusieurs portes, la première qui marche gagne.
 */
final class SysIntents {
    static final String SETTINGS = "settings", APPS = "apps";
    private static final String[] SETTINGS_PKGS = {"com.amazon.tv.settings.v2", "com.amazon.tv.settings"};

    static List<Intent> candidates(Context c, String what) {
        PackageManager pm = c.getPackageManager();
        List<Intent> out = new ArrayList<>();
        // Les vrais Paramètres Fire TV : ceux qu'ouvre la roue dentée de l'accueil Amazon.
        // (La demande « standard » d'Android est envoyée par Fire OS vers un écran factice qui ne fait rien.)
        add(out, pm, new Intent(Settings.ACTION_SETTINGS)
                .setComponent(new ComponentName("com.amazon.tv.launcher", "com.amazon.tv.launcher.ui.SettingsActivity")));
        if (APPS.equals(what)) {
            add(out, pm, new Intent(Settings.ACTION_APPLICATION_SETTINGS));
            add(out, pm, new Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS));
        }
        add(out, pm, new Intent(Settings.ACTION_SETTINGS));
        for (String p : SETTINGS_PKGS) {
            try { add(out, pm, pm.getLeanbackLaunchIntentForPackage(p)); } catch (Throwable ignored) { }
            try { add(out, pm, pm.getLaunchIntentForPackage(p)); } catch (Throwable ignored) { }
            add(out, pm, new Intent(Intent.ACTION_MAIN).setComponent(new ComponentName(p, p + ".tv.SettingsActivity")));
        }
        return out;
    }

    private static void add(List<Intent> out, PackageManager pm, Intent i) {
        if (i == null) return;
        try {
            ComponentName cn = i.resolveActivity(pm);
            if (cn == null || cn.getClassName().contains("Dummy")) return;   // écran factice de Fire OS
        } catch (Throwable t) { return; }
        out.add(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    /** Essaie chaque porte ; renvoie la classe ouverte (pour le journal) ou null si tout a échoué. */
    static String open(Context c, String what) {
        for (Intent i : candidates(c, what)) {
            try {
                c.startActivity(i);
                ComponentName cn = i.resolveActivity(c.getPackageManager());
                String target = cn == null ? null : cn.getPackageName() + "/" + cn.getClassName();
                Log.i(Guard.TAG, "Paramètres ouverts via " + target);
                return target;
            } catch (Throwable t) {
                Log.w(Guard.TAG, "porte refusée : " + i + " → " + t);
            }
        }
        Log.w(Guard.TAG, "aucune porte vers les Paramètres n'a fonctionné");
        return null;
    }
}
