package com.poupa.vinylmusicplayer.service;

import androidx.annotation.NonNull;

/**
 * Decides what to do when the MediaPlayer reports an error.
 *
 * Some files (typically MP3 with a malformed tail: truncated last frame, garbage or tags appended after the audio)
 * make the platform player report an error instead of the normal completion, once the audio has been played.
 * Such an error has to be handled like the end of the track, otherwise the playback stops silently
 * while the media session still says "playing" (Android Auto then shows a time running forever).
 *
 * Pure logic without Android dependency, so that it can be unit tested.
 */
class PlaybackErrorPolicy {
    enum Action {
        /** The pre-buffered next track (gapless) failed: drop it, the current track plays on */
        DROP_NEXT,
        /** The error comes from a player that is neither the current nor the next one: nothing to do */
        IGNORE,
        /** Start the pre-buffered next track (gapless), as on a normal end of track */
        SWITCH_TO_NEXT,
        /**
         * Let the service handle it like a normal end of track:
         * move to the next track, and resume the playback if it was running
         */
        END_TRACK,
        /** Do not move to another track, just publish the stopped state */
        HALT
    }

    /** Below this playing time, the error means that the track cannot be played at all */
    static final long QUICK_ERROR_THRESHOLD_MS = 3000L;

    /** Give up auto-advancing after that many tracks failing in a row, to avoid looping on a queue of broken files */
    static final int MAX_CONSECUTIVE_QUICK_ERRORS = 3;

    private int consecutiveQuickErrors = 0;
    private boolean lastErrorIsUnplayableTrack = false;

    /** To be called when a track completes normally */
    void onTrackCompleted() {
        consecutiveQuickErrors = 0;
    }

    /**
     * Whether the playback was running is not an input here: the player state cannot be queried anymore
     * after an error, and the service knows it better. See {@link MusicService#isPlaybackIntended()}.
     *
     * @param onCurrentPlayer whether the error comes from the player of the current track
     * @param onNextPlayer    whether the error comes from the pre-buffered player of the next track
     * @param hasNextPlayer   whether a next track is pre-buffered (gapless playback)
     * @param trackPlayedMs   how long the current track has been playing
     */
    @NonNull
    Action onError(final boolean onCurrentPlayer, final boolean onNextPlayer,
                   final boolean hasNextPlayer, final long trackPlayedMs) {
        if (!onCurrentPlayer) {
            lastErrorIsUnplayableTrack = false;
            return onNextPlayer ? Action.DROP_NEXT : Action.IGNORE;
        }

        lastErrorIsUnplayableTrack = (trackPlayedMs < QUICK_ERROR_THRESHOLD_MS);
        consecutiveQuickErrors = lastErrorIsUnplayableTrack ? consecutiveQuickErrors + 1 : 0;

        if (consecutiveQuickErrors >= MAX_CONSECUTIVE_QUICK_ERRORS) {
            // Give up, and start afresh if the user resumes the playback
            consecutiveQuickErrors = 0;
            return Action.HALT;
        }
        return hasNextPlayer ? Action.SWITCH_TO_NEXT : Action.END_TRACK;
    }

    /**
     * @return whether the last error means that the track could not be played at all,
     * as opposed to failing after having been played (e.g. malformed MP3 tail)
     */
    boolean isLastErrorUnplayableTrack() {
        return lastErrorIsUnplayableTrack;
    }
}
