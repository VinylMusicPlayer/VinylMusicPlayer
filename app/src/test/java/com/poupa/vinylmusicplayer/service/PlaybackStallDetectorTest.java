package com.poupa.vinylmusicplayer.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongPredicate;
import java.util.function.LongToIntFunction;

@RunWith(JUnit4.class)
public class PlaybackStallDetectorTest {
    private static final int DURATION_MS = 4 * 60 * 1000;
    private static final boolean EXACT = true;
    private static final boolean ESTIMATED = false;
    private static final LongPredicate AUDIO_ALWAYS_ACTIVE = now -> true;

    /** A player playing from the given position, until the given position where it stays still */
    private static LongToIntFunction playingUntil(final int startPosition, final int stillAt) {
        return now -> (int) Math.min(startPosition + now, stillAt);
    }

    /** A player playing from the given position, past the duration */
    private static LongToIntFunction playingFrom(final int startPosition) {
        return playingUntil(startPosition, Integer.MAX_VALUE);
    }

    /**
     * Run the checks as the service does until maxMs: reset, periods given by checkPeriodMs,
     * audio output sampled only close to the end. Return the times of the reports.
     */
    private static List<Long> reportTimes(final PlaybackStallDetector detector, final LongToIntFunction position,
                                          final LongPredicate audioActive, final int duration, final boolean durationExact,
                                          final boolean initialized, final long maxMs) {
        final List<Long> reported = new ArrayList<>();
        long now = 0L;
        detector.reset(now);
        now += PlaybackStallDetector.CHECK_PERIOD_MS;
        while (now <= maxMs) {
            final int pos = position.applyAsInt(now);
            final boolean audioOutputActive = !PlaybackStallDetector.isCloseToTheEnd(pos, duration) || audioActive.test(now);
            if (detector.isStalledAtEnd(pos, duration, durationExact, audioOutputActive, initialized, now)) {reported.add(now);}
            now += PlaybackStallDetector.checkPeriodMs(pos, duration);
        }
        return reported;
    }

    /** @return the time of the first report, or -1 if none until maxMs */
    private static long firstReportAt(final LongToIntFunction position, final LongPredicate audioActive, final int duration,
                                      final boolean durationExact, final long maxMs) {
        final List<Long> reported = reportTimes(new PlaybackStallDetector(), position, audioActive, duration, durationExact, true, maxMs);
        return reported.isEmpty() ? -1L : reported.get(0);
    }

    private static void assertReportedAfter(final long reportedAt, final long since, final long minDelay, final long maxDelay) {
        assertTrue("reported at " + reportedAt, reportedAt > 0);
        final long delay = reportedAt - since;
        assertTrue("reported " + delay + " ms after, expected at least " + minDelay, delay >= minDelay);
        assertTrue("reported " + delay + " ms after, expected at most " + maxDelay, delay <= maxDelay);
    }

    @Test
    public void progressingPlaybackIsNeverReportedAsEnded() {
        // Up to the end of the track, where the player reports the completion by itself
        assertEquals(-1L, firstReportAt(playingFrom(0), AUDIO_ALWAYS_ACTIVE, DURATION_MS, EXACT, DURATION_MS));
        assertEquals(-1L, firstReportAt(playingFrom(0), AUDIO_ALWAYS_ACTIVE, DURATION_MS, ESTIMATED, DURATION_MS));
    }

    @Test
    public void runningBeyondAnExactDurationIsReportedAboutOneSecondAfterTheEnd() {
        // Seen in Android Auto with FLAC files: the position keeps running past the duration, in silence
        final int start = DURATION_MS - 5000;
        final long endAt = DURATION_MS - start;
        assertReportedAfter(firstReportAt(playingFrom(start), AUDIO_ALWAYS_ACTIVE, DURATION_MS, EXACT, 30000L), endAt,
                PlaybackStallDetector.BEYOND_EXACT_END_GRACE_MS + 1,
                PlaybackStallDetector.BEYOND_EXACT_END_GRACE_MS + PlaybackStallDetector.CHECK_PERIOD_AT_END_MS);
    }

