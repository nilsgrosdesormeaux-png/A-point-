package fr.cinema.accueil;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.KeyEvent;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * L'accueil Cinéma « au-dessus de tout ».
 * Fire OS traite le bouton Accueil avant n'importe quelle appli et ouvre son propre accueil.
 * Solution : dès que tu es sur l'accueil, l'écran Cinéma est affiché dans une couche
 * d'accessibilité qui reste par-dessus tout. Quand tu appuies sur Accueil, l'accueil Amazon
 * s'ouvre DESSOUS, invisible ; on bascule simplement en mode « fond d'écran seul ».
 * La couche s'efface dès qu'une appli passe au premier plan, et revient quand tu reviens.
 */
public class HomeGuardService extends AccessibilityService implements HomeScreen.Host {
    private static final String AMAZON_HOME = "com.amazon.tv.launcher";
    private static final String[] LET_THROUGH = {"Settings", "Quick", "Dialog", "Notification", "Profile"};
    private static final long[] RETRY = {0, 150, 400, 800, 1300, 2000, 2800, 3600, 4400, 5100, 5600, 6300, 7200, 8500, 10000, 12000};

    private final Handler h = new Handler(Looper.getMainLooper());
    private HomeScreen home;          // gardé en mémoire : réafficher la couche est instantané
    private boolean shown;
    private boolean cinemaUnder;      // l'activité Cinéma est sous la couche
    private int attempt;
    private AppRepo repo;
    private String target;            // appli lancée depuis la couche, en attente
    private BroadcastReceiver receiver;
    private final Runnable giveUp = () -> { if (target != null) { target = null; hide(); } };
    private long lastHomeAt = -100000;   // dernier appui Accueil (Fire OS bloque les ouvertures ~5 s après)
    private boolean afterMenu;
    private long shownAt;
    /**
     * Passage libre vers les Paramètres Fire TV : sur certaines Fire TV, les Paramètres vivent
     * DANS l'appli d'accueil Amazon. Sans ce passage, Cinéma les prenait pour l'accueil Amazon
     * et les recouvrait aussitôt (la tuile Paramètres semblait ne rien faire).
     */
    static final String ACTION_PASS = "fr.cinema.accueil.PASSAGE";
    private long passUntil;
    private String passCls;
    private long passOpenedAt;

