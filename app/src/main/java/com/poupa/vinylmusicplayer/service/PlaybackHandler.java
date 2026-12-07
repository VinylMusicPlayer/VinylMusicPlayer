package com.poupa.vinylmusicplayer.service;

import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.util.Log;

import androidx.annotation.NonNull;

import com.poupa.vinylmusicplayer.util.PreferenceUtil;

import java.lang.ref.WeakReference;

final class PlaybackHandler extends Handler {
    @NonNull
    private final WeakReference<MusicService> mService;
    private float currentDuckVolume = 1.0f;

    public PlaybackHandler(final MusicService service, @NonNull final Looper looper) {
        super(looper);
        mService = new WeakReference<>(service);
    }

    @Override
    public void handleMessage(@NonNull final Message msg) {
        final MusicService service = mService.get();
        if (service == null) {
            return;
        }

        switch (msg.what) {
            case MusicService.DUCK:
                if (PreferenceUtil.getInstance().audioDucking()) {
                    currentDuckVolume -= .05f;
                    if (currentDuckVolume > .2f) {
                        sendEmptyMessageDelayed(MusicService.DUCK, 10);
                    } else {
                        currentDuckVolume = .2f;
                    }
                } else {
                    currentDuckVolume = 1f;
                }
                service.getPlayback().setDuckingFactor(currentDuckVolume);
                break;

            case MusicService.UNDUCK:
                if (PreferenceUtil.getInstance().audioDucking()) {
                    currentDuckVolume += .03f;
                    if (currentDuckVolume < 1f) {
                        sendEmptyMessageDelayed(MusicService.UNDUCK, 10);
                    } else {
                        currentDuckVolume = 1f;
                    }
                } else {
                    currentDuckVolume = 1f;
                }
                service.getPlayback().setDuckingFactor(currentDuckVolume);
                break;

            case MusicService.TRACK_WENT_TO_NEXT:
                if (!service.isPlaybackIntended()) {
                    // The pre-buffered next track has been started after a playback error, while paused
                    service.getPlayback().pause();
                }
                service.setPositionToNextPosition();
                service.prepareNextImpl();
                service.notifyChange(MusicService.META_CHANGED);
                break;

            case MusicService.TRACK_ENDED: {
                if (service.isStaleTrackEnd(msg.arg1)) {
                    // Reported twice (by the player and by the stall detector), and the track has already been replaced
                    Log.i(MusicService.PLAYBACK_LOG_TAG, "Track ended: ignored, the track has been replaced since");
                    sendEmptyMessage(MusicService.RELEASE_WAKELOCK);
                    break;
                }
                if (checkPendingQuit(service)) {break;}

                final boolean endOfQueue = (service.getRepeatMode() == MusicService.REPEAT_MODE_NONE && service.isLastTrack());
                final boolean playbackIntended = service.isPlaybackIntended();
                Log.i(MusicService.PLAYBACK_LOG_TAG, "Track ended: endOfQueue=" + endOfQueue + " playbackIntended=" + playbackIntended);
                if (endOfQueue) {
                    // pause() also stops a player stuck at the end of the track (see checkPlaybackProgress)
                    service.pause();
                    service.notifyChange(MusicService.PLAY_STATE_CHANGED);
                } else if (playbackIntended) {
                    service.playNextSong(false);
                } else {
                    // Ended by a playback error while paused: do not start the playback on the user's behalf
                    service.openNextSongPaused();
                }
                sendEmptyMessage(MusicService.RELEASE_WAKELOCK);
                break;
            }

            case MusicService.PLAYBACK_HALTED:
                // The player stopped by itself (playback errors): publish the new state,
                // otherwise the media session keeps saying "playing" and its clients
                // (Android Auto, notification, lock screen) show a time running forever
                Log.i(MusicService.PLAYBACK_LOG_TAG, "Playback halted");
                service.setPlaybackIntended(false);
                service.notifyChange(MusicService.PLAY_STATE_CHANGED);
                sendEmptyMessage(MusicService.RELEASE_WAKELOCK);
                break;

            case MusicService.CHECK_PLAYBACK_PROGRESS:
                service.checkPlaybackProgress();
                break;

            case MusicService.RELEASE_WAKELOCK:
                service.releaseWakeLock();
                break;

            case MusicService.PLAY_SONG:
                service.playSongAtImpl(msg.arg1);
                break;

            case MusicService.SET_POSITION:
                service.openTrackAndPrepareNextAt(msg.arg1);
                service.notifyChange(MusicService.PLAY_STATE_CHANGED);
                break;

            case MusicService.PREPARE_NEXT:
                service.prepareNextImpl();
                break;

            case MusicService.FOCUS_CHANGE:
                switch (msg.arg1) {
                    case AudioManager.AUDIOFOCUS_GAIN:
                        if (!service.isPlaying() && service.isPausedByTransientLossOfFocus()) {
                            service.play();
                            service.setPausedByTransientLossOfFocus(false);
                        }
                        removeMessages(MusicService.DUCK);
                        sendEmptyMessage(MusicService.UNDUCK);
                        break;

                    case AudioManager.AUDIOFOCUS_LOSS:
                        // Lost focus for an unbounded amount of time: stop playback and release media playback
                        service.pause();
                        break;

                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                        // Lost focus for a short time, but we have to stop
                        // playback. We don't release the media playback because playback
                        // is likely to resume
                        boolean wasPlaying = service.isPlaying();
                        service.pause();
                        service.setPausedByTransientLossOfFocus(wasPlaying);
                        break;

                    case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                        // Lost focus for a short time, but it's ok to keep playing
                        // at an attenuated level
                        removeMessages(MusicService.UNDUCK);
                        sendEmptyMessage(MusicService.DUCK);
                        break;
                }
                break;
        }
    }

    // if there is a timer finished, don't continue
    private boolean checkPendingQuit(@NonNull final MusicService service) {
        if (!service.pendingQuit) {return false;}

        service.notifyChange(MusicService.PLAY_STATE_CHANGED);
        service.pendingQuit = false;
        service.quit();
        return true;
    }
}
