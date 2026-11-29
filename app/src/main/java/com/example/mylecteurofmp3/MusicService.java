package com.example.mylecteurofmp3;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

public class MusicService extends Service {

    private static final String TAG = "MusicService";
    private static final String CHANNEL_ID = "MusicChannel";
    private static final int NOTIF_ID = 1;

    // Actions pour les boutons de la notification
    public static final String ACTION_PREV = "com.example.mylecteurofmp3.PREV";
    public static final String ACTION_PLAY_PAUSE = "com.example.mylecteurofmp3.PLAY_PAUSE";
    public static final String ACTION_NEXT = "com.example.mylecteurofmp3.NEXT";

    private MediaPlayer mediaPlayer;
    private boolean isPrepared = false;
    // L'utilisateur veut-il que la musique joue une fois la préparation terminée ?
    private boolean lectureDemandee = false;
    private int erreursConsecutives = 0;
    private final IBinder binder = new MusicBinder();
    private final Handler handler = new Handler(Looper.getMainLooper());

    // Copie privée : la liste affichée par l'activité peut changer (recherche, onglets)
    // sans affecter la lecture en cours.
    private final List<MainActivity.Musique> playlist = new ArrayList<>();
    private int currentIndex = -1;
    private MainActivity.Musique musiqueActuelle = null;
    private boolean isShuffle = false;
    private final Random random = new Random();

    // --- Focus audio ---
    private AudioManager audioManager;
    private AudioFocusRequest audioFocusRequest; // API 26+
    private boolean aLeFocus = false;
    // Vrai si on a mis en pause à cause d'une perte de focus temporaire (appel, assistant vocal...)
    private boolean repriseApresPerteTemporaire = false;
    private static final float VOLUME_NORMAL = 1.0f;
    private static final float VOLUME_ATTENUE = 0.2f;

