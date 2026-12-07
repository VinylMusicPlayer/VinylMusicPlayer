package com.poupa.vinylmusicplayer.discog;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.VisibleForTesting;
import androidx.core.content.ContextCompat;

import com.poupa.vinylmusicplayer.App;
import com.poupa.vinylmusicplayer.discog.tagging.TagExtractor;
import com.poupa.vinylmusicplayer.interfaces.MusicServiceEventListener;
import com.poupa.vinylmusicplayer.model.Album;
import com.poupa.vinylmusicplayer.model.Artist;
import com.poupa.vinylmusicplayer.model.Genre;
import com.poupa.vinylmusicplayer.model.Song;
import com.poupa.vinylmusicplayer.provider.BlacklistStore;
import com.poupa.vinylmusicplayer.sort.SongSortOrder;
import com.poupa.vinylmusicplayer.ui.activities.base.AbsMusicServiceActivity;
import com.poupa.vinylmusicplayer.util.FileUtil;
import com.poupa.vinylmusicplayer.util.PreferenceUtil;
import com.poupa.vinylmusicplayer.util.StringUtil;

import org.jaudiotagger.tag.reference.GenreTypes;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * @author SC (soncaokim)
 */

public class Discography implements MusicServiceEventListener {
    // TODO wrap this inside the MemCache class
    private final DB database = new DB();
    private final MemCache cache = new MemCache();

    // The library must be usable without any activity: the app can be started by Android Auto,
    // a media button or a widget, in which case only the MusicService is running.
    // Hence the delayed tasks and the change notifications go through this main thread handler,
    // and not through the handlers of the attached activities.
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<AbsMusicServiceActivity> attachedActivities = new HashSet<>(); // accessed on the main thread only
    private static final String TASK_QUEUE_COALESCENCE_TOKEN = "Discography.triggerSyncWithMediaStore";
    private final Collection<Runnable> changedListeners = new LinkedList<>(); // guarded by itself

    // TODO This is not a singleton and should not be declared as such
    @NonNull
    public static Discography getInstance() {
        return App.getDiscography();
    }

    public void addActivity(@NonNull final AbsMusicServiceActivity activity) {
        if (attachedActivities.add(activity)) {
            activity.addMusicServiceEventListener(this);

            if (loadFromDatabaseIfNeeded()) {
                triggerSyncWithMediaStore(false);
            }
        }
    }

    public void removeActivity(@NonNull final AbsMusicServiceActivity activity) {
        if (attachedActivities.remove(activity)) {
            activity.removeMusicServiceEventListener(this);
            // A pending (delayed) sync is kept: it belongs to the Discography, and can run without UI
        }
    }

    /**
     * Load the library from the app database, if not done yet in this process.
     * Must be called on the main thread, before using the library (the MusicService does it in its onCreate,
     * so that the queue restoration and the Android Auto browsing see the songs).
     *
     * @return true if the library has been loaded by this call
     */
    public boolean loadFromDatabaseIfNeeded() {
        if (getCacheState() != MemCache.ConsistencyState.UNINITIALIZED) {return false;}

        // IO intensive, may take time depending on the library size
        fetchAllSongs();
        return true;
    }

    /**
     * To be called by the MusicService when the MediaStore content changes.
     * The attached activities already forward this event (see {@link #onMediaStoreChanged()}),
     * so this matters only when there is none, e.g. when the app has been started by Android Auto.
     */
    public void onMediaStoreChangedFromService() {
        // attachedActivities is accessed on the main thread only, the caller may be on a worker thread
        mainHandler.post(() -> {
            if (attachedActivities.isEmpty()) {
                triggerSyncWithMediaStore(false);
            }
        });
    }

    void setCacheState(final MemCache.ConsistencyState value) {
        synchronized (cache) {
            cache.consistencyState = value;
        }
    }

    private MemCache.ConsistencyState getCacheState() {
        synchronized (cache) {
            return cache.consistencyState;
        }
    }

    @NonNull
    private Song getOrAddSong(@NonNull final Song song, @NonNull final SyncWithMediaStoreAsyncTask.Progress progress) {
        synchronized (cache) {
            final Song discogSong = getSong(song.id);
            boolean existsAndObsolete = false;
            if (!discogSong.equals(Song.EMPTY_SONG)) {
                final BiPredicate<Song, Song> isMetadataObsolete = (final @NonNull Song incomingSong, final @NonNull Song cachedSong) -> {
                    if (incomingSong.dateAdded != cachedSong.dateAdded) return true;
                    if (incomingSong.dateModified != cachedSong.dateModified) return true;
                    return (!incomingSong.data.equals(cachedSong.data));
                };

                existsAndObsolete = isMetadataObsolete.test(song, discogSong);
                if (existsAndObsolete) {
                    removeSongById(song.id);
                } else {
                    return discogSong;
                }
            }

            addSong(song, false);
            if (existsAndObsolete) {++ progress.updated;}
            else {++ progress.added;}

            return song;
        }
    }

