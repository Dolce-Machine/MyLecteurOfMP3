package com.example.mylecteurofmp3;

import android.app.PendingIntent;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;
import android.view.KeyEvent;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.MediaMetadata;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.session.CommandButton;
import androidx.media3.session.DefaultMediaNotificationProvider;
import androidx.media3.session.MediaSession;
import androidx.media3.session.MediaSessionService;
import androidx.media3.session.SessionCommand;
import androidx.media3.session.SessionCommands;
import androidx.media3.session.SessionResult;

import com.google.common.collect.ImmutableList;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Service de lecture basé sur Media3 :
 * - ExoPlayer gère le focus audio, le casque débranché et le wake lock ;
 * - la MediaSession publie le lecteur dans le volet de notifications et sur l'écran verrouillé ;
 * - MediaSessionService passe le service en foreground pendant la lecture et gère la notification ;
 * - le bouton Favori (logo Dayn.os) est une commande personnalisée de la session.
 *
 * L'activité se lie au service avec {@link #ACTION_BIND_LOCAL} pour récupérer le {@link MusicBinder}.
 */
public class MusicService extends MediaSessionService {

    private static final String TAG = "MusicService";

    /** Action utilisée par MainActivity pour obtenir le binder local (les autres binds vont à Media3). */
    public static final String ACTION_BIND_LOCAL = "com.example.mylecteurofmp3.BIND_LOCAL";

    /** Commande personnalisée « Ajouter / retirer des favoris ». */
    private static final String COMMANDE_FAVORI = "com.example.mylecteurofmp3.FAVORI";
    private static final SessionCommand SESSION_COMMANDE_FAVORI =
            new SessionCommand(COMMANDE_FAVORI, Bundle.EMPTY);

    // Dernière file de lecture, pour reprendre la lecture depuis le casque / la voiture
    // même si le service a été arrêté entre-temps.
    private static final String KEY_FILE_LECTURE = "file_lecture_json";

    private final IBinder binder = new MusicBinder();

    private ExoPlayer player;
    private MediaSession mediaSession;

    // Copie privée, parallèle aux MediaItems du player : la liste affichée par l'activité
    // peut changer (recherche, onglets) sans affecter la lecture en cours.
    private final List<MainActivity.Musique> playlist = new ArrayList<>();

    private boolean ecouteComptee = false; // l'écoute du morceau actuel a-t-elle déjà été comptée ?
    private int erreursConsecutives = 0;
    // Logo Dayn.os affiché comme pochette (large icon). On passe une URI (fichier dans le cache)
    // et non les octets : setArtworkData copie l'image dans CHAQUE MediaItem, ce qui saturait
    // la mémoire (OutOfMemoryError) avec une grosse bibliothèque.
    @Nullable private Uri logoPochette;

    public class MusicBinder extends Binder {
        public MusicService getService() {
            return MusicService.this;
        }
    }

    // Favori modifié depuis l'app -> on met à jour l'icône du bouton dans la notification
    private final SharedPreferences.OnSharedPreferenceChangeListener favorisListener = (prefs, cle) -> {
        if (Favoris.KEY_FAVORIS.equals(cle)) majBoutonFavori();
    };

    @Override
    public void onCreate() {
        super.onCreate();

        player = new ExoPlayer.Builder(this)
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(), /* handleAudioFocus= */ true) // pause pendant un appel, reprise après
                .setHandleAudioBecomingNoisy(true)                // casque débranché -> pause
                .setWakeMode(C.WAKE_MODE_LOCAL)                   // le CPU reste éveillé écran éteint
                .build();
        player.setRepeatMode(Player.REPEAT_MODE_ALL); // comme avant : après le dernier, on revient au premier
        player.addListener(new EcouteurPlayer());

