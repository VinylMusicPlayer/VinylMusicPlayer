package com.poupa.vinylmusicplayer.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.poupa.vinylmusicplayer.service.PlaybackErrorPolicy.Action;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class PlaybackErrorPolicyTest {
    private static final long PLAYED_WHOLE_TRACK_MS = 4 * 60 * 1000L;
    private static final long JUST_STARTED_MS = 100L;

    @Test
    public void errorAtTheEndOfAPlayedTrackMovesToTheNextTrack() {
        // Malformed MP3 tail, gapless playback disabled: the service has to open the next track
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        assertEquals(Action.END_TRACK, policy.onError(true, false, false, PLAYED_WHOLE_TRACK_MS));
        assertFalse(policy.isLastErrorUnplayableTrack());
    }

    @Test
    public void errorAtTheEndOfAPlayedTrackStartsThePreBufferedNextTrack() {
        // Same with gapless playback enabled: the chained next player has to be started explicitly
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        assertEquals(Action.SWITCH_TO_NEXT, policy.onError(true, false, true, PLAYED_WHOLE_TRACK_MS));
        assertFalse(policy.isLastErrorUnplayableTrack());
    }

    @Test
    public void unplayableTrackIsReportedAndSkipped() {
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        assertEquals(Action.END_TRACK, policy.onError(true, false, false, JUST_STARTED_MS));
        assertTrue(policy.isLastErrorUnplayableTrack());
    }

    @Test
    public void errorOnThePreBufferedNextTrackKeepsTheCurrentOne() {
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        assertEquals(Action.DROP_NEXT, policy.onError(false, true, true, JUST_STARTED_MS));
        assertFalse(policy.isLastErrorUnplayableTrack());
    }

    @Test
    public void errorOnAStalePlayerIsIgnored() {
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        assertEquals(Action.IGNORE, policy.onError(false, false, false, JUST_STARTED_MS));
    }

    @Test
    public void givesUpAfterConsecutiveUnplayableTracks() {
        // E.g. a whole queue of broken files with "repeat all": do not loop forever
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        for (int i = 1; i < PlaybackErrorPolicy.MAX_CONSECUTIVE_QUICK_ERRORS; ++i) {
            assertEquals(Action.END_TRACK, policy.onError(true, false, false, JUST_STARTED_MS));
        }
        assertEquals(Action.HALT, policy.onError(true, false, false, JUST_STARTED_MS));

        // When the user resumes, the auto-advance is attempted again
        assertEquals(Action.END_TRACK, policy.onError(true, false, false, JUST_STARTED_MS));
    }

    @Test
    public void playedTracksResetTheGiveUpCounter() {
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        for (int round = 0; round < 3; ++round) {
            for (int i = 1; i < PlaybackErrorPolicy.MAX_CONSECUTIVE_QUICK_ERRORS; ++i) {
                assertEquals(Action.END_TRACK, policy.onError(true, false, false, JUST_STARTED_MS));
            }
            if (round % 2 == 0) {
                policy.onTrackCompleted();
            } else {
                // A track that played and failed at its end (malformed MP3 tail) also counts as played
                assertEquals(Action.END_TRACK, policy.onError(true, false, false, PLAYED_WHOLE_TRACK_MS));
            }
        }
    }

    @Test
    public void malformedTailsNeverStopThePlayback() {
        // A whole album of MP3 with malformed tails must play through
        final PlaybackErrorPolicy policy = new PlaybackErrorPolicy();
        for (int i = 0; i < 20; ++i) {
            assertEquals(Action.END_TRACK, policy.onError(true, false, false, PLAYED_WHOLE_TRACK_MS));
        }
    }
}