    @NonNull
    public Song getSong(long songId) {
        synchronized (cache) {
            Song song = cache.songsById.get(songId);
            return song == null ? Song.EMPTY_SONG : song;
        }
    }

    @NonNull
    public ArrayList<Song> getSongsFromIdsAndCleanupOrphans(@NonNull ArrayList<Long> songIds, @Nullable Consumer<ArrayList<Long>> orphanIdsCleaner) {
        ArrayList<Long> orphanSongIds = new ArrayList<>();
        ArrayList<Song> songs = new ArrayList<>();

        synchronized (cache) {
            for (Long id : songIds) {
                Song song = cache.songsById.get(id);
                if (song != null) {
                    songs.add(song);
                } else if (orphanIdsCleaner != null) {
                    orphanSongIds.add(id);
                }
            }
        }

        if ((orphanIdsCleaner != null) && isOrphanCleanupAllowed(getCacheState())) {
            orphanIdsCleaner.accept(orphanSongIds);
        }
        return songs;
    }

    /**
     * Whether songs missing from the cache can be considered as removed from the library.
     * This is true only once the cache is complete. Before (not loaded yet, being loaded, being reset or synced),
     * correct and existing songs may be missing from the cache, and would be wrongly cleaned
     * from the auxiliary DBs (history, queue, etc) - e.g. the whole history when the app was started by Android Auto.
     */
    @VisibleForTesting
    static boolean isOrphanCleanupAllowed(@NonNull final MemCache.ConsistencyState cacheState) {
        return cacheState == MemCache.ConsistencyState.OK;
    }

    @NonNull
    public Song getSongByPath(@NonNull final String path) {
        synchronized (cache) {
            Song matchingSong = Song.EMPTY_SONG;

            for (Song song : cache.songsById.values()) {
                if (song.data.equals(path)) {
                    matchingSong = song;
                    break;
                }
            }
            return matchingSong;
        }
    }

    @NonNull
    public ArrayList<Song> getAllSongs(@Nullable Comparator<Song> sortOrder) {
        synchronized (cache) {
            // Make a copy here, to avoid error while the caller is iterating on the result
            ArrayList<Song> copy = new ArrayList<>(cache.songsById.values());

            // Perform sort inside the critical section, to avoid data race
            // (artist or album being modified while sorting)
            if (sortOrder != null) {Collections.sort(copy, sortOrder);}

            return copy;
        }
    }

    @NonNull
    public Map<Long, Song> getAllSongsById() {
        synchronized (cache) {
            // Make a copy here, to avoid error while the caller is iterating on the result
            return new HashMap<>(cache.songsById);
        }
    }

    @Nullable
    public Artist getArtist(long artistId) {
        synchronized (cache) {
            return cache.artistsById.get(artistId);
        }
    }

    @Nullable
    public Artist getArtistByName(String artistName) {
        synchronized (cache) {
            return cache.artistsByName.get(artistName);
        }
    }

    @NonNull
    public ArrayList<Artist> getAllArtists(@NonNull Comparator<Artist> sortOrder) {
        synchronized (cache) {
            // Make a copy here, to avoid error while the caller is iterating on the result
            ArrayList<Artist> copy = new ArrayList<>(cache.artistsById.values());

            // Perform sort inside the critical section, to avoid data race
            // (artist or album being modified while sorting)
            Collections.sort(copy, sortOrder);
            return copy;
        }
    }

    @Nullable
    public Album getAlbum(long albumId) {
        synchronized (cache) {
            Map<Long, MemCache.AlbumSlice> albumsByArtist = cache.albumsByAlbumIdAndArtistId.get(albumId);
            if (albumsByArtist == null) return null;
            return mergeFullAlbum(albumsByArtist.values());
        }
    }

    @NonNull
    public ArrayList<Album> getAllAlbums(@NonNull Comparator<? super Album> sortOrder) {
        synchronized (cache) {
            ArrayList<Album> fullAlbums = new ArrayList<>();
            for (Map<Long, MemCache.AlbumSlice> albumsByArtist : cache.albumsByAlbumIdAndArtistId.values()) {
                fullAlbums.add(mergeFullAlbum(albumsByArtist.values()));
            }

            // Perform sort inside the critical section, to avoid data race
            // (artist or album being modified while sorting)
            Collections.sort(fullAlbums, sortOrder);

            return fullAlbums;
        }
    }

