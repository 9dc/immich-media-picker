package io.github.immichmediapicker.data

import android.os.CancellationSignal
import android.os.OperationCanceledException
import io.github.immichmediapicker.BuildConfig
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

class ImmichApi {
    private val client = OkHttpClient.Builder()
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val auth = request.tag(ImmichRequestAuth::class.java)
            val authenticated = request.newBuilder().removeHeader("x-api-key").apply {
                if (auth != null && request.url.hasSameOrigin(auth.origin)) {
                    header("x-api-key", auth.apiKey)
                }
            }.build()
            chain.proceed(authenticated)
        }
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    fun probe(serverUrlInput: String, apiKeyInput: String): Pair<String, ConnectionInfo> {
        val serverUrl = ImmichUrl.normalize(serverUrlInput)
        val apiKey = apiKeyInput.trim()
        require(apiKey.isNotEmpty()) { "Enter an Immich API key" }
        val temporary = ImmichConfig(serverUrl, apiKey, "", "", "")
        val versionJson = executeJson(
            Request.Builder().url(ImmichUrl.endpoint(temporary.apiBaseUrl, "server", "version")).get(),
            temporary,
        )
        val userJson = executeJson(
            Request.Builder().url(ImmichUrl.endpoint(temporary.apiBaseUrl, "users", "me")).get(),
            temporary,
        )
        return serverUrl to ImmichJson.parseConnection(userJson, versionJson)
    }

    fun assets(
        config: ImmichConfig,
        pageToken: String?,
        pageSize: Int,
        albumId: String? = null,
        personId: String? = null,
        assetType: String? = null,
        updatedAfterMillis: Long? = null,
        timeoutSeconds: Long = ASSET_QUERY_TIMEOUT_SECONDS,
        cancellationSignal: CancellationSignal? = null,
    ): Page<ImmichAsset> {
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val size = pageSize.coerceIn(1, 1_000)
        val body = JSONObject()
            .put("page", page)
            .put("size", size)
            .put("order", "desc")
            .put("withExif", true)
        if (albumId != null) body.put("albumIds", JSONArray().put(albumId))
        if (personId != null) body.put("personIds", JSONArray().put(personId))
        if (assetType != null) body.put("type", assetType)
        if (updatedAfterMillis != null) body.put("updatedAfter", isoInstant(updatedAfterMillis))
        val json = executeJson(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.apiBaseUrl, "search", "metadata"))
                .post(body.toString().jsonBody()),
            config,
            timeoutSeconds = timeoutSeconds,
            cancellationSignal = cancellationSignal,
        )
        return ImmichJson.parseAssetPage(json, page, size)
    }

    /**
     * Checks whether any assets were created or modified since [sinceMillis]. Returns the server's
     * HTTP Date timestamp when available so the next checkpoint tracks server clock time rather
     * than phone clock time.
     */
    fun assetsChangedSince(
        config: ImmichConfig,
        sinceMillis: Long,
        pageSize: Int,
    ): DeltaAssetsProbe {
        val response = deltaQuery(config, pageSize, null) { it.put("updatedAfter", isoInstant(sinceMillis)) }
        return DeltaAssetsProbe(
            page = ImmichJson.parseAssetPage(response.body, 1, pageSize),
            serverTimeMillis = response.serverTimeMillis,
        )
    }

    /**
     * Ids of assets moved to the trash since [sinceMillis]. Assets deleted outright, bypassing the
     * trash, are not reported by any key-accessible endpoint and need a full collection rebuild.
     */
    fun assetIdsTrashedSince(
        config: ImmichConfig,
        sinceMillis: Long,
        pageSize: Int,
        pageToken: String?,
    ): Page<String> {
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val response = deltaQuery(config, pageSize, pageToken) {
            it.put("trashedAfter", isoInstant(sinceMillis)).put("withDeleted", true)
        }
        return ImmichJson.parseAssetIdPage(response.body, page, pageSize)
    }

    private fun deltaQuery(
        config: ImmichConfig,
        pageSize: Int,
        pageToken: String?,
        filter: (JSONObject) -> JSONObject,
    ): TextResponse {
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val body = JSONObject()
            .put("page", page)
            .put("size", pageSize.coerceIn(1, 1_000))
            .put("order", "desc")
        return executeTextWithMetadata(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.apiBaseUrl, "search", "metadata"))
                .header("Accept", "application/json")
                .post(filter(body).toString().jsonBody()),
            config,
            timeoutSeconds = DELTA_QUERY_TIMEOUT_SECONDS,
        )
    }

    private fun isoInstant(millis: Long): String = DateTimeFormatter.ISO_INSTANT
        .format(Instant.ofEpochMilli(millis))

    fun smartSearch(
        config: ImmichConfig,
        query: String,
        pageToken: String?,
        pageSize: Int,
        assetType: String? = null,
        cancellationSignal: CancellationSignal? = null,
    ): Page<ImmichAsset> {
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val size = pageSize.coerceIn(1, 1_000)
        val body = JSONObject()
            .put("query", query)
            .put("page", page)
            .put("size", size)
            .put("withExif", true)
        if (assetType != null) body.put("type", assetType)
        val json = executeJson(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.apiBaseUrl, "search", "smart"))
                .post(body.toString().jsonBody()),
            config,
            timeoutSeconds = SMART_SEARCH_TIMEOUT_SECONDS,
            cancellationSignal = cancellationSignal,
        )
        return ImmichJson.parseAssetPage(json, page, size)
    }

    /**
     * Triggers a minimal smart-search request so Immich's machine-learning container loads its
     * CLIP model into memory before the user submits their actual query.
     */
    fun warmSmartSearch(config: ImmichConfig) {
        val body = JSONObject()
            .put("query", "a")
            .put("page", 1)
            .put("size", 1)
            .put("withExif", false)
        executeJson(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.apiBaseUrl, "search", "smart"))
                .post(body.toString().jsonBody()),
            config,
            timeoutSeconds = SMART_SEARCH_TIMEOUT_SECONDS,
        )
    }

    fun albums(
        config: ImmichConfig,
        cancellationSignal: CancellationSignal? = null,
    ): List<ImmichAlbum> {
        val ownedJson = executeJson(
            Request.Builder().url(ImmichUrl.endpoint(config.apiBaseUrl, "albums")).get(),
            config,
            timeoutSeconds = METADATA_QUERY_TIMEOUT_SECONDS,
            cancellationSignal = cancellationSignal,
        )
        val owned = ImmichJson.parseAlbums(ownedJson)
        val sharedUrl = ImmichUrl.endpoint(config.apiBaseUrl, "albums").newBuilder()
            .addQueryParameter("shared", "true")
            .build()
        val shared = runCatching {
            val sharedJson = executeJson(
                Request.Builder().url(sharedUrl).get(),
                config,
                timeoutSeconds = METADATA_QUERY_TIMEOUT_SECONDS,
                cancellationSignal = cancellationSignal,
            )
            ImmichJson.parseAlbums(sharedJson)
        }.onFailure { if (it is OperationCanceledException) throw it }.getOrDefault(emptyList())
        if (shared.isEmpty()) return owned
        return LinkedHashMap<String, ImmichAlbum>(owned.size + shared.size).apply {
            owned.forEach { put(it.id, it) }
            shared.forEach { putIfAbsent(it.id, it) }
        }.values.sortedByDescending { it.updatedAtMillis }
    }

    fun people(
        config: ImmichConfig,
        cancellationSignal: CancellationSignal? = null,
    ): List<ImmichPerson> {
        val url = ImmichUrl.endpoint(config.apiBaseUrl, "people").newBuilder()
            .addQueryParameter("page", "1")
            .addQueryParameter("size", PEOPLE_PAGE_SIZE.toString())
            .build()
        val json = executeJson(
            Request.Builder().url(url).get(),
            config,
            timeoutSeconds = METADATA_QUERY_TIMEOUT_SECONDS,
            cancellationSignal = cancellationSignal,
        )
        return ImmichJson.parsePeople(json)
    }

    fun searchPeople(
        config: ImmichConfig,
        name: String,
        cancellationSignal: CancellationSignal? = null,
    ): List<ImmichPerson> {
        val url = ImmichUrl.endpoint(config.apiBaseUrl, "search", "person").newBuilder()
            .addQueryParameter("name", name)
            .build()
        val json = executeJson(
            Request.Builder().url(url).get(),
            config,
            timeoutSeconds = SUGGESTION_TIMEOUT_SECONDS,
            cancellationSignal = cancellationSignal,
        )
        return ImmichJson.parsePeople(json)
    }

    fun asset(
        config: ImmichConfig,
        assetId: String,
        cancellationSignal: CancellationSignal? = null,
    ): ImmichAsset? {
        val json = executeJson(
            Request.Builder().url(ImmichUrl.endpoint(config.apiBaseUrl, "assets", assetId)).get(),
            config,
            timeoutSeconds = METADATA_QUERY_TIMEOUT_SECONDS,
            cancellationSignal = cancellationSignal,
        )
        return ImmichJson.parseAsset(json)
    }

    fun sync(config: ImmichConfig): SyncDelta {
        val body = JSONObject().put(
            "types",
            JSONArray(
                listOf(
                    "AssetsV1",
                    "AlbumsV1",
                    "AlbumToAssetsV1",
                    "PeopleV1",
                    "AssetFacesV1",
                ),
            ),
        )
        val lines = executeText(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.apiBaseUrl, "sync", "stream"))
                .post(body.toString().jsonBody()),
            config,
            timeoutSeconds = 8,
        )
        return ImmichJson.parseSyncStream(lines)
    }

    fun acknowledge(config: ImmichConfig, acknowledgements: List<String>) {
        acknowledgements.chunked(1_000).forEach { chunk ->
            val body = JSONObject().put("acks", JSONArray(chunk))
            executeText(
                Request.Builder()
                    .url(ImmichUrl.endpoint(config.apiBaseUrl, "sync", "ack"))
                    .post(body.toString().jsonBody()),
                config,
            )
        }
    }

    fun downloadOriginal(
        config: ImmichConfig,
        assetId: String,
        destination: File,
        cancellationSignal: CancellationSignal?,
    ) {
        download(
            Request.Builder().url(ImmichUrl.endpoint(config.apiBaseUrl, "assets", assetId, "original")).get(),
            config,
            destination,
            cancellationSignal,
            ORIGINAL_DOWNLOAD_TIMEOUT_SECONDS,
        )
    }

    fun downloadVideoPlayback(
        config: ImmichConfig,
        assetId: String,
        destination: File,
        cancellationSignal: CancellationSignal?,
    ) {
        download(
            Request.Builder().url(ImmichUrl.endpoint(config.apiBaseUrl, "assets", assetId, "video", "playback")).get(),
            config,
            destination,
            cancellationSignal,
            ORIGINAL_DOWNLOAD_TIMEOUT_SECONDS,
        )
    }

    fun downloadPreview(
        config: ImmichConfig,
        assetId: String,
        size: String,
        destination: File,
        cancellationSignal: CancellationSignal?,
    ) {
        val url = ImmichUrl.endpoint(config.apiBaseUrl, "assets", assetId, "thumbnail").newBuilder()
            .addQueryParameter("size", size)
            .build()
        download(
            Request.Builder().url(url).get(),
            config,
            destination,
            cancellationSignal,
            PREVIEW_DOWNLOAD_TIMEOUT_SECONDS,
        )
    }

    fun downloadPersonThumbnail(
        config: ImmichConfig,
        personId: String,
        destination: File,
        cancellationSignal: CancellationSignal?,
    ) {
        download(
            Request.Builder().url(ImmichUrl.endpoint(config.apiBaseUrl, "people", personId, "thumbnail")).get(),
            config,
            destination,
            cancellationSignal,
            PREVIEW_DOWNLOAD_TIMEOUT_SECONDS,
        )
    }

    private fun executeJson(
        request: Request.Builder,
        config: ImmichConfig,
        timeoutSeconds: Long? = null,
        cancellationSignal: CancellationSignal? = null,
    ): String = executeText(
        request.header("Accept", "application/json"),
        config,
        timeoutSeconds,
        cancellationSignal,
    )

    private fun executeText(
        request: Request.Builder,
        config: ImmichConfig,
        timeoutSeconds: Long? = null,
        cancellationSignal: CancellationSignal? = null,
    ): String = executeTextWithMetadata(request, config, timeoutSeconds, cancellationSignal).body

    private fun executeTextWithMetadata(
        request: Request.Builder,
        config: ImmichConfig,
        timeoutSeconds: Long? = null,
        cancellationSignal: CancellationSignal? = null,
    ): TextResponse {
        cancellationSignal?.throwIfCanceled()
        val call = client.newCall(authenticated(request, config).build())
        if (timeoutSeconds != null) call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        cancellationSignal?.setOnCancelListener(call::cancel)
        try {
            call.execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw ImmichApiException(
                        response.code,
                        ImmichJson.parseError(body, "Immich returned HTTP ${response.code}"),
                    )
                }
                val serverTimeMillis = response.headers.getDate("Date")?.time
                return TextResponse(body, serverTimeMillis)
            }
        } catch (error: IOException) {
            if (cancellationSignal?.isCanceled == true || call.isCanceled()) {
                throw OperationCanceledException()
            }
            throw error
        } finally {
            cancellationSignal?.setOnCancelListener(null)
        }
    }

    private fun download(
        request: Request.Builder,
        config: ImmichConfig,
        destination: File,
        cancellationSignal: CancellationSignal?,
        timeoutSeconds: Long,
    ) {
        cancellationSignal?.throwIfCanceled()
        val call = client.newCall(authenticated(request.header("Accept", "*/*"), config).build())
        call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        cancellationSignal?.setOnCancelListener(call::cancel)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val error = response.body?.string().orEmpty()
                    throw ImmichApiException(
                        response.code,
                        ImmichJson.parseError(error, "Immich returned HTTP ${response.code}"),
                    )
                }
                val body = response.body ?: throw IOException("Immich returned an empty media response")
                destination.parentFile?.mkdirs()
                body.byteStream().use { input ->
                    destination.outputStream().buffered(DOWNLOAD_BUFFER_BYTES).use { output ->
                        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                        while (true) {
                            cancellationSignal?.throwIfCanceled()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
        } catch (error: IOException) {
            if (cancellationSignal?.isCanceled == true || call.isCanceled()) {
                throw OperationCanceledException()
            }
            throw error
        } finally {
            cancellationSignal?.setOnCancelListener(null)
        }
    }

    private fun authenticated(request: Request.Builder, config: ImmichConfig): Request.Builder = request
        .tag(
            ImmichRequestAuth::class.java,
            ImmichRequestAuth(config.apiBaseUrl, config.apiKey),
        )
        .header("User-Agent", USER_AGENT)

    private fun HttpUrl.hasSameOrigin(other: HttpUrl): Boolean =
        scheme == other.scheme && host == other.host && port == other.port

    private fun String.jsonBody() = toRequestBody(JSON_MEDIA_TYPE)

    data class DeltaAssetsProbe(
        val page: Page<ImmichAsset>,
        val serverTimeMillis: Long?,
    )

    private data class TextResponse(
        val body: String,
        val serverTimeMillis: Long?,
    )

    companion object {
        const val PEOPLE_PAGE_SIZE = 1_000
        const val SEARCH_METADATA_TIMEOUT_SECONDS = 10L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val USER_AGENT = "ImmichMediaPicker/${BuildConfig.VERSION_NAME} Android"
        private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
        private const val METADATA_QUERY_TIMEOUT_SECONDS = 4L
        private const val ASSET_QUERY_TIMEOUT_SECONDS = METADATA_QUERY_TIMEOUT_SECONDS

        // Smart search runs CLIP on the server and is routinely slow, especially the first query
        // after the model is loaded. A tight timeout here just turns a working search into an
        // empty result, which the picker cannot tell apart from "no matches".
        private const val SMART_SEARCH_TIMEOUT_SECONDS = 20L

        // Suggestions fire per keystroke, so they must stay short.
        private const val SUGGESTION_TIMEOUT_SECONDS = 3L

        // Change polling runs on a background executor, not a binder thread, so it can wait longer
        // than the queries the picker blocks on.
        private const val DELTA_QUERY_TIMEOUT_SECONDS = 8L

        // Thumbnails are requested a screenful at a time and each request occupies a binder
        // thread, so they must give up long before the 60s default call timeout.
        private const val PREVIEW_DOWNLOAD_TIMEOUT_SECONDS = 15L
        private const val ORIGINAL_DOWNLOAD_TIMEOUT_SECONDS = 120L
    }

    private data class ImmichRequestAuth(val origin: HttpUrl, val apiKey: String)
}
