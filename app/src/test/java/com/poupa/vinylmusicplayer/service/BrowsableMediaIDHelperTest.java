package com.poupa.vinylmusicplayer.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class BrowsableMediaIDHelperTest {
    @Test
    public void artistShuffleIdCarriesTheArtistId() {
        final String mediaId = BrowsableMediaIDHelper.createMediaID("42", BrowsableMediaIDHelper.MEDIA_ID_ARTIST_SHUFFLE);
        assertEquals(BrowsableMediaIDHelper.MEDIA_ID_ARTIST_SHUFFLE, BrowsableMediaIDHelper.extractCategory(mediaId));
        assertEquals("42", BrowsableMediaIDHelper.extractMusicID(mediaId));
    }

    @Test
    public void artistShuffleIsNotMistakenForAnotherCategory() {
        // MediaSessionCallback.onPlayFromMediaId matches the categories by prefix
        final String[] otherCategories = {
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_ARTIST,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_ALBUM,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_PLAYLIST,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_SHUFFLE,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_QUEUE,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_LAST_ADDED,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_HISTORY,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_NOT_RECENTLY_PLAYED,
                BrowsableMediaIDHelper.MEDIA_ID_MUSICS_BY_TOP_TRACKS,
        };
        for (final String other : otherCategories) {
            assertFalse(other, BrowsableMediaIDHelper.MEDIA_ID_ARTIST_SHUFFLE.startsWith(other));
            assertFalse(other, other.startsWith(BrowsableMediaIDHelper.MEDIA_ID_ARTIST_SHUFFLE));
        }
    }
}