    @NonNull
    private static Album mergeFullAlbum(@NonNull Iterable<? extends MemCache.AlbumSlice> albumParts) {
        Album fullAlbum = new Album();
        for (Album fragment : albumParts) {
            for (Song song : fragment.songs) {
                if (fullAlbum.songs.contains(song)) continue;
                fullAlbum.songs.add(song);
            }
        }
        // Maintain sorted album after merge
        Collections.sort(fullAlbum.songs, SongSortOrder.BY_DISC_TRACK);
        return fullAlbum;
    }

    @NonNull
    public ArrayList<Genre> getAllGenres(@NonNull Comparator<? super Genre> sortOrder) {
        synchronized (cache) {
            // Make a copy here, to avoid error while the caller is iterating on the result
            ArrayList<Genre> copy = new ArrayList<>(cache.genresByName.values());

            // Perform sort inside the critical section, to avoid data race
            // (artist or album being modified while sorting)
            Collections.sort(copy, sortOrder);

            return copy;
        }
    }

    @Nullable
    public ArrayList<Song> getSongsForGenre(long genreId, @NonNull Comparator<? super Song> sortOrder) {
        synchronized (cache) {
            ArrayList<Song> songs = cache.songsByGenreId.get(genreId);
            if (songs == null) {return null;}

            ArrayList<Song> copy = new ArrayList<>(songs);

            // Perform sort inside the critical section, to avoid data race
            // (artist or album being modified while sorting)
            Collections.sort(copy, sortOrder);

            return copy;
        }
    }

    public float getMaxReplayGain() {
        return cache.getMaxReplayGain();
    }

    private void addSong(@NonNull Song song, boolean cacheOnly) {
        synchronized (cache) {
            // Race condition check: If the song has been added -> skip
            if (cache.songsById.containsKey(song.id)) {
                return;
            }

            if (!cacheOnly) {
                TagExtractor.extractTags(song);
            }

            Consumer<List<String>> normNames = (@NonNull List<String> names) -> {
                List<String> normalized = new ArrayList<>();
                for (String name : names) {
                    normalized.add(StringUtil.unicodeNormalize(name));
                }
                names.clear(); names.addAll(normalized);
            };
            normNames.accept(song.albumArtistNames);
            normNames.accept(song.artistNames);
            song.albumName = StringUtil.unicodeNormalize(song.albumName);
            song.title = StringUtil.unicodeNormalize(song.title);
            normNames.accept(song.genres);

            // Replace genre numerical ID3v1 values by textual ones
            List<String> normalizedGenres = new ArrayList<>(song.genres.size());
            for (String genre : song.genres) {
                try {
                    int genreId = Integer.parseInt(genre);
                    String genreName = GenreTypes.getInstanceOf().getValueForId(genreId);
                    if (genreName != null) {
                        normalizedGenres.add(genreName);
                    }
                } catch (NumberFormatException ignored) {
                    normalizedGenres.add(genre);
                }
            }
            song.genres = normalizedGenres;

            cache.addSong(song);

            if (!cacheOnly) {
                database.addSong(song);
            }

            notifyDiscographyChanged();
        }
    }

    public void triggerSyncWithMediaStore(boolean reset) {
        // The sync task has to be started on the main thread
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post(() -> triggerSyncWithMediaStore(reset));
            return;
        }

        // Without the read permission, the MediaStore appears empty: syncing would drop the whole library
        // (and then the history, etc). The sync is triggered again once the permission is granted
        // (see AbsMusicServiceActivity.onHasPermissionsChanged)
        if (!canReadMediaStore(App.getInstance().getApplicationContext())) {return;}

