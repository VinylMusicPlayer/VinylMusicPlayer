package com.poupa.vinylmusicplayer.service;

import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.DynamicsProcessing;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.poupa.vinylmusicplayer.App;
import com.poupa.vinylmusicplayer.R;
import com.poupa.vinylmusicplayer.service.playback.Playback;
import com.poupa.vinylmusicplayer.util.OopsHandler;
import com.poupa.vinylmusicplayer.util.PreferenceUtil;
import com.poupa.vinylmusicplayer.util.SafeToast;

/**
 * @author Andrew Neal, Karim Abou Zeid (kabouzeid)
 */
public class MultiPlayer implements Playback, MediaPlayer.OnErrorListener, MediaPlayer.OnCompletionListener {
    public static final String TAG = MultiPlayer.class.getSimpleName();

    private MediaPlayer mCurrentMediaPlayer = new MediaPlayer();
    private MediaPlayer mNextMediaPlayer;

    @Nullable
    private DynamicsProcessing mDynamicsProcessing;

    private final Context context;
    @Nullable
    private Playback.PlaybackCallbacks callbacks;

    private boolean mIsInitialized = false;

    private float duckingFactor = 1;
    private float replaygain = Float.NaN;

    // The MediaPlayer state cannot be queried anymore once it reported an error: track what onError() needs
    private long mCurrentTrackStartedAt = 0L; // SystemClock.elapsedRealtime() of the first start, 0 if not started yet
    private final PlaybackErrorPolicy mErrorPolicy = new PlaybackErrorPolicy();

