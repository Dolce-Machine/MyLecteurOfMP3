package com.example.mylecteurofmp3;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Compteur d'écoutes par musique (clé = chemin du fichier), stocké en JSON
 * dans les SharedPreferences de l'app. Partagé entre MusicService (écriture)
 * et MainActivity (lecture pour l'onglet "Tip Top").
 */
public final class StatsEcoute {

    private static final String PREFS_NAME = "MyLecteurMP3Prefs";
    private static final String KEY_COMPTEURS = "compteurs_ecoute";

    private StatsEcoute() {
    }

    public static synchronized void incrementer(Context context, String chemin) {
        if (chemin == null) return;
        Map<String, Integer> compteurs = lire(context);
        Integer actuel = compteurs.get(chemin);
        compteurs.put(chemin, actuel == null ? 1 : actuel + 1);
        ecrire(context, compteurs);
    }

    public static synchronized void retirer(Context context, String chemin) {
        Map<String, Integer> compteurs = lire(context);
        if (compteurs.remove(chemin) != null) ecrire(context, compteurs);
    }

    public static synchronized Map<String, Integer> lire(Context context) {
        Map<String, Integer> compteurs = new HashMap<>();
        String json = prefs(context).getString(KEY_COMPTEURS, "{}");
        try {
            JSONObject objet = new JSONObject(json);
            Iterator<String> cles = objet.keys();
            while (cles.hasNext()) {
                String cle = cles.next();
                compteurs.put(cle, objet.getInt(cle));
            }
        } catch (JSONException e) {
            compteurs.clear();
        }
        return compteurs;
    }

    private static void ecrire(Context context, Map<String, Integer> compteurs) {
        JSONObject objet = new JSONObject();
        try {
            for (Map.Entry<String, Integer> entree : compteurs.entrySet()) {
                objet.put(entree.getKey(), (int) entree.getValue());
            }
        } catch (JSONException ignored) {
        }
        prefs(context).edit().putString(KEY_COMPTEURS, objet.toString()).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }
}