        if (getCacheState() != MemCache.ConsistencyState.OK) {
            // Prevent reentrance - delay to later
            final long DELAY = 500L;
            mainHandler.removeCallbacksAndMessages(TASK_QUEUE_COALESCENCE_TOKEN);
            // postAtTime with a token is available on all API levels, unlike postDelayed with a token (API 28)
            mainHandler.postAtTime(() -> triggerSyncWithMediaStore(reset), TASK_QUEUE_COALESCENCE_TOKEN, SystemClock.uptimeMillis() + DELAY);
        } else {
            // An attached activity, if any, is used to show the progress. Without one, the sync runs silently
            final AbsMusicServiceActivity activity = attachedActivities.isEmpty() ? null : attachedActivities.iterator().next();
            (new SyncWithMediaStoreAsyncTask(activity, this, reset)).execute();
        }
    }

    private static boolean canReadMediaStore(@NonNull final Context context) {
        final String permission = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                ? Manifest.permission.READ_MEDIA_AUDIO
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED;
    }

    SyncWithMediaStoreAsyncTask.Progress syncWithMediaStore(@NonNull final Consumer<SyncWithMediaStoreAsyncTask.Progress> progressUpdater) {
        final Context context = App.getInstance().getApplicationContext();

        // Zombies are tracks that are removed but still indexed by MediaStore
        final Predicate<Song> isZombie = (s) -> !(new File(s.data)).exists();

        // Whitelist
        final File startDirectory = PreferenceUtil.getInstance().getStartDirectory();
        final String startPath = FileUtil.safeGetCanonicalPath(startDirectory);
        final Predicate<Song> isNotWhiteListed = (s) -> {
            if (PreferenceUtil.getInstance().getWhitelistEnabled()) {
                return !s.data.startsWith(startPath);
            }
            return false;
        };

        // Blacklist
        final ArrayList<String> blackListedPaths = BlacklistStore.getInstance(context).getPaths();
        final Predicate<Song> isBlackListed = (s) -> {
            for (final String path : blackListedPaths) {
                if (s.data.startsWith(path)) return true;
            }
            return false;
        };

        final SyncWithMediaStoreAsyncTask.Progress counters = new SyncWithMediaStoreAsyncTask.Progress();
        final ArrayList<Song> alienSongs = MediaStoreBridge.getAllSongs(context);
        final Set<Long> importedSongIds = new HashSet<>();
        for (final Song song : alienSongs) {
            if (isNotWhiteListed.test(song)) continue;
            if (isBlackListed.test(song)) continue;
            if (isZombie.test(song)) continue;

            final Song matchedSong = getOrAddSong(song, counters);
            importedSongIds.add(matchedSong.id);

            progressUpdater.accept(counters);
        }

        synchronized (cache) {
            // Clean orphan songs (removed from MediaStore)
            final Set<Long> cacheSongsId = new HashSet<>(cache.songsById.keySet()); // make a copy
            cacheSongsId.removeAll(importedSongIds);
            removeSongsById(cacheSongsId);

            counters.removed = cacheSongsId.size();
        }

        return counters;
    }

    @Override
    public void onServiceConnected() {}

    @Override
    public void onServiceDisconnected() {}

    @Override
    public void onQueueChanged() {}

    @Override
    public void onPlayingMetaChanged() {}

    @Override
    public void onPlayStateChanged() {}

    @Override
    public void onRepeatModeChanged() {}

    @Override
    public void onShuffleModeChanged() {}

    @Override
    public void onMediaStoreChanged() {
        triggerSyncWithMediaStore(false);
    }

    public void addChangedListener(Runnable listener) {
        synchronized (changedListeners) {
            changedListeners.add(listener);
        }
    }

    public void removeChangedListener(Runnable listener) {
        synchronized (changedListeners) {
            mainHandler.removeCallbacks(listener);
            changedListeners.remove(listener);
        }
    }

    private void notifyDiscographyChanged() {
        // Notify the listeners (UI, MusicService for the queue and Android Auto) to reload their content.
        // Since this can be called from a background thread, make it safe by wrapping as an event to main thread.
        // Post as much 1 event per a coalescence period
        final long COALESCENCE_DELAY = 200L;
        synchronized (changedListeners) {
            for (final Runnable listener : changedListeners) {
                mainHandler.removeCallbacks(listener);
                mainHandler.postDelayed(listener, COALESCENCE_DELAY);
            }
        }
    }

    public void removeSongByPath(@NonNull String... paths) {
        synchronized (cache) {
            ArrayList<Long> matchingSongIds = new ArrayList<>();
            for (String path : paths) {
                for (Song song : cache.songsById.values()) {
                    if (song.data.equals(path)) {
                        matchingSongIds.add(song.id);
                        break;
                    }
                }
            }
            removeSongsById(matchingSongIds);
        }
    }

    private void removeSongById(final long songId) {
        removeSongsById(List.of(songId));
    }

    private void removeSongsById(@NonNull final Collection<Long> songIds) {
        if (songIds.isEmpty()) return;

        for (final long songId : songIds) {
            cache.removeSongById(songId);
            database.removeSongById(songId);
        }
        notifyDiscographyChanged();
    }

    void clear() {
        database.clear();
        cache.clear();
    }

    private void fetchAllSongs() {
        setCacheState(MemCache.ConsistencyState.REFRESHING);

        Collection<Song> songs = database.fetchAllSongs();
        for (Song song : songs) {
            addSong(song, true);
        }

        setCacheState(MemCache.ConsistencyState.OK);
    }
}
