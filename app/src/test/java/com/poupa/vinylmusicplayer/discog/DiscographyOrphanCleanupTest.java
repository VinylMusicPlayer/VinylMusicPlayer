package com.poupa.vinylmusicplayer.discog;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class DiscographyOrphanCleanupTest {
    @Test
    public void orphansAreCleanedOnlyWhenTheLibraryIsComplete() {
        assertTrue(Discography.isOrphanCleanupAllowed(MemCache.ConsistencyState.OK));
    }

    @Test
    public void noCleanupBeforeTheLibraryIsLoaded() {
        // App started by Android Auto (or a media button, a widget) before the library is loaded:
        // all the songs would look removed, and the whole history would be wiped
        assertFalse(Discography.isOrphanCleanupAllowed(MemCache.ConsistencyState.UNINITIALIZED));
    }

    @Test
    public void noCleanupWhileTheLibraryIsBeingFilled() {
        assertFalse(Discography.isOrphanCleanupAllowed(MemCache.ConsistencyState.REFRESHING));
        assertFalse(Discography.isOrphanCleanupAllowed(MemCache.ConsistencyState.RESETTING));
    }
}