    @Override protected void onServiceConnected() {
        Guard.serviceAlive = true;
        Guard.startKeeper(this);
        AccessibilityServiceInfo info = getServiceInfo();
        if (info != null) {
            info.flags |= AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            setServiceInfo(info);
        }
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                if (MainActivity.ACTION_OVERLAY.equals(i.getAction())) {
                    boolean afterMenu = i.getBooleanExtra("apresMenu", false);
                    if ("menu".equals(target) && !afterMenu) return;   // menu de tuile encore ouvert
                    target = null;
                    cinemaUnder = true;
                    afterMenu = i.getBooleanExtra("apresMenu", false);
                    show(false);
                }
                else if (repo != null) repo.dirty = true;
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addDataScheme("package");
        registerReceiver(receiver, f);
        registerReceiver(receiver, new IntentFilter(MainActivity.ACTION_OVERLAY));
        registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { openPass(i.getStringExtra("cls")); }
        }, new IntentFilter(ACTION_PASS));
        Log.i(Guard.TAG, "service Accueil prêt");
    }

    // ---------- sortie des Paramètres Fire TV ----------
    // Les Paramètres vivent dans l'écran Amazon : en les quittant, Fire OS ne prévient personne.
    // On écoute donc la touche Retour : maintenue (ou 3 appuis rapides) = retour à Cinéma.
    // Sans aucune touche pendant 3 minutes, Cinéma revient aussi tout seul.
    private long backDownAt, firstTapAt, lastKeyAt;
    private int taps;

    @Override protected boolean onKeyEvent(KeyEvent e) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now >= passUntil) return false;
        lastKeyAt = now;
        if (e.getKeyCode() != KeyEvent.KEYCODE_BACK) return false;
        if (e.getAction() == KeyEvent.ACTION_DOWN) {
            if (e.getRepeatCount() == 0) backDownAt = e.getEventTime();
            else if (e.getEventTime() - backDownAt >= 700) { exitPass("Retour maintenu"); return true; }
            return false;
        }
        if (e.getAction() == KeyEvent.ACTION_UP) {
            if (e.getEventTime() - backDownAt >= 700) { exitPass("Retour maintenu"); return true; }
            if (now - firstTapAt > 1500) { firstTapAt = now; taps = 0; }
            if (++taps >= 3) { exitPass("3 appuis sur Retour"); return true; }
        }
        return false;
    }

    private final Runnable idleCheck = new Runnable() {
        @Override public void run() {
            long now = android.os.SystemClock.uptimeMillis();
            if (now >= passUntil) return;
            if (now - lastKeyAt > 3 * 60 * 1000L) { exitPass("Paramètres laissés sans toucher"); return; }
            h.postDelayed(this, 20000);
        }
    };

    private void exitPass(String why) {
        if (passUntil == 0) return;
        Log.i(Guard.TAG, "retour à Cinéma depuis les Paramètres : " + why);
        passUntil = 0;
        target = null;
        h.removeCallbacks(idleCheck);
        show(true);
        startRetry();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e == null || e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        String pkg = e.getPackageName() == null ? "" : e.getPackageName().toString();
        String cls = e.getClassName() == null ? "" : e.getClassName().toString();
        if (prefs().amazonAllowed()) { hide(); return; }

        if (pkg.equals(getPackageName())) {
            if (cls.endsWith("Activity")) passUntil = 0;     // retour dans Cinéma : fin du passage
            if (cls.endsWith("MainActivity")) {             // retour sur l'accueil : on repose la couche
                cinemaUnder = true;
                if ("menu".equals(target)) return;          // menu d'une tuile ouvert dans l'activité
                target = null;
                h.removeCallbacks(retry);
                show(false);
            } else if (cls.endsWith("Activity")) {          // Personnaliser
                cinemaUnder = false;
                target = null;
                hide();
            }
            return;
        }
        if (pkg.equals(AMAZON_HOME)) {
            // pendant le passage, l'écran d'accueil Amazon lui-même (pas celui des Paramètres) = appui sur Menu
            // Les Paramètres Fire TV s'affichent DANS l'écran d'accueil Amazon (onglet Paramètres) :
            // dans les 5 s qui suivent leur ouverture, cet écran est donc les Paramètres, pas un appui sur Menu.
            boolean justOpened = android.os.SystemClock.uptimeMillis() - passOpenedAt < 5000;
            boolean realHome = !justOpened && passCls != null && !passCls.endsWith(cls) && cls.contains("HomeActivity");
            if (realHome) passUntil = 0;
            if (android.os.SystemClock.uptimeMillis() < passUntil) {
                Log.i(Guard.TAG, "Paramètres Amazon laissés ouverts : " + cls);
                hide();
                return;
            }
            for (String k : LET_THROUGH) if (cls.contains(k)) return;
            long now = android.os.SystemClock.uptimeMillis();
            // Fire OS envoie souvent 2 signaux pour UN appui : on ne compte qu'un appui par seconde,
            // et le mode « fond seul » seulement si l'accueil Cinéma était déjà affiché avant l'appui.
            boolean sameTap = now - lastHomeAt < 1200;
            boolean wasHome = shown && target == null && now - shownAt > 1000;
            Log.i(Guard.TAG, "accueil Amazon ouvert dessous : " + cls + (sameTap ? " (même appui)" : ""));
            lastHomeAt = now;
            if (sameTap) { if (!shown) show(true); }
            else if (wasHome) home.setAmbient(!home.ambient, true);           // Menu sur l'accueil : fond seul
            else show(true);                                                  // Menu depuis une appli : tuiles
            cinemaUnder = false;
            target = null;
            startRetry();
            return;
        }
        if (pkg.equals("com.android.systemui") || pkg.equals("android") || pkg.isEmpty()) return;
        if (cls.startsWith("android.widget") || cls.startsWith("android.app.Dialog")) return;
        boolean amazonPanel = pkg.startsWith("com.amazon.");   // Alexa, notifications… : on reste
        if (shown && (target != null || !amazonPanel)) {
            Log.i(Guard.TAG, "appli au premier plan : " + pkg);
            cinemaUnder = false;
            target = null;
            h.removeCallbacks(retry);
            hide();
        }
    }

    private Prefs prefs() { return new Prefs(this); } // relu : modifié par l'autre processus

    // ---------- l'activité Cinéma revient sous la couche (sinon l'accueil Amazon resterait dessous) ----------

    private void startRetry() {
        h.removeCallbacks(retry);
        attempt = 0;
        h.post(retry);
    }

    private final Runnable retry = new Runnable() {
        @Override public void run() {
            if (target != null || cinemaUnder) return;
            Intent i = new Intent(HomeGuardService.this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(MainActivity.EXTRA_GUARD, true)
                    .putExtra(MainActivity.EXTRA_AMBIENT, home != null && home.ambient);
            try { startActivity(i); } catch (Throwable t) { Log.w(Guard.TAG, "lancement refusé", t); }
            attempt++;
            if (attempt < RETRY.length) h.postDelayed(this, RETRY[attempt] - RETRY[attempt - 1]);
        }
    };

    // ---------- la couche ----------

    /** fromApp : on arrive d'une appli, donc on montre les tuiles (pas le mode fond seul). */
    private void show(boolean fromApp) {
        h.removeCallbacks(giveUp);
        try {
            Prefs p = prefs();
            if (repo == null) repo = new AppRepo(this);
            if (home == null) {
                home = new HomeScreen(this, p, repo, this);
                home.allowMusic = true;
            }
            if (home.built != p.version() || repo.dirty) home.rebuild();
            if (fromApp) home.setAmbient(false, false);
            if (!shown) {
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_FULLSCREEN,
                        PixelFormat.OPAQUE);
                lp.windowAnimations = 0;
                ((WindowManager) getSystemService(WINDOW_SERVICE)).addView(home, lp);
                shown = true;
                shownAt = android.os.SystemClock.uptimeMillis();
                Log.i(Guard.TAG, "accueil Cinéma posé au-dessus");
                if (afterMenu) { Tile t = home.findTile(p.lastFocus()); if (t != null) t.requestFocus(); }
                else home.focusTop();   // retour sur l'accueil : toujours en haut, sur les Favoris
                afterMenu = false;
            }
            home.resume();
        } catch (Throwable t) {
            Log.w(Guard.TAG, "couche impossible", t);
            shown = false;
        }
    }

    private void hide() {
        h.removeCallbacks(giveUp);
        if (!shown || home == null) return;
        shown = false;
        try {
            home.pause();
            ((WindowManager) getSystemService(WINDOW_SERVICE)).removeView(home);
        } catch (Throwable ignored) { }
    }

    // ---------- tuiles de la couche ----------

    @Override public void launch(Tile t) {
        if (HomeScreen.ACTION_RANDOM.equals(t.app.intent.getAction())) {
            Prefs p = prefs();
            p.setTheme(Themes.random(this, p.theme()));
            home.rebuild();
            home.resume();
            return;
        }
        if (HomeScreen.ACTION_WEB_ADD.equals(t.app.intent.getAction())) { menu(t); return; } // saisie dans l'activité
        if (HomeScreen.ACTION_SYS.equals(t.app.intent.getAction())) {
            String what = t.app.intent.getStringExtra("what");
            openPass(null);
            target = t.app.pkg;
            h.removeCallbacks(retry);
            String opened = SysIntents.open(this, what);
            if (opened == null) {
                target = null;
                passUntil = 0;
                home.showHint("Impossible", "Paramètres indisponibles");
                return;
            }
            passCls = opened;
            home.showHint(t.app.label);
            long wait = Math.max(0, lastHomeAt + 5200 - android.os.SystemClock.uptimeMillis());
            h.postDelayed(giveUp, wait + 450);
            return;
        }
        target = t.app.pkg;
        h.removeCallbacks(retry);
        home.showHint(t.app.label);
        try { startActivity(t.app.intent); }
        catch (Throwable e) { Log.w(Guard.TAG, "ouverture refusée", e); target = null; return; }
        // L'appli s'affiche dès que Fire OS l'autorise : tout de suite, ou à la fin du blocage
        // de ~5 s qui suit un appui sur Accueil. On retire alors la couche sans attendre de signal.
        long wait = Math.max(0, lastHomeAt + 5200 - android.os.SystemClock.uptimeMillis());
        h.postDelayed(giveUp, wait + 450);
    }

    /** Appui long : le menu (déplacer, masquer…) s'ouvre dans l'activité, puis la couche revient. */
    @Override public void menu(Tile t) {
        if (t.app.system && !t.app.pkg.startsWith("web:")) return;
        target = "menu";
        hide();
        try {
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    .putExtra(MainActivity.EXTRA_GUARD, true)
                    .putExtra(MainActivity.EXTRA_MENU, t.key()));
        } catch (Throwable ignored) { }
    }

    private String resolveCls(Intent i) {
        try {
            android.content.pm.ResolveInfo ri = getPackageManager().resolveActivity(i, 0);
            return ri == null ? null : ri.activityInfo.packageName + "/" + ri.activityInfo.name;
        } catch (Throwable t) { return null; }
    }

    /** Laisse les Paramètres (même s'ils sont dans l'appli Amazon) pendant 10 min ou jusqu'au retour dans Cinéma. */
    private void openPass(String cls) {
        passCls = cls;
        passUntil = android.os.SystemClock.uptimeMillis() + 10 * 60 * 1000L;
        passOpenedAt = android.os.SystemClock.uptimeMillis();
        lastKeyAt = passOpenedAt;
        h.removeCallbacks(idleCheck);
        h.postDelayed(idleCheck, 20000);
        if (cls == null) android.widget.Toast.makeText(this,
                "Pour revenir à Cinéma : maintiens Retour, ou appuie 3 fois", android.widget.Toast.LENGTH_LONG).show();
        h.removeCallbacks(retry);
        Log.i(Guard.TAG, "ouverture des Paramètres : " + cls);
    }

    @Override public void onInterrupt() { }

    @Override public boolean onUnbind(Intent i) {
        Guard.serviceAlive = false;
        hide();
        return super.onUnbind(i);
    }

    @Override public void onDestroy() {
        Guard.serviceAlive = false;
        hide();
        if (home != null) home.release();
        try { unregisterReceiver(receiver); } catch (Throwable ignored) { }
        super.onDestroy();
    }
}