    @Test
    public void runningBeyondAnEstimatedDurationWithAudioIsToleratedLonger() {
        // E.g. VBR MP3 without header: the real audio may last longer than the estimated duration
        final int start = DURATION_MS - 5000;
        final long endAt = DURATION_MS - start;
        assertReportedAfter(firstReportAt(playingFrom(start), AUDIO_ALWAYS_ACTIVE, DURATION_MS, ESTIMATED, 30000L), endAt,
                PlaybackStallDetector.BEYOND_END_GRACE_MS + 1,
                PlaybackStallDetector.BEYOND_END_GRACE_MS + PlaybackStallDetector.CHECK_PERIOD_AT_END_MS);
    }

    @Test
    public void audioStoppedAtTheEndIsReportedAboutOneSecondAfter() {
        // The output stops at the end of the audio, while the position keeps running: nothing left to play
        final int start = DURATION_MS - 5000;
        final long endAt = DURATION_MS - start;
        final LongPredicate audioUntilTheEnd = now -> now < endAt;
        assertReportedAfter(firstReportAt(playingFrom(start), audioUntilTheEnd, DURATION_MS, ESTIMATED, 30000L), endAt,
                PlaybackStallDetector.AUDIO_STOPPED_TIMEOUT_MS,
                PlaybackStallDetector.AUDIO_STOPPED_TIMEOUT_MS + PlaybackStallDetector.CHECK_PERIOD_AT_END_MS);
    }

    @Test
    public void stuckAtTheEndWithTheAudioStoppedIsReportedAboutOneSecondAfter() {
        final int start = DURATION_MS - 5000;
        final int stillAt = DURATION_MS - 200;
        final long stillSince = stillAt - start;
        final LongPredicate audioUntilTheStall = now -> now < stillSince;
        assertReportedAfter(firstReportAt(playingUntil(start, stillAt), audioUntilTheStall, DURATION_MS, ESTIMATED, 30000L), stillSince,
                PlaybackStallDetector.AUDIO_STOPPED_TIMEOUT_MS,
                PlaybackStallDetector.AUDIO_STOPPED_TIMEOUT_MS + PlaybackStallDetector.CHECK_PERIOD_AT_END_MS);
    }

    @Test
    public void stuckAtTheEndWithTheAudioActiveNeedsTheStallTimeout() {
        // A playback hiccup in the last second: the remaining audio must not be cut
        final int start = DURATION_MS - 5000;
        final int stillAt = DURATION_MS - 500;
        final long stillSince = stillAt - start;
        assertReportedAfter(firstReportAt(playingUntil(start, stillAt), AUDIO_ALWAYS_ACTIVE, DURATION_MS, EXACT, 30000L), stillSince,
                PlaybackStallDetector.STALL_TIMEOUT_MS,
                PlaybackStallDetector.STALL_TIMEOUT_MS + PlaybackStallDetector.CHECK_PERIOD_AT_END_MS);
    }

    @Test
    public void stuckBeyondTheDurationIsReportedAsEnded() {
        assertTrue(firstReportAt(playingUntil(DURATION_MS - 3000, DURATION_MS + 500), AUDIO_ALWAYS_ACTIVE, DURATION_MS, ESTIMATED, 30000L) > 0);
    }

    @Test
    public void stuckBeforeTheLastSecondNeedsTheStallTimeout() {
        // Some durations are estimates: the audio may end a bit before, but only a long stall there is taken for the end
        final int start = DURATION_MS - 10000;
        final int stillAt = DURATION_MS - 3000;
        final long stillSince = stillAt - start;
        final LongPredicate audioUntilTheStall = now -> now < stillSince;
        assertReportedAfter(firstReportAt(playingUntil(start, stillAt), audioUntilTheStall, DURATION_MS, EXACT, 60000L), stillSince,
                PlaybackStallDetector.STALL_TIMEOUT_MS,
                PlaybackStallDetector.STALL_TIMEOUT_MS + PlaybackStallDetector.CHECK_PERIOD_MS);
    }

