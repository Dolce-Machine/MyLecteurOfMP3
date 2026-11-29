package com.example.mylecteurofmp3;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.View;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.Locale;
import androidx.annotation.NonNull;
import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SearchView;
import androidx.cardview.widget.CardView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import android.app.PendingIntent;
import android.app.RecoverableSecurityException;
import android.content.IntentSender;
import android.content.ContentUris;
import android.net.Uri;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.IntentSenderRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import java.util.Collections;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.List;
import java.util.Set;

public class MainActivity extends AppCompatActivity {

    private static final int PERMISSION_REQUEST_CODE = 1;
    private static final String PREFS_NAME = "MyLecteurMP3Prefs";
    private static final String KEY_FAVORIS = "musiques_favorites";
    private static final String KEY_PLAYLISTS = "playlists_json";

    private static final int ONGLET_BIBLIOTHEQUE = 0;
    private static final int ONGLET_PLAYLISTS = 1;
    private static final int ONGLET_LIKED = 2;

    // --- Connexion au MusicService ---
    private MusicService musicService;
    private boolean isBound = false;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName className, IBinder service) {
            MusicService.MusicBinder binder = (MusicService.MusicBinder) service;
            musicService = binder.getService();
            isBound = true;
            synchroniserUI();
        }

        @Override
        public void onServiceDisconnected(ComponentName arg0) {
            isBound = false;
        }
    };

    public static class Musique {
        public String titre;
        public String cheminFichier;
        public Uri uri;

        public Musique(String titre, String cheminFichier, Uri uri) {
            this.titre = titre;
            this.cheminFichier = cheminFichier;
            this.uri = uri;
        }

        @Override
        public String toString() {
            return titre;
        }
    }

    private Set<String> favorisPaths = new HashSet<>();
    private int ongletActuel = ONGLET_BIBLIOTHEQUE;

    // --- Playlists : nom -> chemins des musiques (ordre d'ajout conservé) ---
    private final LinkedHashMap<String, List<String>> playlists = new LinkedHashMap<>();
    private String playlistOuverte = null; // null = on affiche la liste des playlists
    private final List<String> nomsPlaylistsAffiches = new ArrayList<>();
    private final List<String> libellesPlaylistsAffiches = new ArrayList<>();
    private ArrayAdapter<String> adapterPlaylists;
    private ListView listView;
    private TextView txtPlaylistOuverte;
    private OnBackPressedCallback retourPlaylistCallback;
    private String rechercheActuelle = "";

    private CardView btnLikeCard;
    private ImageButton btnPlayPause; private ImageButton btnShuffle;
    private ArrayAdapter<Musique> adapter;
    private List<Musique> toutesLesMusiques;
    private List<Musique> musiquesFiltrees;

    private TextView tabBibliotheque, tabPlaylists, tabLiked;
    private TextView txtTitreActuel; private TextView txtTempsEcoule, txtDureeTotale;
    private SeekBar seekBar;
    private boolean isUserSeeking = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable updateProgressRunnable = new Runnable() {
        @Override
        public void run() {
            if (isBound && musicService != null) {
                if (!isUserSeeking && seekBar != null) {
                    int duree = musicService.getDuration();
                    int position = musicService.getCurrentPosition();
                    if (duree > 0) {
                        seekBar.setMax(duree);
                        seekBar.setProgress(position);
                        if (txtTempsEcoule != null) txtTempsEcoule.setText(formaterTemps(position));
                        if (txtDureeTotale != null) txtDureeTotale.setText(formaterTemps(duree));
                    }
                }
                synchroniserUI();
            }
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        // Edge-to-edge (Android 15+) : on décale le contenu pour qu'il ne passe pas
        // sous la barre d'état ni sous la barre de navigation du système
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.rootLayout), (v, insets) -> {
            Insets barres = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(barres.left, barres.top, barres.right, barres.bottom);
            return insets;
        });

        toutesLesMusiques = new ArrayList<>();
        musiquesFiltrees = new ArrayList<>();

        // 1. Charger les favoris et les playlists sauvegardés dès le démarrage
        chargerFavoris();
        chargerPlaylists();

        // Bouton retour : dans une playlist ouverte, on revient à la liste des playlists
        retourPlaylistCallback = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                fermerPlaylist();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, retourPlaylistCallback);
        txtPlaylistOuverte = findViewById(R.id.txtPlaylistOuverte);
        txtPlaylistOuverte.setOnClickListener(v -> fermerPlaylist());

        ImageButton btnAddPlaylist = findViewById(R.id.btnAddPlaylist);
        btnAddPlaylist.setOnClickListener(v -> afficherDialogAjoutPlaylist());

        ImageView imgProfile = findViewById(R.id.imgProfile);
        imgProfile.setOnClickListener(v ->
                Toast.makeText(this, "Changer de photo de profil (Bientôt disponible)", Toast.LENGTH_SHORT).show()
        );
        btnShuffle = findViewById(R.id.btnShuffle);

        btnShuffle.setOnClickListener(v -> {
            if (isBound && musicService != null) {
                musicService.toggleShuffle();
                synchroniserUI();
            }
        });
        ImageButton btnDelete = findViewById(R.id.btnDelete);
        btnDelete.setOnClickListener(v -> {
            if (isBound && musicService != null && musicService.getMusiqueActuelle() != null) {
                demanderSuppression(musicService.getMusiqueActuelle());
            } else {
                Toast.makeText(this, "Aucune musique en cours", Toast.LENGTH_SHORT).show();
            }
        });
        // 2. Onglets
        tabBibliotheque = findViewById(R.id.tabBibliotheque);
        tabPlaylists = findViewById(R.id.tabPlaylists);
        tabLiked = findViewById(R.id.tabLiked);

        tabBibliotheque.setOnClickListener(v -> {
            activerOnglet(tabBibliotheque);
            ongletActuel = ONGLET_BIBLIOTHEQUE;
            appliquerFiltres();
        });

        tabPlaylists.setOnClickListener(v -> {
            activerOnglet(tabPlaylists);
            ongletActuel = ONGLET_PLAYLISTS;
            playlistOuverte = null;
            appliquerFiltres();
            if (playlists.isEmpty()) {
                Toast.makeText(this, "Aucune playlist : utilise le bouton + pour en créer une", Toast.LENGTH_SHORT).show();
            }
        });

        tabLiked.setOnClickListener(v -> {
            activerOnglet(tabLiked);
            ongletActuel = ONGLET_LIKED;
            appliquerFiltres();
        });

        activerOnglet(tabBibliotheque);

        // 3. Liste des musiques
        listView = findViewById(R.id.listViewMusics);
        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, musiquesFiltrees);
        adapterPlaylists = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, libellesPlaylistsAffiches);
        listView.setAdapter(adapter);

        // Appui long : supprimer une playlist, retirer une musique de la playlist ouverte,
        // ou (Bibliothèque / Liked) ajouter la musique à une playlist sans la lancer
        listView.setOnItemLongClickListener((parent, view, position, id) -> {
            if (listView.getAdapter() == adapterPlaylists) {
                confirmerSuppressionPlaylist(nomsPlaylistsAffiches.get(position));
            } else if (ongletActuel == ONGLET_PLAYLISTS && playlistOuverte != null) {
                confirmerRetraitDePlaylist(playlistOuverte, musiquesFiltrees.get(position));
            } else {
                afficherDialogAjoutPlaylist(musiquesFiltrees.get(position));
            }
            return true;
        });

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (listView.getAdapter() == adapterPlaylists) {
                playlistOuverte = nomsPlaylistsAffiches.get(position);
                appliquerFiltres();
                return;
            }
            if (isBound && musicService != null) {
                musicService.jouerPlaylist(musiquesFiltrees, position);
                synchroniserUI();
            }
        });

        // 4. Barre de recherche
        SearchView searchView = findViewById(R.id.searchBar);
        searchView.setOnQueryTextListener(new SearchView.OnQueryTextListener() {
            @Override
            public boolean onQueryTextSubmit(String query) { return false; }

            @Override
            public boolean onQueryTextChange(String newText) {
                rechercheActuelle = newText != null ? newText : "";
                appliquerFiltres();
                return true;
            }
        });

        // 5. Titre en cours, SeekBar et contrôles de lecture
        txtTitreActuel = findViewById(R.id.txtTitreActuel);
        seekBar = findViewById(R.id.seekBar);
        txtTempsEcoule = findViewById(R.id.txtTempsEcoule);
        txtDureeTotale = findViewById(R.id.txtDureeTotale);
        btnPlayPause = findViewById(R.id.btnPlayPause);
        ImageButton btnPrev = findViewById(R.id.btnPrev);
        ImageButton btnNext = findViewById(R.id.btnNext);
        btnLikeCard = findViewById(R.id.btnLikeCard);

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {

            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser && txtTempsEcoule != null) {
                    txtTempsEcoule.setText(formaterTemps(progress));
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                isUserSeeking = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                isUserSeeking = false;
                if (isBound && musicService != null) {
                    musicService.seekTo(seekBar.getProgress());
                }
            }
        });

        btnPlayPause.setOnClickListener(v -> {
            if (isBound && musicService != null) {
                if (musicService.isPlaying()) {
                    musicService.pause();
                } else {
                    if (musicService.getMusiqueActuelle() == null && !musiquesFiltrees.isEmpty()) {
                        musicService.jouerPlaylist(musiquesFiltrees, 0);
                    } else {
                        musicService.resume();
                    }
                }
                synchroniserUI();
            }
        });

        btnPrev.setOnClickListener(v -> {
            if (isBound && musicService != null) {
                musicService.precedent();
                synchroniserUI();
            }
        });

        btnNext.setOnClickListener(v -> {
            if (isBound && musicService != null) {
                musicService.suivant();
                synchroniserUI();
            }
        });

        // 6. Bouton Favoris connecté aux SharedPreferences
        btnLikeCard.setOnClickListener(v -> {
            if (isBound && musicService != null && musicService.getMusiqueActuelle() != null) {
                String cheminActuel = musicService.getMusiqueActuelle().cheminFichier;
                if (favorisPaths.contains(cheminActuel)) {
                    favorisPaths.remove(cheminActuel);
                } else {
                    favorisPaths.add(cheminActuel);
                }
                sauvegarderFavoris();
                mettreAJourCouleurLike();

                if (ongletActuel == ONGLET_LIKED) {
                    appliquerFiltres();
                }
            } else {
                Toast.makeText(this, "Lance une musique d'abord", Toast.LENGTH_SHORT).show();
            }
        });

        verifierPermissionsEtCharger();
    }

    @Override
    protected void onStart() {
        super.onStart();
        Intent intent = new Intent(this, MusicService.class);
        startService(intent);
        bindService(intent, connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        synchroniserUI();
        handler.post(updateProgressRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(updateProgressRunnable);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (isBound) {
            unbindService(connection);
            isBound = false;
        }
    }

    // --- Synchronisation UI (Play/Pause + Titre + Like) ---
    private void synchroniserUI() {
        if (isBound && musicService != null) {
            if (btnShuffle != null) {
                int couleurShuffle = musicService.isShuffle() ? 0xFF2196F3 : 0xFFFFFFFF;
                btnShuffle.setColorFilter(couleurShuffle);
            }

            btnPlayPause.setImageResource(
                    musicService.isPlaying() ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play
            );

            if (txtTitreActuel != null) {
                Musique actuelle = musicService.getMusiqueActuelle();
                txtTitreActuel.setText(actuelle != null ? actuelle.titre : "Aucune musique");
            }
        }
        mettreAJourCouleurLike();
    }

    private void activerOnglet(TextView ongletActif) {
        resetOnglet(tabBibliotheque);
        resetOnglet(tabPlaylists);
        resetOnglet(tabLiked);
        ongletActif.setTextColor(0xFFFFFFFF);
        ongletActif.setTypeface(null, android.graphics.Typeface.BOLD);
    }

    private void resetOnglet(TextView onglet) {
        onglet.setTextColor(0xFF888888);
        onglet.setTypeface(null, android.graphics.Typeface.NORMAL);
    }

    private void chargerMusiquesDuTelephone() {
        toutesLesMusiques.clear();
        String[] projection = {
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.TITLE,
                MediaStore.Audio.Media.DATA
        };
        String selection = MediaStore.Audio.Media.IS_MUSIC + " != 0";
        String ordreTri = MediaStore.Audio.Media.DATE_ADDED + " DESC";

        Cursor cursor = getContentResolver().query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection, selection, null, ordreTri
        );

        if (cursor != null) {
            int indexId = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID);
            int indexTitre = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE);
            int indexChemin = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA);

            while (cursor.moveToNext()) {
                long id = cursor.getLong(indexId);
                Uri contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id);
                toutesLesMusiques.add(new Musique(cursor.getString(indexTitre), cursor.getString(indexChemin), contentUri));
            }
            cursor.close();
        }

        appliquerFiltres();
    }
    private Musique musiqueASupprimer = null;

    private final ActivityResultLauncher<IntentSenderRequest> deleteLauncher =
            registerForActivityResult(new ActivityResultContracts.StartIntentSenderForResult(), result -> {
                Musique musique = musiqueASupprimer;
                musiqueASupprimer = null;
                if (result.getResultCode() != RESULT_OK || musique == null) {
                    Toast.makeText(this, "Suppression annulée", Toast.LENGTH_SHORT).show();
                    return;
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    // createDeleteRequest : le système a déjà supprimé le fichier
                    onSuppressionReussie(musique);
                } else {
                    // Android 10 : l'utilisateur a accordé l'accès, il faut relancer la suppression
                    supprimerDirectement(musique, false);
                }
            });

    private void demanderSuppression(Musique musique) {
        if (musique == null || musique.uri == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            musiqueASupprimer = musique;
            PendingIntent pendingIntent = MediaStore.createDeleteRequest(
                    getContentResolver(),
                    Collections.singletonList(musique.uri)
            );
            IntentSenderRequest request = new IntentSenderRequest.Builder(pendingIntent.getIntentSender()).build();
            deleteLauncher.launch(request);
        } else {
            supprimerDirectement(musique, true);
        }
    }

    /**
     * Suppression via ContentResolver (Android 10 et moins).
     * Sur Android 10, un fichier non créé par l'app lève une RecoverableSecurityException :
     * on demande alors l'autorisation à l'utilisateur, une seule fois.
     */
    private void supprimerDirectement(Musique musique, boolean demanderAutorisationSiRefus) {
        try {
            int deleted = getContentResolver().delete(musique.uri, null, null);
            if (deleted > 0) {
                onSuppressionReussie(musique);
            } else {
                Toast.makeText(this, "Impossible de supprimer ce fichier", Toast.LENGTH_SHORT).show();
            }
        } catch (SecurityException e) {
            if (demanderAutorisationSiRefus
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    && e instanceof RecoverableSecurityException) {
                IntentSender sender = ((RecoverableSecurityException) e)
                        .getUserAction().getActionIntent().getIntentSender();
                musiqueASupprimer = musique;
                deleteLauncher.launch(new IntentSenderRequest.Builder(sender).build());
            } else {
                Toast.makeText(this, "Suppression non autorisée", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void onSuppressionReussie(Musique musique) {
        favorisPaths.remove(musique.cheminFichier);
        sauvegarderFavoris();
        for (List<String> chemins : playlists.values()) {
            chemins.remove(musique.cheminFichier);
        }
        sauvegarderPlaylists();
        if (isBound && musicService != null) {
            musicService.retirerMusique(musique.uri);
        }
        Toast.makeText(this, "Musique supprimée définitivement", Toast.LENGTH_SHORT).show();
        chargerMusiquesDuTelephone();
        synchroniserUI();
    }

    // --- Permissions Audio + Notifications (Pixel 8 / Android 13+) ---
    private void verifierPermissionsEtCharger() {
        List<String> permissionsADemander = new ArrayList<>();

        String permAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;

        if (ContextCompat.checkSelfPermission(this, permAudio) != PackageManager.PERMISSION_GRANTED) {
            permissionsADemander.add(permAudio);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissionsADemander.add(Manifest.permission.POST_NOTIFICATIONS);
            }
        }

        if (permissionsADemander.isEmpty()) {
            chargerMusiquesDuTelephone();
        } else {
            ActivityCompat.requestPermissions(this, permissionsADemander.toArray(new String[0]), PERMISSION_REQUEST_CODE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST_CODE) {
            String permAudio = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? Manifest.permission.READ_MEDIA_AUDIO
                    : Manifest.permission.READ_EXTERNAL_STORAGE;

            if (ContextCompat.checkSelfPermission(this, permAudio) == PackageManager.PERMISSION_GRANTED) {
                chargerMusiquesDuTelephone();
            }
        }
    }

    // --- Filtrage combiné : Onglet (Tous / Playlists / Favoris) + Recherche ---
    private void appliquerFiltres() {
        String requeteNettoyee = nettoyerTexte(rechercheActuelle);

        if (ongletActuel == ONGLET_PLAYLISTS && playlistOuverte == null) {
            // Liste des playlists (noms saisis par l'utilisateur)
            nomsPlaylistsAffiches.clear();
            libellesPlaylistsAffiches.clear();
            for (Map.Entry<String, List<String>> entree : playlists.entrySet()) {
                String nom = entree.getKey();
                if (requeteNettoyee.isEmpty() || nettoyerTexte(nom).contains(requeteNettoyee)) {
                    int nb = entree.getValue().size();
                    nomsPlaylistsAffiches.add(nom);
                    libellesPlaylistsAffiches.add(nom + "   (" + nb + (nb > 1 ? " titres)" : " titre)"));
                }
            }
            if (listView.getAdapter() != adapterPlaylists) listView.setAdapter(adapterPlaylists);
            adapterPlaylists.notifyDataSetChanged();
        } else {
            musiquesFiltrees.clear();

            if (ongletActuel == ONGLET_PLAYLISTS) {
                // Musiques de la playlist ouverte, dans l'ordre d'ajout
                Map<String, Musique> parChemin = new HashMap<>();
                for (Musique musique : toutesLesMusiques) parChemin.put(musique.cheminFichier, musique);
                List<String> chemins = playlists.get(playlistOuverte);
                if (chemins != null) {
                    for (String chemin : chemins) {
                        Musique musique = parChemin.get(chemin);
                        if (musique != null && (requeteNettoyee.isEmpty()
                                || nettoyerTexte(musique.titre).contains(requeteNettoyee))) {
                            musiquesFiltrees.add(musique);
                        }
                    }
                }
            } else {
                boolean modeFavoris = ongletActuel == ONGLET_LIKED;
                for (Musique musique : toutesLesMusiques) {
                    boolean matchFavori = !modeFavoris || favorisPaths.contains(musique.cheminFichier);
                    boolean matchRecherche = requeteNettoyee.isEmpty() || nettoyerTexte(musique.titre).contains(requeteNettoyee);

                    if (matchFavori && matchRecherche) {
                        musiquesFiltrees.add(musique);
                    }
                }
            }

            // La playlist du service n'est volontairement pas modifiée ici :
            // filtrer l'affichage ne doit pas changer le morceau en cours.
            if (listView.getAdapter() != adapter) listView.setAdapter(adapter);
            adapter.notifyDataSetChanged();
        }

        boolean dansUnePlaylist = ongletActuel == ONGLET_PLAYLISTS && playlistOuverte != null;
        txtPlaylistOuverte.setVisibility(dansUnePlaylist ? View.VISIBLE : View.GONE);
        if (dansUnePlaylist) txtPlaylistOuverte.setText("‹  " + playlistOuverte);
        retourPlaylistCallback.setEnabled(dansUnePlaylist);
    }

    private void fermerPlaylist() {
        playlistOuverte = null;
        appliquerFiltres();
    }

    // --- Playlists : fenêtre d'ajout (bouton +) ---
    private void afficherDialogAjoutPlaylist() {
        if (!isBound || musicService == null || musicService.getMusiqueActuelle() == null) {
            Toast.makeText(this, "Lance une musique d'abord", Toast.LENGTH_SHORT).show();
            return;
        }
        afficherDialogAjoutPlaylist(musicService.getMusiqueActuelle());
    }

    private void afficherDialogAjoutPlaylist(Musique musique) {
        if (playlists.isEmpty()) {
            afficherDialogNouvellePlaylist(musique);
            return;
        }

        List<String> noms = new ArrayList<>(playlists.keySet());
        String[] options = new String[noms.size() + 1];
        options[0] = "+ Créer une nouvelle playlist";
        for (int i = 0; i < noms.size(); i++) options[i + 1] = noms.get(i);

        new AlertDialog.Builder(this)
                .setTitle("Ajouter « " + musique.titre + " » à…")
                .setItems(options, (dialog, which) -> {
                    if (which == 0) {
                        afficherDialogNouvellePlaylist(musique);
                    } else {
                        ajouterAPlaylist(noms.get(which - 1), musique);
                    }
                })
                .setNegativeButton("Annuler", null)
                .show();
    }

    private void afficherDialogNouvellePlaylist(Musique musique) {
        EditText input = new EditText(this);
        input.setHint("Nom de la playlist");
        input.setSingleLine(true);

        FrameLayout conteneur = new FrameLayout(this);
        int marge = (int) (20 * getResources().getDisplayMetrics().density);
        conteneur.setPadding(marge, marge / 2, marge, 0);
        conteneur.addView(input);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Nouvelle playlist")
                .setView(conteneur)
                .setPositiveButton("Créer", null) // listener posé après show() pour valider sans fermer
                .setNegativeButton("Annuler", null)
                .create();

        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String nom = input.getText().toString().trim();
            if (nom.isEmpty()) {
                input.setError("Entre un nom");
                return;
            }
            ajouterAPlaylist(nom, musique);
            dialog.dismiss();
        }));
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dialog.show();
        input.requestFocus();
    }

    private void ajouterAPlaylist(String nom, Musique musique) {
        List<String> chemins = playlists.get(nom);
        if (chemins == null) {
            chemins = new ArrayList<>();
            playlists.put(nom, chemins);
        }
        if (chemins.contains(musique.cheminFichier)) {
            Toast.makeText(this, "Déjà dans « " + nom + " »", Toast.LENGTH_SHORT).show();
            return;
        }
        chemins.add(musique.cheminFichier);
        sauvegarderPlaylists();
        Toast.makeText(this, "Ajoutée à « " + nom + " »", Toast.LENGTH_SHORT).show();
        if (ongletActuel == ONGLET_PLAYLISTS) appliquerFiltres();
    }

    private void confirmerSuppressionPlaylist(String nom) {
        new AlertDialog.Builder(this)
                .setTitle("Supprimer la playlist « " + nom + " » ?")
                .setMessage("Les musiques restent sur le téléphone.")
                .setPositiveButton("Supprimer", (d, w) -> {
                    playlists.remove(nom);
                    if (nom.equals(playlistOuverte)) playlistOuverte = null;
                    sauvegarderPlaylists();
                    appliquerFiltres();
                })
                .setNegativeButton("Annuler", null)
                .show();
    }

    private void confirmerRetraitDePlaylist(String nom, Musique musique) {
        new AlertDialog.Builder(this)
                .setTitle("Retirer « " + musique.titre + " » de « " + nom + " » ?")
                .setPositiveButton("Retirer", (d, w) -> {
                    List<String> chemins = playlists.get(nom);
                    if (chemins != null) chemins.remove(musique.cheminFichier);
                    sauvegarderPlaylists();
                    appliquerFiltres();
                })
                .setNegativeButton("Annuler", null)
                .show();
    }

    private void chargerPlaylists() {
        playlists.clear();
        String json = getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(KEY_PLAYLISTS, "[]");
        try {
            JSONArray tableau = new JSONArray(json);
            for (int i = 0; i < tableau.length(); i++) {
                JSONObject objet = tableau.getJSONObject(i);
                JSONArray musiques = objet.getJSONArray("musiques");
                List<String> chemins = new ArrayList<>();
                for (int j = 0; j < musiques.length(); j++) chemins.add(musiques.getString(j));
                playlists.put(objet.getString("nom"), chemins);
            }
        } catch (JSONException e) {
            playlists.clear();
        }
    }

    private void sauvegarderPlaylists() {
        JSONArray tableau = new JSONArray();
        for (Map.Entry<String, List<String>> entree : playlists.entrySet()) {
            try {
                JSONObject objet = new JSONObject();
                objet.put("nom", entree.getKey());
                objet.put("musiques", new JSONArray(entree.getValue()));
                tableau.put(objet);
            } catch (JSONException ignored) {
            }
        }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
                .putString(KEY_PLAYLISTS, tableau.toString()).apply();
    }

    private void chargerFavoris() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        Set<String> saved = prefs.getStringSet(KEY_FAVORIS, new HashSet<>());
        favorisPaths = new HashSet<>(saved);
    }

    private void sauvegarderFavoris() {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        prefs.edit().putStringSet(KEY_FAVORIS, new HashSet<>(favorisPaths)).apply();
    }

    // Filtre noir et blanc + assombri pour le logo quand la musique n'est pas en favori
    private static final android.graphics.ColorMatrixColorFilter FILTRE_GRISE;
    static {
        android.graphics.ColorMatrix matrice = new android.graphics.ColorMatrix();
        matrice.setSaturation(0f);
        android.graphics.ColorMatrix assombrir = new android.graphics.ColorMatrix();
        assombrir.setScale(0.6f, 0.6f, 0.6f, 1f);
        matrice.postConcat(assombrir);
        FILTRE_GRISE = new android.graphics.ColorMatrixColorFilter(matrice);
    }

    private void mettreAJourCouleurLike() {
        if (btnLikeCard == null) return;
        ImageView iconLike = btnLikeCard.findViewById(R.id.iconLike);
        if (iconLike == null) return;

        boolean estFavori = isBound && musicService != null && musicService.getMusiqueActuelle() != null
                && favorisPaths.contains(musicService.getMusiqueActuelle().cheminFichier);

        // Favori : couleurs d'origine ; sinon : grisé
        iconLike.setColorFilter(estFavori ? null : FILTRE_GRISE);
    }
    private String formaterTemps(int millisecondes) {
        int totalSecondes = millisecondes / 1000;
        int minutes = totalSecondes / 60;
        int secondes = totalSecondes % 60;
        return String.format(Locale.getDefault(), "%02d:%02d", minutes, secondes);
    }
    private String nettoyerTexte(String texte) {
        if (texte == null) return "";
        return texte.toLowerCase().replaceAll("[^a-z0-9\\p{L}]", "");
    }
}