        // Ouvre l'app quand on touche le lecteur dans le volet / l'écran verrouillé
        PendingIntent ouvrirApp = PendingIntent.getActivity(
                this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        mediaSession = new MediaSession.Builder(this, player)
                .setSessionActivity(ouvrirApp)
                .setCallback(new CallbackSession())
                .setMediaButtonPreferences(ImmutableList.of(creerBoutonFavori(false)))
                .build();

        // Petite icône de la barre d'état : tête Dayn.os monochrome
        DefaultMediaNotificationProvider notificationProvider =
                new DefaultMediaNotificationProvider.Builder(this)
                        .setChannelName(R.string.canal_lecture)
                        .build();
        notificationProvider.setSmallIcon(R.drawable.ic_stat_dayn);
        setMediaNotificationProvider(notificationProvider);

        // Indispensable : l'activité se lie via un binder local (pas via un MediaController),
        // donc Media3 n'ajouterait jamais la session tout seul -> aucune notification,
        // ni dans le volet ni sur l'écran verrouillé. On l'enregistre explicitement.
        addSession(mediaSession);

        logoPochette = copierLogoDansLeCache();
        Favoris.prefs(this).registerOnSharedPreferenceChangeListener(favorisListener);
    }

    @Nullable
    @Override
    public MediaSession onGetSession(@NonNull MediaSession.ControllerInfo controllerInfo) {
        return mediaSession;
    }

    @Nullable
    @Override
    public IBinder onBind(@Nullable Intent intent) {
        if (intent != null && ACTION_BIND_LOCAL.equals(intent.getAction())) {
            return binder;
        }
        return super.onBind(intent); // contrôleurs Media3 / système
    }

