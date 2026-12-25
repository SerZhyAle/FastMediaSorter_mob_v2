package com.sza.fastmediasorter.domain.usecase

import com.sza.fastmediasorter.data.local.db.FavoritesEntity
import com.sza.fastmediasorter.domain.model.SOURCE_ID_LOCAL
import com.sza.fastmediasorter.domain.model.SOURCE_ID_NETWORK
import com.sza.fastmediasorter.domain.model.SOURCE_ID_STREAM
import com.sza.fastmediasorter.domain.model.SOURCE_ID_VOICE_NOTE
import com.sza.fastmediasorter.domain.model.SyntheticResourceIds
import com.sza.fastmediasorter.domain.model.WearFavoriteDeltaItem
import com.sza.fastmediasorter.domain.model.WearFavoritesDeltaPayload
import com.sza.fastmediasorter.testing.fakes.FakeFavoritesRepository
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ApplyWatchFavoritesDeltaUseCaseTest {

    private lateinit var repo: FakeFavoritesRepository
    private lateinit var useCase: ApplyWatchFavoritesDeltaUseCase
    private val streamStar = mockk<ApplyWatchStreamStarUseCase>(relaxed = true)

    @Before
    fun setup() {
        repo = FakeFavoritesRepository()
        useCase = ApplyWatchFavoritesDeltaUseCase(repo, streamStar)
    }

    private fun item(path: String, isFav: Boolean) =
        WearFavoriteDeltaItem(sourceId = "s", filePath = path, isFavorite = isFav, changedAt = 123L)

    @Test
    fun `favorite item is added with derived display name`() = runTest {
        useCase(WearFavoritesDeltaPayload(listOf(item("/x/song.mp3", isFav = true))))

        assertEquals(1, repo.addedFavorites.size)
        val added = repo.addedFavorites.first()
        assertEquals("/x/song.mp3", added.uri)
        assertEquals("song.mp3", added.displayName)
        assertEquals(123L, added.dateModified)
    }

    @Test
    fun `unfavorite item is removed`() = runTest {
        repo.setFavorites(
            listOf(
                FavoritesEntity(
                    uri = "/x/song.mp3",
                    resourceId = 0L,
                    displayName = "song.mp3",
                    mediaType = 0,
                    size = 0L,
                    lastKnownPath = "/x/song.mp3",
                    dateModified = 0L
                )
            )
        )

        useCase(WearFavoritesDeltaPayload(listOf(item("/x/song.mp3", isFav = false))))

        assertEquals(listOf("/x/song.mp3"), repo.removedUris)
    }

    @Test
    fun `mixed batch adds and removes per item flag`() = runTest {
        useCase(
            WearFavoritesDeltaPayload(
                listOf(item("/a.mp3", isFav = true), item("/b.mp3", isFav = false))
            )
        )

        assertTrue(repo.addedFavorites.any { it.uri == "/a.mp3" })
        assertEquals(listOf("/b.mp3"), repo.removedUris)
    }

    @Test
    fun `stream heart becomes a stream star and no file favorite`() = runTest {
        val url = "https://host.tv/one"
        useCase(
            WearFavoritesDeltaPayload(
                listOf(WearFavoriteDeltaItem(SOURCE_ID_STREAM, url, isFavorite = true, changedAt = 1L))
            )
        )

        coVerify(exactly = 1) { streamStar(url, true) }
        assertTrue(repo.addedFavorites.isEmpty())
    }

    @Test
    fun `empty payload performs no operations`() = runTest {
        useCase(WearFavoritesDeltaPayload(emptyList()))
        assertTrue(repo.addedFavorites.isEmpty())
        assertFalse(repo.removedUris.any())
    }

    @Test
    fun `watch-held item is neither added nor allowed to delete a phone favorite`() = runTest {
        val watchUri = "content://media/external/images/media/185"
        repo.setFavorites(
            listOf(
                FavoritesEntity(
                    uri = watchUri,
                    resourceId = 7L,
                    displayName = "holiday.png",
                    mediaType = 1,
                    size = 4096L,
                    lastKnownPath = watchUri,
                    dateModified = 0L
                )
            )
        )

        useCase(
            WearFavoritesDeltaPayload(
                listOf(
                    WearFavoriteDeltaItem(SOURCE_ID_LOCAL, watchUri, isFavorite = false, changedAt = 1L),
                    WearFavoriteDeltaItem(
                        SOURCE_ID_VOICE_NOTE,
                        "content://media/external/audio/media/219",
                        isFavorite = true,
                        changedAt = 1L
                    )
                )
            )
        )

        // S3161: the watch's MediaStore address is not the phone's - the row it names here belongs to
        // a phone file the owner marked, and unmarking on the watch must not reach it.
        assertTrue(repo.removedUris.isEmpty())
        assertTrue(repo.addedFavorites.isEmpty())
        assertEquals("holiday.png", repo.favorites.single().displayName)
    }

    @Test
    fun `network sourced item is still applied`() = runTest {
        useCase(
            WearFavoritesDeltaPayload(
                listOf(
                    WearFavoriteDeltaItem(
                        SOURCE_ID_NETWORK,
                        "smb://nas/music/track.mp3",
                        isFavorite = true,
                        changedAt = 5L
                    )
                )
            )
        )

        assertEquals("smb://nas/music/track.mp3", repo.addedFavorites.single().uri)
    }

    @Test
    fun `delta preserves an existing STREAM favorite and still adds a new file favorite`() = runTest {
        val streamUri = "https://cdn.example/live/master.m3u8"
        repo.setFavorites(
            listOf(
                FavoritesEntity(
                    uri = streamUri,
                    resourceId = SyntheticResourceIds.STREAM,
                    displayName = "Cool News Channel",
                    mediaType = 0,
                    size = 0L,
                    lastKnownPath = streamUri,
                    dateModified = 0L,
                    kind = FavoritesEntity.KIND_STREAM,
                    streamMediaKind = "VIDEO"
                )
            )
        )

        useCase(
            WearFavoritesDeltaPayload(
                listOf(
                    item(streamUri, isFav = true), // already a STREAM favorite: must NOT be clobbered
                    item("/music/track.mp3", isFav = true) // genuinely new file: must still be added
                )
            )
        )

        // S0932: the pre-existing STREAM row keeps its channel name, synthetic resource id and kind -
        // the watch delta must never downgrade it to a mis-titled generic file favorite.
        assertTrue(repo.addedFavorites.none { it.uri == streamUri })
        val stream = repo.favorites.single { it.uri == streamUri }
        assertEquals("Cool News Channel", stream.displayName)
        assertEquals(SyntheticResourceIds.STREAM, stream.resourceId)
        assertEquals(FavoritesEntity.KIND_STREAM, stream.kind)
        assertEquals("VIDEO", stream.streamMediaKind)

        // A brand-new file favorite the watch introduced is still materialized.
        assertTrue(repo.addedFavorites.any { it.uri == "/music/track.mp3" })
        assertEquals("track.mp3", repo.favorites.single { it.uri == "/music/track.mp3" }.displayName)
    }
}