    private final AudioManager.OnAudioFocusChangeListener focusListener = changement -> {
        switch (changement) {
            case AudioManager.AUDIOFOCUS_GAIN:
                mediaPlayer.setVolume(VOLUME_NORMAL, VOLUME_NORMAL);
                if (repriseApresPerteTemporaire) {
                    repriseApresPerteTemporaire = false;
                    resume();
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                // Une autre app prend la main durablement : pause et on rend le focus
                pause();
                abandonnerFocus();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                // Pause, puis reprise automatique au retour du focus
                if (isPlaying() || (lectureDemandee && !isPrepared)) {
                    pauseInterne();
                    repriseApresPerteTemporaire = true;
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                // Notification, GPS : depuis Android 8 le système baisse le volume tout seul
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                    mediaPlayer.setVolume(VOLUME_ATTENUE, VOLUME_ATTENUE);
                }
                break;
        }
    };

    // --- Casque débranché / Bluetooth déconnecté ---
    private final BroadcastReceiver noisyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                // Évite que la musique bascule à fond sur le haut-parleur
                pause();
            }
        }
    };

    public class MusicBinder extends Binder {
        public MusicService getService() {
            return MusicService.this;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);

        AudioAttributes attributs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();

        mediaPlayer = new MediaPlayer();
        mediaPlayer.setAudioAttributes(attributs);
        configurerListeners();
        creerCanalNotification();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attributs)
                    .setOnAudioFocusChangeListener(focusListener, handler)
                    .build();
        }

        ContextCompat.registerReceiver(
                this,
                noisyReceiver,
                new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED
        );
    }

    private void configurerListeners() {
        mediaPlayer.setOnPreparedListener(mp -> {
            isPrepared = true;
            erreursConsecutives = 0;
            if (lectureDemandee) {
                demarrerLecture();
            } else if (musiqueActuelle != null) {
                afficherNotification(musiqueActuelle.titre, false);
            }
        });

        mediaPlayer.setOnCompletionListener(mp -> suivant());

        mediaPlayer.setOnErrorListener((mp, what, extra) -> {
            Log.e(TAG, "Erreur de lecture (what=" + what + ", extra=" + extra + ")");
            gererErreurLecture();
            return true; // erreur traitée : ne pas appeler onCompletion
        });
    }

    // --- FOCUS AUDIO ---

    private boolean demanderFocus() {
        if (aLeFocus) return true;
        int resultat;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            resultat = audioManager.requestAudioFocus(audioFocusRequest);
        } else {
            resultat = audioManager.requestAudioFocus(
                    focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
        }
        aLeFocus = resultat == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        return aLeFocus;
    }

    private void abandonnerFocus() {
        if (!aLeFocus) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioManager.abandonAudioFocusRequest(audioFocusRequest);
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
        aLeFocus = false;
    }

    /** Démarre réellement le son, seulement si le système nous accorde le focus audio. */
    private void demarrerLecture() {
        if (!demanderFocus()) {
            // Ex. : appel téléphonique en cours -> on ne joue pas
            Log.w(TAG, "Focus audio refusé, lecture non démarrée");
            lectureDemandee = false;
            if (musiqueActuelle != null) afficherNotification(musiqueActuelle.titre, false);
            return;
        }
        mediaPlayer.setVolume(VOLUME_NORMAL, VOLUME_NORMAL);
        mediaPlayer.start();
        if (musiqueActuelle != null) afficherNotification(musiqueActuelle.titre, true);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACTION_PREV:
                    precedent();
                    break;
                case ACTION_PLAY_PAUSE:
                    if (isPlaying()) {
                        pause();
                    } else {
                        resume();
                    }
                    break;
                case ACTION_NEXT:
                    suivant();
                    break;
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    // --- GESTION PLAYLIST ---

    /** Remplace la playlist par une copie de la liste donnée et lance le morceau à l'index. */
    public void jouerPlaylist(List<MainActivity.Musique> nouvellePlaylist, int index) {
        playlist.clear();
        playlist.addAll(nouvellePlaylist);
        erreursConsecutives = 0;
        jouerMusiqueALindex(index);
    }

    private void jouerMusiqueALindex(int index) {
        if (playlist.isEmpty()) return;

        if (index >= playlist.size()) {
            index = 0;
        } else if (index < 0) {
            index = playlist.size() - 1;
        }

        currentIndex = index;
        jouerMusique(playlist.get(currentIndex));
    }

    private void jouerMusique(MainActivity.Musique musique) {
        musiqueActuelle = musique;
        isPrepared = false;
        lectureDemandee = true;
        repriseApresPerteTemporaire = false;
        mediaPlayer.reset();
        try {
            mediaPlayer.setDataSource(musique.cheminFichier);
            mediaPlayer.prepareAsync(); // préparation hors du thread principal
        } catch (Exception e) {
            Log.e(TAG, "Impossible d'ouvrir " + musique.cheminFichier, e);
            gererErreurLecture();
        }
    }

    /** Passe au morceau suivant, sauf si toute la playlist est illisible. */
    private void gererErreurLecture() {
        isPrepared = false;
        erreursConsecutives++;
        if (erreursConsecutives >= playlist.size()) {
            Log.e(TAG, "Aucun morceau lisible dans la playlist, arrêt.");
            arreter();
            return;
        }
        // Posté pour éviter une récursion si setDataSource échoue en boucle
        handler.post(this::suivant);
    }

    /** Retire un morceau (supprimé du téléphone) de la playlist ; stoppe la lecture si c'était lui. */
    public void retirerMusique(Uri uri) {
        if (uri == null) return;
        boolean etaitActuelle = musiqueActuelle != null && uri.equals(musiqueActuelle.uri);

        for (int i = playlist.size() - 1; i >= 0; i--) {
            if (uri.equals(playlist.get(i).uri)) {
                playlist.remove(i);
                if (i < currentIndex) currentIndex--;
            }
        }

        if (etaitActuelle) {
            arreter();
        }
    }

    private void arreter() {
        handler.removeCallbacksAndMessages(null);
        lectureDemandee = false;
        repriseApresPerteTemporaire = false;
        isPrepared = false;
        mediaPlayer.reset();
        abandonnerFocus();
        musiqueActuelle = null;
        currentIndex = -1;
        stopForeground(STOP_FOREGROUND_REMOVE);
    }

    // --- CONTRÔLES ---

    public void suivant() {
        jouerMusiqueALindex(getProchainIndex());
    }

    public void precedent() {
        if (isPrepared && mediaPlayer.getCurrentPosition() > 3000) {
            mediaPlayer.seekTo(0);
        } else {
            jouerMusiqueALindex(currentIndex - 1);
        }
    }

    /** Pause voulue par l'utilisateur (bouton, notification, casque débranché, perte durable du focus). */
    public void pause() {
        repriseApresPerteTemporaire = false;
        pauseInterne();
    }

    private void pauseInterne() {
        lectureDemandee = false;
        if (isPrepared && mediaPlayer.isPlaying()) {
            mediaPlayer.pause();
            if (musiqueActuelle != null) {
                afficherNotification(musiqueActuelle.titre, false);
            }
        }
    }

    public void resume() {
        if (musiqueActuelle == null) return;
        repriseApresPerteTemporaire = false;
        lectureDemandee = true; // si la préparation est en cours, la lecture démarrera à la fin
        if (isPrepared && !mediaPlayer.isPlaying()) {
            demarrerLecture();
        }
    }

    public boolean isPlaying() {
        return isPrepared && mediaPlayer.isPlaying();
    }

    public MainActivity.Musique getMusiqueActuelle() {
        return musiqueActuelle;
    }

    public int getDuration() {
        return isPrepared ? mediaPlayer.getDuration() : 0;
    }

    public int getCurrentPosition() {
        return isPrepared ? mediaPlayer.getCurrentPosition() : 0;
    }

    public void seekTo(int position) {
        if (isPrepared) {
            mediaPlayer.seekTo(position);
        }
    }

    // --- NOTIFICATION & FOREGROUND SERVICE ---

    private void creerCanalNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, "Lecteur MP3", NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }

    private PendingIntent creerActionIntent(String action, int requestCode) {
        Intent intent = new Intent(this, MusicService.class);
        intent.setAction(action);
        return PendingIntent.getService(
                this,
                requestCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private void afficherNotification(String titre, boolean enLecture) {
        Intent openAppIntent = new Intent(this, MainActivity.class);
        PendingIntent contentIntent = PendingIntent.getActivity(
                this,
                0,
                openAppIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        int playPauseIcon = enLecture
                ? android.R.drawable.ic_media_pause
                : android.R.drawable.ic_media_play;
        String playPauseLabel = enLecture ? "Pause" : "Lecture";

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(titre)
                .setContentText(enLecture ? "En lecture" : "En pause")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(contentIntent)
                .setOngoing(enLecture)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(android.R.drawable.ic_media_previous, "Précédent", creerActionIntent(ACTION_PREV, 1))
                .addAction(playPauseIcon, playPauseLabel, creerActionIntent(ACTION_PLAY_PAUSE, 2))
                .addAction(android.R.drawable.ic_media_next, "Suivant", creerActionIntent(ACTION_NEXT, 3))
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTIF_ID, notification);
        }
    }

    public boolean isShuffle() {
        return isShuffle;
    }

    public void toggleShuffle() {
        isShuffle = !isShuffle;
    }

    private int getProchainIndex() {
        if (playlist.isEmpty()) return 0;

        if (isShuffle && playlist.size() > 1) {
            int nouvelIndex = currentIndex;
            while (nouvelIndex == currentIndex) {
                nouvelIndex = random.nextInt(playlist.size());
            }
            return nouvelIndex;
        }
        return currentIndex + 1;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        unregisterReceiver(noisyReceiver);
        abandonnerFocus();
        if (mediaPlayer != null) {
            mediaPlayer.release();
            mediaPlayer = null;
        }
        super.onDestroy();
    }
}