    @Override
    public void onTaskRemoved(@Nullable Intent rootIntent) {
        // App balayée depuis les récents : on arrête seulement si rien ne joue
        if (!player.getPlayWhenReady() || player.getMediaItemCount() == 0) {
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        Favoris.prefs(this).unregisterOnSharedPreferenceChangeListener(favorisListener);
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        if (player != null) {
            player.release();
            player = null;
        }
        super.onDestroy();
    }

    // --- MEDIA SESSION : bouton Favori ---

    private class CallbackSession implements MediaSession.Callback {

        @NonNull
        @Override
        public MediaSession.ConnectionResult onConnect(@NonNull MediaSession session,
                                                       @NonNull MediaSession.ControllerInfo controller) {
            // Autorise la commande Favori pour tous les contrôleurs (notification, écran verrouillé,
            // Bluetooth, Android Auto...) et leur envoie l'état actuel du bouton.
            SessionCommands commandes = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
                    .buildUpon()
                    .add(SESSION_COMMANDE_FAVORI)
                    .build();
            return new MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                    .setAvailableSessionCommands(commandes)
                    .setMediaButtonPreferences(ImmutableList.of(creerBoutonFavori(estFavoriActuel())))
                    .build();
        }

        @NonNull
        @Override
        public ListenableFuture<SessionResult> onCustomCommand(@NonNull MediaSession session,
                                                               @NonNull MediaSession.ControllerInfo controller,
                                                               @NonNull SessionCommand commande,
                                                               @NonNull Bundle args) {
            if (COMMANDE_FAVORI.equals(commande.customAction)) {
                MainActivity.Musique actuelle = getMusiqueActuelle();
                if (actuelle != null) {
                    // L'écriture déclenche favorisListener -> majBoutonFavori()
                    Favoris.basculer(MusicService.this, actuelle.cheminFichier);
                    majBoutonFavori(); // mise à jour immédiate de l'icône
                }
                return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_SUCCESS));
            }
            return Futures.immediateFuture(new SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED));
        }

        /**
         * Touches multimédia : casque Bluetooth, voiture (AVRCP), clavier, bouton filaire.
         * Suivant / Précédent sont traités ici explicitement, y compris les variantes
         * SKIP_FORWARD / SKIP_BACKWARD envoyées par certains autoradios et casques.
         * Lecture/Pause est laissé à Media3 (qui gère aussi le double appui = suivant
         * sur les casques à un seul bouton).
         */
        @Override
        public boolean onMediaButtonEvent(@NonNull MediaSession session,
                                          @NonNull MediaSession.ControllerInfo controller,
                                          @NonNull Intent intent) {
            KeyEvent touche = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, KeyEvent.class)
                    : intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
            if (touche == null) return false;
            Log.d(TAG, "Touche média " + KeyEvent.keyCodeToString(touche.getKeyCode())
                    + " action=" + touche.getAction() + " depuis " + controller.getPackageName());

            boolean versLeSuivant;
            switch (touche.getKeyCode()) {
                case KeyEvent.KEYCODE_MEDIA_NEXT:
                case KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD:
                    versLeSuivant = true;
                    break;
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                case KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD:
                    versLeSuivant = false;
                    break;
                default:
                    return false; // Lecture/Pause, Stop... : comportement Media3 par défaut
            }
            // On agit à l'appui (une seule fois) ; le relâchement est simplement consommé
            if (touche.getAction() == KeyEvent.ACTION_DOWN && touche.getRepeatCount() == 0) {
                if (player.getMediaItemCount() == 0) {
                    return false; // rien en mémoire : Media3 tentera une reprise de lecture
                }
                if (versLeSuivant) suivant(); else precedent();
            }
            return true;
        }

        /** Appui sur Lecture (casque, voiture, carte « reprendre » d'Android) alors que rien n'est chargé. */
        @NonNull
        @Override
        public ListenableFuture<MediaSession.MediaItemsWithStartPosition> onPlaybackResumption(
                @NonNull MediaSession session, @NonNull MediaSession.ControllerInfo controller) {
            MediaSession.MediaItemsWithStartPosition reprise = restaurerFileLecture();
            if (reprise == null) {
                return Futures.immediateFailedFuture(new UnsupportedOperationException("Aucune lecture à reprendre"));
            }
            return Futures.immediateFuture(reprise);
        }
    }

    /**
     * Bouton Favori : logo plein = en favori, logo en contour = pas en favori.
     * SLOT_OVERFLOW = emplacement « action personnalisée », à droite de Précédent / Lecture / Suivant.
     */
    private CommandButton creerBoutonFavori(boolean estFavori) {
        return new CommandButton.Builder(estFavori
                        ? CommandButton.ICON_HEART_FILLED
                        : CommandButton.ICON_HEART_UNFILLED)
                .setCustomIconResId(estFavori
                        ? R.drawable.ic_dayn_favori_plein
                        : R.drawable.ic_dayn_favori_contour)
                .setDisplayName(getString(estFavori ? R.string.retirer_favoris : R.string.ajouter_favoris))
                .setSessionCommand(SESSION_COMMANDE_FAVORI)
                .setSlots(CommandButton.SLOT_OVERFLOW)
                .build();
    }

    private boolean estFavoriActuel() {
        MainActivity.Musique actuelle = getMusiqueActuelle();
        return actuelle != null && Favoris.estFavori(this, actuelle.cheminFichier);
    }

    /** Republie le bouton Favori : la notification et l'écran verrouillé se mettent à jour. */
    private void majBoutonFavori() {
        if (mediaSession == null) return;
        mediaSession.setMediaButtonPreferences(ImmutableList.of(creerBoutonFavori(estFavoriActuel())));
    }

    // --- ÉCOUTE DU PLAYER ---

    private class EcouteurPlayer implements Player.Listener {

        @Override
        public void onMediaItemTransition(@Nullable MediaItem mediaItem, int raison) {
            ecouteComptee = false; // nouveau morceau (ou même morceau relancé par la répétition)
            majBoutonFavori();     // l'icône suit le favori du nouveau morceau
            sauvegarderFileLecture();
        }

        @Override
        public void onIsPlayingChanged(boolean enLecture) {
            if (!enLecture) sauvegarderFileLecture(); // garde la position pour une reprise
            // Une écoute est comptée une seule fois par lancement du morceau (pas à chaque reprise après pause)
            if (enLecture && !ecouteComptee) {
                MainActivity.Musique actuelle = getMusiqueActuelle();
                if (actuelle != null) {
                    ecouteComptee = true;
                    StatsEcoute.incrementer(MusicService.this, actuelle.cheminFichier);
                }
            }
        }

        @Override
        public void onPlaybackStateChanged(int etat) {
            if (etat == Player.STATE_READY) erreursConsecutives = 0;
        }

        @Override
        public void onPlayerError(@NonNull PlaybackException erreur) {
            Log.e(TAG, "Erreur de lecture : " + erreur.getErrorCodeName(), erreur);
            erreursConsecutives++;
            if (erreursConsecutives >= playlist.size()) {
                Log.e(TAG, "Aucun morceau lisible dans la playlist, arrêt.");
                arreter();
                return;
            }
            // Fichier illisible : on passe au suivant
            player.seekToNextMediaItem();
            player.prepare();
            player.play();
        }
    }

    // --- GESTION PLAYLIST ---

    /** Remplace la playlist par une copie de la liste donnée et lance le morceau à l'index. */
    public void jouerPlaylist(List<MainActivity.Musique> nouvellePlaylist, int index) {
        if (nouvellePlaylist.isEmpty()) return;
        playlist.clear();
        playlist.addAll(nouvellePlaylist);
        erreursConsecutives = 0;

        List<MediaItem> items = new ArrayList<>(playlist.size());
        for (MainActivity.Musique musique : playlist) {
            items.add(creerMediaItem(musique));
        }
        int depart = Math.max(0, Math.min(index, items.size() - 1));
        player.setMediaItems(items, depart, 0);
        player.prepare();
        player.play();
    }

    private MediaItem creerMediaItem(MainActivity.Musique musique) {
        MediaMetadata.Builder meta = new MediaMetadata.Builder()
                .setTitle(musique.titre)
                .setArtist(musique.artiste)
                .setIsPlayable(true)
                .setIsBrowsable(false);
        if (logoPochette != null) {
            // Logo Dayn.os comme pochette (remplace la pochette intégrée au MP3)
            meta.setArtworkUri(logoPochette);
        }
        return new MediaItem.Builder()
                .setMediaId(musique.cheminFichier)
                .setUri(musique.uri)
                .setMediaMetadata(meta.build())
                .build();
    }

    /** Retire un morceau (supprimé du téléphone) de la playlist ; stoppe la lecture si c'était lui. */
    public void retirerMusique(Uri uri) {
        if (uri == null) return;
        MainActivity.Musique actuelle = getMusiqueActuelle();
        if (actuelle != null && uri.equals(actuelle.uri)) {
            arreter();
            return;
        }
        for (int i = playlist.size() - 1; i >= 0; i--) {
            if (uri.equals(playlist.get(i).uri)) {
                playlist.remove(i);
                player.removeMediaItem(i);
            }
        }
    }

    /** Arrête tout : la notification disparaît et le service quitte le premier plan. */
    private void arreter() {
        player.stop();
        player.clearMediaItems();
        playlist.clear();
    }

    // --- CONTRÔLES ---

    public void suivant() {
        player.seekToNext();
    }

    /** Après 3 s de lecture : retour au début du morceau, sinon morceau précédent. */
    public void precedent() {
        player.seekToPrevious();
    }

    public void pause() {
        player.pause();
    }

    public void resume() {
        if (player.getMediaItemCount() == 0) return;
        if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
        player.play();
    }

    public boolean isPlaying() {
        return player.isPlaying();
    }

    @Nullable
    public MainActivity.Musique getMusiqueActuelle() {
        if (player == null || player.getMediaItemCount() == 0) return null;
        int index = player.getCurrentMediaItemIndex();
        return index >= 0 && index < playlist.size() ? playlist.get(index) : null;
    }

    public int getDuration() {
        long duree = player.getDuration();
        return duree == C.TIME_UNSET ? 0 : (int) duree;
    }

    public int getCurrentPosition() {
        return (int) player.getCurrentPosition();
    }

    public void seekTo(int position) {
        player.seekTo(position);
    }

    public boolean isShuffle() {
        return player.getShuffleModeEnabled();
    }

    public void toggleShuffle() {
        player.setShuffleModeEnabled(!player.getShuffleModeEnabled());
    }

    // --- REPRISE DE LECTURE (casque / voiture) ---

    private void sauvegarderFileLecture() {
        if (playlist.isEmpty()) return;
        JSONArray morceaux = new JSONArray();
        try {
            for (MainActivity.Musique m : playlist) {
                morceaux.put(new JSONObject()
                        .put("titre", m.titre)
                        .put("artiste", m.artiste == null ? JSONObject.NULL : m.artiste)
                        .put("chemin", m.cheminFichier)
                        .put("uri", m.uri.toString()));
            }
            JSONObject file = new JSONObject()
                    .put("morceaux", morceaux)
                    .put("index", player.getCurrentMediaItemIndex())
                    .put("position", player.getCurrentPosition());
            Favoris.prefs(this).edit().putString(KEY_FILE_LECTURE, file.toString()).apply();
        } catch (JSONException e) {
            Log.w(TAG, "Sauvegarde de la file impossible", e);
        }
    }

    @Nullable
    private MediaSession.MediaItemsWithStartPosition restaurerFileLecture() {
        String json = Favoris.prefs(this).getString(KEY_FILE_LECTURE, null);
        if (json == null) return null;
        try {
            JSONObject file = new JSONObject(json);
            JSONArray morceaux = file.getJSONArray("morceaux");
            List<MainActivity.Musique> restaures = new ArrayList<>();
            List<MediaItem> items = new ArrayList<>();
            for (int i = 0; i < morceaux.length(); i++) {
                JSONObject o = morceaux.getJSONObject(i);
                MainActivity.Musique m = new MainActivity.Musique(
                        o.getString("titre"),
                        o.isNull("artiste") ? null : o.getString("artiste"),
                        o.getString("chemin"),
                        Uri.parse(o.getString("uri")));
                restaures.add(m);
                items.add(creerMediaItem(m));
            }
            if (items.isEmpty()) return null;
            playlist.clear();
            playlist.addAll(restaures);
            erreursConsecutives = 0;
            int index = Math.max(0, Math.min(file.optInt("index", 0), items.size() - 1));
            return new MediaSession.MediaItemsWithStartPosition(items, index, file.optLong("position", 0));
        } catch (JSONException e) {
            Log.w(TAG, "File de lecture sauvegardée illisible", e);
            return null;
        }
    }

    // --- OUTILS ---

    /** Copie le logo Dayn.os dans le cache (une fois) et renvoie son URI file://. */
    @Nullable
    private Uri copierLogoDansLeCache() {
        File fichier = new File(getCacheDir(), "pochette_dayn.png");
        if (fichier.exists() && fichier.length() > 0) return Uri.fromFile(fichier);
        try (InputStream in = getResources().openRawResource(R.drawable.dayn_logo);
             FileOutputStream out = new FileOutputStream(fichier)) {
            byte[] tampon = new byte[8192];
            int lus;
            while ((lus = in.read(tampon)) != -1) out.write(tampon, 0, lus);
            return Uri.fromFile(fichier);
        } catch (IOException e) {
            Log.w(TAG, "Logo de pochette illisible", e);
            //noinspection ResultOfMethodCallIgnored
            fichier.delete(); // pas de fichier tronqué réutilisé au prochain lancement
            return null;
        }
    }
}
