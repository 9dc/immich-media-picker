package io.github.immichmediapicker.data

import android.database.Cursor
import android.os.Bundle
import android.os.CancellationSignal
import io.github.immichmediapicker.provider.ImmichCloudMediaProvider
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
class PickerProviderTest {
    private val server = MockWebServer()
    private lateinit var provider: ImmichCloudMediaProvider
    private val signal = CancellationSignal()
    private val assets = """{"assets":{"items":[{"id":"photo","type":"IMAGE","originalMimeType":"image/jpeg"}]}}"""

    @Before
    fun setup() {
        ImmichRepository::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
        server.start()
        // Seed the decrypted connection without requiring a hardware-backed Android Keystore.
        val repository = ImmichRepository.get(RuntimeEnvironment.getApplication())
        val credentials = ImmichRepository::class.java.getDeclaredField("credentials")
            .apply { isAccessible = true }.get(repository)
        CredentialStore::class.java.getDeclaredField("cached").apply { isAccessible = true }
            .set(credentials, ImmichConfig(server.url("/").toString(), "key", "id", "user", "3"))
        provider = Robolectric.setupContentProvider(ImmichCloudMediaProvider::class.java, "test.cloudmedia")
    }

    @After
    fun shutdown() = server.shutdown()

    private fun Cursor.ids() = use { buildList { while (moveToNext()) add(getString(0)) } }

    @Test
    fun albumsSurviveTimelineFailure() {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody(
            """[{"id":"a","albumName":"Trips","assetCount":2,"albumThumbnailAssetId":"photo"}]""",
        ))
        provider.onQueryMedia(Bundle()).close()
        assertEquals(listOf("a"), provider.onQueryAlbums(Bundle()).ids())
    }

    @Test
    fun suggestionsFindPeopleBeyondFirstFilteredPage() {
        server.enqueue(MockResponse().setBody("""{"hasNextPage":true,"people":[{"id":"1","name":"Ada"}]}"""))
        server.enqueue(MockResponse().setBody("""[{"id":"2","name":"Bob"}]"""))
        assertEquals(listOf("immich:people"), provider.onQueryMediaCategories(null, Bundle(), signal).ids())
        assertEquals(listOf("person:1"), provider.onQueryMediaSets("immich:people", Bundle(), signal).ids())
        assertEquals(listOf("person:2"), provider.onQuerySearchSuggestions("Bob", Bundle(), signal).ids())
    }

    @Test
    fun smartSearchFailureDoesNotBlockFaceSearch() {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody(assets))
        provider.onSearchMedia("dog", Bundle(), signal).close()
        assertEquals(listOf("photo"), provider.onSearchMedia("person:2", "Bob", Bundle(), signal).ids())
    }

    @Test
    fun smartSearchReturnsMedia() {
        server.enqueue(MockResponse().setBody(assets))
        assertEquals(listOf("photo"), provider.onSearchMedia("dog", Bundle(), signal).ids())
    }

    @Test
    fun smartSearchSurvivesPersonQueryFailure() {
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody(assets))
        provider.onQueryMediaInMediaSet("person:2", Bundle(), signal).close()
        assertEquals(listOf("photo"), provider.onSearchMedia("dog", Bundle(), signal).ids())
    }

    @Test
    fun completedMultiPageTrashPollKeepsCollectionId() {
        val context = RuntimeEnvironment.getApplication()
        val state = SyncStateStore(context)
        val now = System.currentTimeMillis()
        state.enableFallback(now, now + 60_000)
        val repository = ImmichRepository.get(context)
        val before = repository.collectionId()
        server.enqueue(MockResponse().setBody("""{"assets":{"items":[]}}"""))
        server.enqueue(MockResponse().setBody("""{"assets":{"items":[{"id":"a"}],"nextPage":"2"}}"""))
        server.enqueue(MockResponse().setBody("""{"assets":{"items":[{"id":"b"}],"nextPage":null}}"""))
        repository.pollChanges()
        assertEquals(before, repository.collectionId())
        assertEquals(setOf("a", "b"), repository.deletedSince(1).toSet())
    }
}