    @Test
    public void shortAudioGapAtTheEndIsNotReported() {
        // The output is inactive for less than the timeout in the last second, then plays again up to the end
        final int start = DURATION_MS - 5000;
        final long gapFrom = DURATION_MS - 900 - start;
        final long gapTo = gapFrom + PlaybackStallDetector.AUDIO_STOPPED_TIMEOUT_MS - PlaybackStallDetector.CHECK_PERIOD_AT_END_MS - 100;
        final LongPredicate audioWithGap = now -> (now < gapFrom) || (now >= gapTo);
        assertEquals(-1L, firstReportAt(playingFrom(start), audioWithGap, DURATION_MS, ESTIMATED, DURATION_MS - start));
    }

    @Test
    public void audioStoppedAwayFromTheEndIsNotTheEnd() {
        final PlaybackStallDetector detector = new PlaybackStallDetector();
        detector.reset(0L);
        for (long now = 1000L; now <= 30000L; now += 250L) {
            assertFalse(detector.isStalledAtEnd(DURATION_MS / 2 + (int) now, DURATION_MS, EXACT, false, true, now));
        }
    }

    @Test
    public void playerThatLostItsTrackIsReportedAsEnded() {
        // After a playback error that did not lead to another track
        final List<Long> reported = reportTimes(new PlaybackStallDetector(), now -> -1, now -> false, -1, ESTIMATED, false, 30000L);
        assertFalse(reported.isEmpty());
        assertTrue("reported at " + reported.get(0), reported.get(0) >= PlaybackStallDetector.STALL_TIMEOUT_MS);
    }

    @Test
    public void unavailablePositionIsNotTakenForTheEnd() {
        // A player that cannot tell its position: -1 must not look like the last second of a short track
        final int shortDuration = 800;
        assertEquals(-1L, firstReportAt(now -> -1, now -> false, shortDuration, EXACT, 60000L));
    }

    @Test
    public void stallInTheMiddleOfATrackIsNotReported() {
        assertEquals(-1L, firstReportAt(now -> DURATION_MS / 2, AUDIO_ALWAYS_ACTIVE, DURATION_MS, EXACT, 60000L));
    }

    @Test
    public void stallWithUnknownDurationIsNotReported() {
        assertEquals(-1L, firstReportAt(now -> 30000, now -> false, -1, EXACT, 60000L));
    }

    @Test
    public void runningWithUnknownDurationIsNeverReported() {
        assertEquals(-1L, firstReportAt(playingFrom(DURATION_MS), now -> false, -1, EXACT, 60000L));
    }

    @Test
    public void sameEndIsNotReportedAgainRightAway() {
        // The caller is moving to the next track: no new report before the retry delay
        final List<Long> reported = reportTimes(new PlaybackStallDetector(), now -> DURATION_MS, now -> false, DURATION_MS, EXACT, true, 30000L);
        assertTrue(reported.size() >= 2);
        for (int i = 1; i < reported.size(); ++i) {
            assertTrue(reported.get(i) - reported.get(i - 1) >= PlaybackStallDetector.REPORT_RETRY_MS);
        }
    }

    @Test
    public void runningBeyondTheEndIsReportedAgainIfTheTrackDidNotChange() {
        final List<Long> reported = reportTimes(new PlaybackStallDetector(), playingFrom(DURATION_MS), AUDIO_ALWAYS_ACTIVE,
                DURATION_MS, EXACT, true, 15000L);
        assertEquals(2, reported.size());
        assertTrue(reported.get(1) - reported.get(0) >= PlaybackStallDetector.REPORT_RETRY_MS);
    }

    @Test
    public void newTrackAfterAReportIsWatchedAgain() {
        final PlaybackStallDetector detector = new PlaybackStallDetector();
        assertEquals(1, reportTimes(detector, playingFrom(DURATION_MS + 20000), AUDIO_ALWAYS_ACTIVE, DURATION_MS, EXACT, true, 3000L).size());
        // reportTimes() resets the detector, as the service does on a track change
        assertEquals(1, reportTimes(detector, playingFrom(DURATION_MS + 20000), AUDIO_ALWAYS_ACTIVE, DURATION_MS, EXACT, true, 3000L).size());
    }