    /**
     * Constructor of <code>MultiPlayer</code>
     */
    public MultiPlayer(final Context context) {
        this.context = context;
        mCurrentMediaPlayer.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK);
    }

    /**
     * @param path The path of the file, or the http/rtsp URL of the stream
     *             you want to play
     * @return True if the <code>player</code> has been prepared and is
     * ready to play, false otherwise
     */
    @Override
    public boolean setDataSource(@NonNull final String path) {
        mIsInitialized = false;
        mCurrentTrackStartedAt = 0L;
        mIsInitialized = setDataSourceImpl(mCurrentMediaPlayer, path);
        if (mIsInitialized) {
            setNextDataSource(null);
        }
        return mIsInitialized;
    }

    /**
     * @param player The {@link MediaPlayer} to use
     * @param path   The path of the file, or the http/rtsp URL of the stream
     *               you want to play
     * @return True if the <code>player</code> has been prepared and is
     * ready to play, false otherwise
     */
    private boolean setDataSourceImpl(@NonNull final MediaPlayer player, @NonNull final String path) {
        if (context == null) {
            return false;
        }
        try {
            player.reset();
            player.setOnPreparedListener(null);
            if (path.startsWith("content://")) {
                player.setDataSource(context, Uri.parse(path));
            } else {
                player.setDataSource(path);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                player.setAudioAttributes(MusicService.PLAYBACK_ATTRIBUTE);
            } else {
                player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            }
            player.prepare();
        } catch (Exception e) {
            return false;
        }
        player.setOnCompletionListener(this);
        player.setOnErrorListener(this);
        final Intent intent = new Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION);
        intent.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, getAudioSessionId());
        intent.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, context.getPackageName());
        intent.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
        context.sendBroadcast(intent);
        return true;
    }

    /**
     * Set the MediaPlayer to start when this MediaPlayer finishes playback.
     *
     * @param path The path of the file, or the http/rtsp URL of the stream
     *             you want to play
     */
    @Override
    public void setNextDataSource(@Nullable final String path) {
        if (context == null) {
            return;
        }
        try {
            mCurrentMediaPlayer.setNextMediaPlayer(null);
        } catch (IllegalArgumentException e) {
            Log.i(TAG, "Next media player is current one, continuing");
        } catch (IllegalStateException e) {
            Log.e(TAG, "Media player not initialized!");
            return;
        }
        if (mNextMediaPlayer != null) {
            mNextMediaPlayer.release();
            mNextMediaPlayer = null;
        }
        if (path == null) {
            return;
        }
        if (PreferenceUtil.getInstance().gaplessPlayback()) {
            mNextMediaPlayer = new MediaPlayer();
            mNextMediaPlayer.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK);
            mNextMediaPlayer.setAudioSessionId(getAudioSessionId());
            if (setDataSourceImpl(mNextMediaPlayer, path)) {
                try {
                    mCurrentMediaPlayer.setNextMediaPlayer(mNextMediaPlayer);
                } catch (@NonNull IllegalArgumentException | IllegalStateException e) {
                    Log.e(TAG, "setNextDataSource: setNextMediaPlayer()", e);
                    if (mNextMediaPlayer != null) {
                        mNextMediaPlayer.release();
                        mNextMediaPlayer = null;
                    }
                }
            } else {
                if (mNextMediaPlayer != null) {
                    mNextMediaPlayer.release();
                    mNextMediaPlayer = null;
                }
            }
        }
    }

    /**
     * Sets the callbacks
     *
     * @param callbacks The callbacks to use
     */
    @Override
    public void setCallbacks(@Nullable Playback.PlaybackCallbacks callbacks) {
        this.callbacks = callbacks;
    }

    /**
     * @return True if the player is ready to go, false otherwise
     */
    @Override
    public boolean isInitialized() {
        return mIsInitialized;
    }

    /**
     * Starts or resumes playback.
     */
    @Override
    public void start() {
        try {
            mCurrentMediaPlayer.start();
            if (mCurrentTrackStartedAt == 0L) {mCurrentTrackStartedAt = SystemClock.elapsedRealtime();}
        } catch (IllegalStateException e) {
            e.printStackTrace();
        }
    }

    /**
     * Resets the MediaPlayer to its uninitialized state.
     */
    @Override
    public void stop() {
        mCurrentMediaPlayer.reset();
        mIsInitialized = false;
    }

    /**
     * Releases resources associated with this MediaPlayer object.
     */
    @Override
    public void release() {
        stop();
        mCurrentMediaPlayer.release();
        if (mNextMediaPlayer != null) {
            mNextMediaPlayer.release();
        }
        if (mDynamicsProcessing != null) {
            mDynamicsProcessing.release();
            mDynamicsProcessing = null;
        }
    }

    /**
     * Pauses playback. Call start() to resume.
     */
    @Override
    public void pause() {
        try {
            mCurrentMediaPlayer.pause();
        } catch (IllegalStateException e) {
            e.printStackTrace();
        }
    }

    /**
     * Checks whether the MultiPlayer is playing.
     */
    @Override
    public boolean isPlaying() {
        return mIsInitialized && mCurrentMediaPlayer.isPlaying();
    }

    /**
     * Gets the duration of the file.
     *
     * @return The duration in milliseconds
     */
    @Override
    public int duration() {
        if (!mIsInitialized) {
            return -1;
        }
        try {
            return mCurrentMediaPlayer.getDuration();
        } catch (IllegalStateException e) {
            e.printStackTrace();
            return -1;
        }
    }

    /**
     * Gets the current playback position.
     *
     * @return The current position in milliseconds
     */
    @Override
    public int position() {
        if (!mIsInitialized) {
            return -1;
        }
        try {
            return mCurrentMediaPlayer.getCurrentPosition();
        } catch (IllegalStateException e) {
            e.printStackTrace();
            return -1;
        }
    }

    /**
     * Gets the current playback position.
     *
     * @param whereto The offset in milliseconds from the start to seek to
     */
    @Override
    public void seek(final int whereto) {
        try {
            mCurrentMediaPlayer.seekTo(whereto);
        } catch (IllegalStateException e) {
            e.printStackTrace();
        }
    }

    private void setVolume(final float vol) {
        try {
            mCurrentMediaPlayer.setVolume(vol, vol);
        } catch (final IllegalStateException e) {
            OopsHandler.collectStackTrace(e);
        }
    }

    /**
     * Sets the audio session ID.
     *
     * @param sessionId The audio session ID
     */
    @Override
    public boolean setAudioSessionId(final int sessionId) {
        try {
            mCurrentMediaPlayer.setAudioSessionId(sessionId);
            return true;
        } catch (@NonNull IllegalArgumentException | IllegalStateException e) {
            e.printStackTrace();
            return false;
        }
    }

    /**
     * Returns the audio session ID.
     *
     * @return The current audio session ID.
     */
    @Override
    public int getAudioSessionId() {
        return mCurrentMediaPlayer.getAudioSessionId();
    }

    /**
     * Set the replay gain to be applied immediately. It should match the tags of the current song.
     *
     * @param replaygain gain in dB, or NaN for no replay gain (equivalent to 0dB)
     */
    @Override
    public void setReplayGain(float replaygain) {
        this.replaygain = replaygain;
        updateVolume();
    }

    /**
     * Set the ducking factor to be applied immediately.
     *
     * @param duckingFactor gain as a linear factor, between 0.0 and 1.0.
     */
    @Override
    public void setDuckingFactor(float duckingFactor) {
        this.duckingFactor = duckingFactor;
        updateVolume();
    }

    @RequiresApi(api = Build.VERSION_CODES.P)
    private void applyReplayGainOnDynamicsProcessing() {
        if (Float.isNaN(replaygain)) {
            if (mDynamicsProcessing != null) {
                mDynamicsProcessing.release();
                mDynamicsProcessing = null;
            }
        } else {
            if (mDynamicsProcessing == null) {
                mDynamicsProcessing = new DynamicsProcessing(mCurrentMediaPlayer.getAudioSessionId());
                mDynamicsProcessing.setEnabled(true);
            }

            // setInputGainAllChannelsTo uses a dB scale
            mDynamicsProcessing.setInputGainAllChannelsTo(replaygain);
        }
    }

    private void updateVolume() {
        float volume = 1.0f;

        if (!Float.isNaN(replaygain)) {
            // setVolume uses a linear scale
            float rgResult = ((float) Math.pow(10.0, (replaygain / 20.0)));
            volume = Math.max(0.0F, Math.min(1.0F, rgResult));
        }

        if (App.DYNAMICS_PROCESSING_AVAILABLE) {
            try {
                applyReplayGainOnDynamicsProcessing();

                // DynamicsProcessing is in charge of replay gain, revert volume to 100%
                volume = 1.0f;
            } catch (final RuntimeException error) {
                // This can happen with:
                // - UnsupportedOperationException: an external equalizer is in use
                // - RuntimeException: AudioEffect: set/get parameter error
                // Fallback to volume modification in this case
                OopsHandler.collectStackTrace(error);
                //SafeToast.show(App.getStaticContext(), "Could not apply replay gain using DynamicsProcessing");
            }
        }

        volume *= duckingFactor;

        setVolume(volume);
    }

    @Override
    public boolean onError(final MediaPlayer mp, final int what, final int extra) {
        final long trackPlayedMs = (mCurrentTrackStartedAt == 0L) ? 0L : SystemClock.elapsedRealtime() - mCurrentTrackStartedAt;
        final boolean onCurrent = (mp == mCurrentMediaPlayer);
        final boolean onNext = (mp != null) && (mp == mNextMediaPlayer);
        final PlaybackErrorPolicy.Action action = mErrorPolicy.onError(onCurrent, onNext, mNextMediaPlayer != null, trackPlayedMs);
        Log.w(MusicService.PLAYBACK_LOG_TAG, "MediaPlayer error what=" + what + " extra=" + extra
                + " player=" + (onCurrent ? "current" : (onNext ? "next" : "stale"))
                + " trackPlayedMs=" + trackPlayedMs + " -> " + action);

        if (action == PlaybackErrorPolicy.Action.IGNORE) {return true;}
        if (action == PlaybackErrorPolicy.Action.DROP_NEXT) {
            // The current track plays on. At its end, the service will open the next track the regular way
            dropNextMediaPlayer();
            return true;
        }

        // From here, the error is on the current track
        if (mErrorPolicy.isLastErrorUnplayableTrack() && (context != null)) {
            SafeToast.show(context, context.getResources().getString(R.string.unplayable_file));
        } // else: the track has been played, and failed at its very end (e.g. malformed MP3 tail) - treat as its end

        mIsInitialized = false;
        mCurrentMediaPlayer.release();

        if (action == PlaybackErrorPolicy.Action.SWITCH_TO_NEXT) {
            mCurrentMediaPlayer = mNextMediaPlayer;
            mNextMediaPlayer = null;
            mIsInitialized = true;
            mCurrentTrackStartedAt = 0L;
            // The next player was chained via setNextMediaPlayer(), which starts it on a normal completion only
            start();
            if (callbacks != null) {callbacks.onTrackWentToNext();}
        } else {
            if (mNextMediaPlayer != null) {
                mNextMediaPlayer.release();
                mNextMediaPlayer = null;
            }
            mCurrentMediaPlayer = createMediaPlayer();
            if (callbacks != null) {
                if (action == PlaybackErrorPolicy.Action.END_TRACK) {
                    // Let the service move to the next track (resuming the playback if it was running),
                    // and publish the new state
                    callbacks.onTrackEnded();
                } else {
                    callbacks.onPlaybackHalted();
                }
            }
        }

        // Handled: MediaPlayer must not call onCompletion() on top of that, the player has been released anyway
        return true;
    }

    @NonNull
    private MediaPlayer createMediaPlayer() {
        final MediaPlayer player = new MediaPlayer();
        player.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK);

        // The new player has a new audio session: the replay gain processing attached to the previous one
        // has to be recreated, which is done when the replay gain of the next track is applied
        if (mDynamicsProcessing != null) {
            mDynamicsProcessing.release();
            mDynamicsProcessing = null;
        }
        return player;
    }

    private void dropNextMediaPlayer() {
        try {
            mCurrentMediaPlayer.setNextMediaPlayer(null);
        } catch (@NonNull IllegalArgumentException | IllegalStateException e) {
            Log.w(TAG, "dropNextMediaPlayer: setNextMediaPlayer(null)", e);
        }
        if (mNextMediaPlayer != null) {
            mNextMediaPlayer.release();
            mNextMediaPlayer = null;
        }
    }

    @Override
    public void onCompletion(final MediaPlayer mp) {
        Log.i(MusicService.PLAYBACK_LOG_TAG, "MediaPlayer completion, next player prepared=" + (mNextMediaPlayer != null));
        mErrorPolicy.onTrackCompleted();
        if (mp == mCurrentMediaPlayer && mNextMediaPlayer != null) {
            mIsInitialized = false;
            mCurrentMediaPlayer.release();
            mCurrentMediaPlayer = mNextMediaPlayer;
            mIsInitialized = true;
            mNextMediaPlayer = null;
            mCurrentTrackStartedAt = SystemClock.elapsedRealtime(); // started by the platform
            if (callbacks != null)
                callbacks.onTrackWentToNext();
        } else {
            if (callbacks != null)
                callbacks.onTrackEnded();
        }
    }
}
