package io.github.immichmediapicker.data

import android.content.Context
import android.os.CancellationSignal
import okhttp3.Cache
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

class ImmichApi(context: Context) {
    private val client = OkHttpClient.Builder()
        .cache(Cache(File(context.applicationContext.cacheDir, "immich_http"), HTTP_CACHE_BYTES))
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
            Request.Builder().url(ImmichUrl.endpoint(serverUrl, "server", "version")).get(),
            temporary,
        )
        val userJson = executeJson(
            Request.Builder().url(ImmichUrl.endpoint(serverUrl, "users", "me")).get(),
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
        updatedAfterMillis: Long? = null,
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
        if (updatedAfterMillis != null) body.put("updatedAfter", isoInstant(updatedAfterMillis))
        val json = executeJson(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.serverUrl, "search", "metadata"))
                .post(body.toString().jsonBody()),
            config,
            timeoutSeconds = ASSET_QUERY_TIMEOUT_SECONDS,
        )
        return ImmichJson.parseAssetPage(json, page, size)
    }

    /**
     * Assets created or modified since [sinceMillis]. Immich blocks its sync stream for API-key
     * auth, so this filter is how a key-authenticated client detects changes at all.
     * Purpose: obtain changed assets within the polling job's cancellable lifetime.
     * Invocation: ImmichRepository.pollDelta.
     * Contract: pass the job signal through the metadata request without altering paging.
     * Verification: stop a job during this query and confirm its HTTP call is cancelled.
     */
    fun assetsChangedSince(
        config: ImmichConfig,
        sinceMillis: Long,
        pageSize: Int,
        cancellationSignal: CancellationSignal? = null,
    ): Page<ImmichAsset> {
        val json = deltaQuery(config, pageSize, null, cancellationSignal) { it.put("updatedAfter", isoInstant(sinceMillis)) }
        return ImmichJson.parseAssetPage(json, 1, pageSize)
    }

    /**
     * Ids of assets moved to the trash since [sinceMillis]. Assets deleted outright, bypassing the
     * trash, are not reported by any key-accessible endpoint and need a full collection rebuild.
     * Purpose: obtain one cancellable page of fallback deletions.
     * Invocation: ImmichRepository.pollDelta's bounded page loop.
     * Contract: cancellation reaches the current HTTP call before any checkpoint is advanced.
     * Verification: cancel a later deletion page and retry from the original checkpoint.
     */
    fun assetIdsTrashedSince(
        config: ImmichConfig,
        sinceMillis: Long,
        pageSize: Int,
        pageToken: String?,
        cancellationSignal: CancellationSignal? = null,
    ): Page<String> {
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val json = deltaQuery(config, pageSize, pageToken, cancellationSignal) {
            it.put("trashedAfter", isoInstant(sinceMillis)).put("withDeleted", true)
        }
        return ImmichJson.parseAssetIdPage(json, page, pageSize)
    }

    /**
     * Purpose: share the job signal across both kinds of fallback metadata query.
     * Invocation: changed-assets and trashed-assets page methods.
     * Contract: preserve existing filters/timeouts and route cancellation into executeText.
     * Verification: exercise cancellation through both public delta-query methods.
     */
    private fun deltaQuery(
        config: ImmichConfig,
        pageSize: Int,
        pageToken: String?,
        cancellationSignal: CancellationSignal?,
        filter: (JSONObject) -> JSONObject,
    ): String {
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val body = JSONObject()
            .put("page", page)
            .put("size", pageSize.coerceIn(1, 1_000))
            .put("order", "desc")
        return executeJson(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.serverUrl, "search", "metadata"))
                .post(filter(body).toString().jsonBody()),
            config,
            timeoutSeconds = DELTA_QUERY_TIMEOUT_SECONDS,
            cancellationSignal = cancellationSignal,
        )
    }

    private fun isoInstant(millis: Long): String = DateTimeFormatter.ISO_INSTANT
        .format(Instant.ofEpochMilli(millis))

    fun smartSearch(
        config: ImmichConfig,
        query: String,
        pageToken: String?,
        pageSize: Int,
    ): Page<ImmichAsset> {
        val page = pageToken?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val size = pageSize.coerceIn(1, 1_000)
        val body = JSONObject()
            .put("query", query)
            .put("page", page)
            .put("size", size)
            .put("withExif", true)
        val json = executeJson(
            Request.Builder()
                .url(ImmichUrl.endpoint(config.serverUrl, "search", "smart"))
                .post(body.toString().jsonBody()),
            config,
            timeoutSeconds = SMART_SEARCH_TIMEOUT_SECONDS,
        )
        return ImmichJson.parseAssetPage(json, page, size)
    }

    fun albums(config: ImmichConfig): List<ImmichAlbum> {
        val json = executeJson(
            Request.Builder().url(ImmichUrl.endpoint(config.serverUrl, "albums")).get(),
            config,
            timeoutSeconds = METADATA_QUERY_TIMEOUT_SECONDS,
        )
        return ImmichJson.parseAlbums(json)
    }

    fun people(config: ImmichConfig): List<ImmichPerson> {
        val url = ImmichUrl.endpoint(config.serverUrl, "people").newBuilder()
            .addQueryParameter("page", "1")
            .addQueryParameter("size", "1000")
            .build()
        val json = executeJson(
            Request.Builder().url(url).get(),
            config,
            timeoutSeconds = METADATA_QUERY_TIMEOUT_SECONDS,
        )
        return ImmichJson.parsePeople(json)
    }

    fun searchPeople(config: ImmichConfig, name: String): List<ImmichPerson> {
        val url = ImmichUrl.endpoint(config.serverUrl, "search", "person").newBuilder()
            .addQueryParameter("name", name)
            .build()
        val json = executeJson(
            Request.Builder().url(url).get(),
            config,
            timeoutSeconds = SUGGESTION_TIMEOUT_SECONDS,
        )
        return ImmichJson.parsePeople(json)
    }

    fun asset(config: ImmichConfig, assetId: String): ImmichAsset? {
        val json = executeJson(
            Request.Builder().url(ImmichUrl.endpoint(config.serverUrl, "assets", assetId)).get(),
            config,
            timeoutSeconds = METADATA_QUERY_TIMEOUT_SECONDS,
        )
        return ImmichJson.parseAsset(json)
    }

    /**
     * Purpose: read the sync stream without escaping the owning job's lifetime.
     * Invocation: normal polling and the stream-recovery probe.
     * Contract: share the caller's signal with the existing eight-second HTTP request.
     * Verification: cancel before the stream completes and ensure no partial delta is recorded.
     */
    fun sync(config: ImmichConfig, cancellationSignal: CancellationSignal? = null): SyncDelta {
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
                .url(ImmichUrl.endpoint(config.serverUrl, "sync", "stream"))
                .post(body.toString().jsonBody()),
            config,
            timeoutSeconds = 8,
            cancellationSignal = cancellationSignal,
        )
        return ImmichJson.parseSyncStream(lines)
    }

    /**
     * Purpose: acknowledge complete stream batches while respecting job cancellation.
     * Invocation: ImmichRepository.pollChanges after recording the delta.
     * Contract: check between chunks and cancel the active HTTP call when the job stops.
     * Verification: stop during an acknowledgment batch; no later chunk may be sent by that run.
     */
    fun acknowledge(
        config: ImmichConfig,
        acknowledgements: List<String>,
        cancellationSignal: CancellationSignal? = null,
    ) {
        acknowledgements.chunked(1_000).forEach { chunk ->
            cancellationSignal?.throwIfCanceled()
            val body = JSONObject().put("acks", JSONArray(chunk))
            executeText(
                Request.Builder()
                    .url(ImmichUrl.endpoint(config.serverUrl, "sync", "ack"))
                    .post(body.toString().jsonBody()),
                config,
                cancellationSignal = cancellationSignal,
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
            Request.Builder().url(ImmichUrl.endpoint(config.serverUrl, "assets", assetId, "original")).get(),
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
        val url = ImmichUrl.endpoint(config.serverUrl, "assets", assetId, "thumbnail").newBuilder()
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
            Request.Builder().url(ImmichUrl.endpoint(config.serverUrl, "people", personId, "thumbnail")).get(),
            config,
            destination,
            cancellationSignal,
            PREVIEW_DOWNLOAD_TIMEOUT_SECONDS,
        )
    }

    /**
     * Purpose: retain JSON headers while forwarding optional job cancellation.
     * Invocation: metadata requests, including fallback sync polling.
     * Contract: the signal listener belongs to executeText; ordinary queries remain compatible.
     * Verification: check cancelled polling and existing uncancelled metadata callers.
     */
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

    /**
     * Purpose: allow JobService to cancel sync HTTP as reliably as media downloads.
     * Invocation: metadata requests and all stream, acknowledgment, and fallback-poll branches.
     * Contract: one sequential call owns the signal listener and always removes it on exit.
     * Verification: cancel a slow sync and confirm the call ends without advancing its checkpoint.
     */
    private fun executeText(
        request: Request.Builder,
        config: ImmichConfig,
        timeoutSeconds: Long? = null,
        cancellationSignal: CancellationSignal? = null,
    ): String {
        cancellationSignal?.throwIfCanceled()
        val call = client.newCall(authenticated(request, config).build())
        if (timeoutSeconds != null) call.timeout().timeout(timeoutSeconds, TimeUnit.SECONDS)
        cancellationSignal?.setOnCancelListener(call::cancel)
        try {
            call.execute().use { response ->
                val body = response.body?.string().orEmpty()
                cancellationSignal?.throwIfCanceled()
                if (!response.isSuccessful) {
                    throw ImmichApiException(
                        response.code,
                        ImmichJson.parseError(body, "Immich returned HTTP ${response.code}"),
                    )
                }
                return body
            }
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
                    destination.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            cancellationSignal?.throwIfCanceled()
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                        }
                    }
                }
            }
        } finally {
            cancellationSignal?.setOnCancelListener(null)
        }
    }

    private fun authenticated(request: Request.Builder, config: ImmichConfig): Request.Builder = request
        .tag(
            ImmichRequestAuth::class.java,
            ImmichRequestAuth(ImmichUrl.endpoint(config.serverUrl), config.apiKey),
        )
        .header("User-Agent", "ImmichMediaPicker/0.1 Android")

    private fun HttpUrl.hasSameOrigin(other: HttpUrl): Boolean =
        scheme == other.scheme && host == other.host && port == other.port

    private fun String.jsonBody() = toRequestBody(JSON_MEDIA_TYPE)

    private companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        const val HTTP_CACHE_BYTES = 128L * 1024L * 1024L
        const val METADATA_QUERY_TIMEOUT_SECONDS = 4L
        const val ASSET_QUERY_TIMEOUT_SECONDS = METADATA_QUERY_TIMEOUT_SECONDS

        // Smart search runs CLIP on the server and is routinely slow, especially the first query
        // after the model is loaded. A tight timeout here just turns a working search into an
        // empty result, which the picker cannot tell apart from "no matches".
        const val SMART_SEARCH_TIMEOUT_SECONDS = 20L

        // Suggestions fire per keystroke, so they must stay short.
        const val SUGGESTION_TIMEOUT_SECONDS = 3L

        // Change polling runs on a background executor, not a binder thread, so it can wait longer
        // than the queries the picker blocks on.
        const val DELTA_QUERY_TIMEOUT_SECONDS = 8L

        // Thumbnails are requested a screenful at a time and each request occupies a binder
        // thread, so they must give up long before the 60s default call timeout.
        const val PREVIEW_DOWNLOAD_TIMEOUT_SECONDS = 15L
        const val ORIGINAL_DOWNLOAD_TIMEOUT_SECONDS = 120L
    }

    private data class ImmichRequestAuth(val origin: HttpUrl, val apiKey: String)
}