    @Test
    public void resetRestartsTheTimeouts() {
        final PlaybackStallDetector detector = new PlaybackStallDetector();
        final int atEnd = DURATION_MS - 500;
        detector.reset(0L);
        assertFalse(detector.isStalledAtEnd(atEnd, DURATION_MS, EXACT, false, true, 250L));
        assertFalse(detector.isStalledAtEnd(atEnd, DURATION_MS, EXACT, false, true, 900L));
        // New track, playback restarted or seek before the timeout: without the reset, the next check would report the end
        detector.reset(1000L);
        assertFalse(detector.isStalledAtEnd(atEnd, DURATION_MS, EXACT, false, true, 250L + PlaybackStallDetector.AUDIO_STOPPED_TIMEOUT_MS));
        assertFalse(detector.isStalledAtEnd(atEnd, DURATION_MS, EXACT, false, true, 1000L + PlaybackStallDetector.AUDIO_STOPPED_TIMEOUT_MS - 1L));
    }

    @Test
    public void checksAreMoreFrequentCloseToTheEnd() {
        assertEquals(PlaybackStallDetector.CHECK_PERIOD_MS, PlaybackStallDetector.checkPeriodMs(0, DURATION_MS));
        assertEquals(PlaybackStallDetector.CHECK_PERIOD_MS,
                PlaybackStallDetector.checkPeriodMs(DURATION_MS - PlaybackStallDetector.CHECK_AT_END_WINDOW_MS - 1, DURATION_MS));
        assertEquals(PlaybackStallDetector.CHECK_PERIOD_AT_END_MS,
                PlaybackStallDetector.checkPeriodMs(DURATION_MS - PlaybackStallDetector.CHECK_AT_END_WINDOW_MS, DURATION_MS));
        assertEquals(PlaybackStallDetector.CHECK_PERIOD_AT_END_MS, PlaybackStallDetector.checkPeriodMs(DURATION_MS + 60000, DURATION_MS));
        // Unknown duration: the end is never detected, no need to check more often
        assertEquals(PlaybackStallDetector.CHECK_PERIOD_MS, PlaybackStallDetector.checkPeriodMs(60000, -1));
    }

    @Test
    public void regularChecksCannotJumpOverTheFrequentCheckWindow() {
        // A playing position moves by one regular period between two checks: at least one check falls in the window
        // before the last part of the track, so that the last part and beyond are checked frequently
        assertTrue(PlaybackStallDetector.CHECK_AT_END_WINDOW_MS - PlaybackStallDetector.AT_END_MS >= PlaybackStallDetector.CHECK_PERIOD_MS);
    }

    @Test
    public void durationIsExactForTheFormatsThatStoreIt() {
        assertTrue(PlaybackStallDetector.isDurationExact("/storage/emulated/0/Music/Album/01 Track.flac"));
        assertTrue(PlaybackStallDetector.isDurationExact("/storage/emulated/0/Music/01 Track.FLAC"));
        assertTrue(PlaybackStallDetector.isDurationExact("/sdcard/a.m4a"));
        assertTrue(PlaybackStallDetector.isDurationExact("/sdcard/a.ogg"));
        assertTrue(PlaybackStallDetector.isDurationExact("/sdcard/a.opus"));
        assertTrue(PlaybackStallDetector.isDurationExact("/sdcard/a.wav"));
    }

    @Test
    public void durationIsEstimatedOtherwise() {
        // MP3: estimated from the bitrate of the first frame when there is no VBR header
        assertFalse(PlaybackStallDetector.isDurationExact("/sdcard/a.mp3"));
        assertFalse(PlaybackStallDetector.isDurationExact("/sdcard/a.MP3"));
        assertFalse(PlaybackStallDetector.isDurationExact("/sdcard/flac/track"));
        assertFalse(PlaybackStallDetector.isDurationExact("/sdcard/album.flac/track"));
        assertFalse(PlaybackStallDetector.isDurationExact("/sdcard/track."));
        assertFalse(PlaybackStallDetector.isDurationExact(""));
        assertFalse(PlaybackStallDetector.isDurationExact(null));
    }
}
