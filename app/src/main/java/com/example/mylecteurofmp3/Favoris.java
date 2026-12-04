package com.example.mylecteurofmp3;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/**
 * Favoris (clé = chemin du fichier), stockés dans les SharedPreferences de l'app.
 * Source unique partagée par MainActivity (bouton cœur de l'app) et MusicService
 * (bouton Favori du volet de notifications / de l'écran verrouillé).
 * Pour être prévenu d'un changement : écouter la clé {@link #KEY_FAVORIS}
 * avec un OnSharedPreferenceChangeListener sur {@link #prefs(Context)}.
 */
public final class Favoris {

    public static final String PREFS_NAME = "MyLecteurMP3Prefs";
    public static final String KEY_FAVORIS = "musiques_favorites";

    private Favoris() {
    }

    public static synchronized boolean estFavori(Context context, String chemin) {
        return chemin != null && lire(context).contains(chemin);
    }

    /** Ajoute ou retire le morceau des favoris. Renvoie le nouvel état (true = en favori). */
    public static synchronized boolean basculer(Context context, String chemin) {
        if (chemin == null) return false;
        Set<String> favoris = lire(context);
        boolean estMaintenantFavori;
        if (favoris.contains(chemin)) {
            favoris.remove(chemin);
            estMaintenantFavori = false;
        } else {
            favoris.add(chemin);
            estMaintenantFavori = true;
        }
        prefs(context).edit().putStringSet(KEY_FAVORIS, favoris).apply();
        return estMaintenantFavori;
    }

    /** Copie modifiable (le Set renvoyé par getStringSet ne doit jamais être modifié). */
    public static synchronized Set<String> lire(Context context) {
        return new HashSet<>(prefs(context).getStringSet(KEY_FAVORIS, new HashSet<>()));
    }

    public static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
