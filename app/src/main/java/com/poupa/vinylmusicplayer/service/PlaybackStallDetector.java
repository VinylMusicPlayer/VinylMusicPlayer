package com.poupa.vinylmusicplayer.service;

import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Detects a playback that should be running but does not reach the end of the track by itself.
 *
 * Safety net for files on which the platform player reports neither the completion nor an error.
 * Seen in Android Auto, where the software (non-offload) path is used, with valid FLAC files that
 * end normally on the phone speaker (hardware offload path): at the end of the audio, the output
 * stops, but the position keeps running beyond the duration. A position staying still at the end
 * is handled as well.
 * Without it, the playback stays in silence for a long time, while the media session still says "playing".
 *
 * The end is detected about one second after it, when nothing can be left to play: the duration
 * of the format is exact, or the audio output has stopped. Otherwise (e.g. MP3 whose duration is only
 * an estimate, while some audio is still being played), larger margins apply.
 * A stall in the middle of a track is not handled: it cannot be told apart from a legit playback hiccup.
 *
 * Pure logic without Android dependency, so that it can be unit tested.
 */
class PlaybackStallDetector {
    /**
     * How far beyond the duration the position may run before the track is considered as ended,
     * when the duration may be an estimate (e.g. VBR MP3 without header) and some audio is still being played.
     */
    static final int BEYOND_END_GRACE_MS = 10000;

    /** How far beyond an exact duration the position may run before the track is considered as ended */
    static final int BEYOND_EXACT_END_GRACE_MS = 1000;

    /** The last part of the track, where a stopped audio output means the end of the track */
    static final int AT_END_MS = 1000;

    /** How long the audio output must stay stopped at the end of the track before the track is considered as ended */
    static final long AUDIO_STOPPED_TIMEOUT_MS = 1000L;

    /** How long the position must stay still before the playback is considered as stalled */
    static final long STALL_TIMEOUT_MS = 5000L;

    /** A stall closer than this to the end of the track is considered as the end of the track */
    static final int NEAR_END_MS = 15000;

    /** After reporting the end, wait that long before reporting it again if the track did not change */
    static final long REPORT_RETRY_MS = 10000L;

    /** Period of the checks during the playback */
    static final long CHECK_PERIOD_MS = 1000L;

    /** Period of the checks close to the end (and beyond), so that the end is detected about one second after it */
    static final long CHECK_PERIOD_AT_END_MS = 250L;

    /** How close to the end the checks become more frequent: one regular period before the last part of the track */
    static final int CHECK_AT_END_WINDOW_MS = AT_END_MS + (int) CHECK_PERIOD_MS;

    /**
     * File extensions of the formats whose duration is read from the file, not estimated:
     * the position cannot run beyond it while some audio is still being played.
     * Not MP3: without a VBR header, its duration is estimated from the bitrate of the first frame.
     */
    private static final Set<String> EXACT_DURATION_EXTENSIONS = new HashSet<>(Arrays.asList(
            "flac", "ogg", "oga", "opus", "m4a", "m4b", "mp4", "wav"));

    private static final long NEVER = Long.MIN_VALUE;

    private int lastPosition = Integer.MIN_VALUE;
    private long lastProgressAt = 0L;
    private long audioStoppedSince = NEVER;
    private long reportedAt = NEVER;

    /** @return whether the format of the file at this path has an exact duration */
    static boolean isDurationExact(@Nullable final String path) {
        if (path == null) {return false;}
        final int dot = path.lastIndexOf('.');
        if ((dot < 0) || (dot < path.lastIndexOf('/'))) {return false;}
        return EXACT_DURATION_EXTENSIONS.contains(path.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** @return whether the position is close to the end of the track, or beyond: the checks are then more frequent */
    static boolean isCloseToTheEnd(final int position, final int duration) {
        return (duration > 0) && (position >= duration - CHECK_AT_END_WINDOW_MS);
    }

    /** @return the delay before the next check, given the current position and duration of the track */
    static long checkPeriodMs(final int position, final int duration) {
        return isCloseToTheEnd(position, duration) ? CHECK_PERIOD_AT_END_MS : CHECK_PERIOD_MS;
    }

    /** To be called when the track changes, or when the playback (re)starts or is moved (seek) */
    void reset(final long now) {
        lastPosition = Integer.MIN_VALUE;
        lastProgressAt = now;
        audioStoppedSince = NEVER;
        reportedAt = NEVER;
    }

    /**
     * To be called periodically while the playback is supposed to be running.
     *
     * @param position          the current position of the player (negative if not available)
     * @param duration          the duration of the track (negative or zero if not available)
     * @param durationExact     whether the duration is exact (see {@link #isDurationExact(String)})
     * @param audioOutputActive whether some audio is being output (true if not known)
     * @param playerInitialized whether the player still holds the track
     * @param now               a monotonic clock, in milliseconds
     * @return true if the track should be considered as ended
     */
    boolean isStalledAtEnd(final int position, final int duration, final boolean durationExact,
                           final boolean audioOutputActive, final boolean playerInitialized, final long now) {
        final boolean progressing = (position != lastPosition);
        if (progressing) {
            lastPosition = position;
            lastProgressAt = now;
        }
        if (audioOutputActive) {
            audioStoppedSince = NEVER;
        } else if (audioStoppedSince == NEVER) {
            audioStoppedSince = now;
        }

        if (!isOver(position, duration, durationExact, playerInitialized, progressing, now)) {return false;}

        // Do not report the same end again right away: let the caller move on to the next track
        if ((reportedAt != NEVER) && (now - reportedAt < REPORT_RETRY_MS)) {return false;}
        reportedAt = now;
        return true;
    }

    private boolean isOver(final int position, final int duration, final boolean durationExact,
                           final boolean playerInitialized, final boolean progressing, final long now) {
        if (playerInitialized && (duration > 0) && (position >= 0)) {
            final int beyondEnd = position - duration;
            // Running beyond the end, playing silence
            if (beyondEnd > (durationExact ? BEYOND_EXACT_END_GRACE_MS : BEYOND_END_GRACE_MS)) {return true;}

            // At the end, with nothing left in the audio output
            final boolean audioStopped = (audioStoppedSince != NEVER) && (now - audioStoppedSince >= AUDIO_STOPPED_TIMEOUT_MS);
            if ((beyondEnd >= -AT_END_MS) && audioStopped) {return true;}
        }

        if (progressing || (now - lastProgressAt < STALL_TIMEOUT_MS)) {return false;}

        // The player lost its track (e.g. after an error) without moving on to another one
        if (!playerInitialized) {return true;}

        // Unknown duration or position: the end cannot be told apart from a stall in the middle of the track
        if ((duration <= 0) || (position < 0)) {return false;}

        // Still near the end: the audio may end a bit before an estimated duration
        return (position >= duration - NEAR_END_MS);
    }
}
