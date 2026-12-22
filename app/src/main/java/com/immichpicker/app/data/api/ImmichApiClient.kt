package com.immichpicker.app.data.api

import com.immichpicker.app.data.model.AuthMode
import com.immichpicker.app.data.model.ServerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

class ImmichApiException(
    val statusCode: Int,
    override val message: String
) : IOException(message)

data class ConnectionTestResult(
    val user: UserResponseDto,
    val serverVersion: String
)

class ImmichApiClient(
    private val configProvider: () -> ServerConfig
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        encodeDefaults = false
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val authInterceptor = Interceptor { chain ->
        val config = configProvider()
        val reqBuilder = chain.request().newBuilder()
            .header("Accept", "application/json")
        if (config.credential.isNotBlank()) {
            when (config.authMode) {
                AuthMode.API_KEY -> reqBuilder.header("x-api-key", config.credential)
                AuthMode.BEARER_TOKEN -> reqBuilder.header("Authorization", "Bearer ${config.credential}")
            }
        }
        config.parsedCustomHeaders().forEach { (k, v) ->
            reqBuilder.header(k, v)
        }
        chain.proceed(reqBuilder.build())
    }

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .addInterceptor(authInterceptor)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * Separate client for image thumbnails (shorter timeouts, shares connection pool & auth).
     */
    val imageOkHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    /**
     * Separate client for downloading full-res originals / large videos.
     */
    private val downloadOkHttpClient: OkHttpClient = okHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    private fun requireBaseUrl(): String {
        val url = configProvider().serverUrl
        if (url.isBlank()) throw ImmichApiException(0, "Immich server URL is not configured")
        return url
    }

    suspend fun testConnection(overrideConfig: ServerConfig): ConnectionTestResult =
        withContext(Dispatchers.IO) {
            val baseUrl = ImmichUrlHelper.normalizeBaseUrl(overrideConfig.serverUrl)
            if (baseUrl.isBlank()) throw ImmichApiException(0, "Please enter your Immich server URL")
            if (overrideConfig.credential.isBlank()) throw ImmichApiException(0, "Please enter an API key or sign in")

            val tempClient = OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    val b = chain.request().newBuilder().header("Accept", "application/json")
                    when (overrideConfig.authMode) {
                        AuthMode.API_KEY -> b.header("x-api-key", overrideConfig.credential)
                        AuthMode.BEARER_TOKEN -> b.header("Authorization", "Bearer ${overrideConfig.credential}")
                    }
                    overrideConfig.parsedCustomHeaders().forEach { (k, v) -> b.header(k, v) }
                    chain.proceed(b.build())
                }
                .build()

            val userReq = Request.Builder()
                .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/users/me"))
                .get()
                .build()
            val userBody = executeText(tempClient, userReq)
            val user = json.decodeFromString<UserResponseDto>(userBody)

            val version = runCatching {
                val aboutReq = Request.Builder()
                    .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/server/about"))
                    .get()
                    .build()
                val aboutBody = executeText(tempClient, aboutReq)
                json.decodeFromString<ServerAboutDto>(aboutBody).version
            }.getOrDefault("")

            ConnectionTestResult(user = user, serverVersion = version)
        }

    suspend fun loginWithPassword(
        serverUrl: String,
        email: String,
        password: String,
        customHeaders: Map<String, String> = emptyMap()
    ): LoginResponseDto = withContext(Dispatchers.IO) {
        val baseUrl = ImmichUrlHelper.normalizeBaseUrl(serverUrl)
        if (baseUrl.isBlank()) throw ImmichApiException(0, "Please enter your Immich server URL")

        val payload = json.encodeToString(LoginRequestDto(email = email.trim(), password = password))
        val reqBuilder = Request.Builder()
            .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/auth/login"))
            .header("Accept", "application/json")
            .post(payload.toRequestBody(jsonMediaType))
        customHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }

        val tempClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        val body = executeText(tempClient, reqBuilder.build())
        json.decodeFromString<LoginResponseDto>(body)
    }

    suspend fun searchMetadata(request: SearchMetadataRequestDto): SearchAssetsPageDto =
        withContext(Dispatchers.IO) {
            val baseUrl = requireBaseUrl()
            val payload = json.encodeToString(request)
            val req = Request.Builder()
                .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/search/metadata"))
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            val body = executeText(okHttpClient, req)
            json.decodeFromString<SearchResponseDto>(body).assets
        }

    suspend fun searchSmart(request: SearchSmartRequestDto): SearchAssetsPageDto =
        withContext(Dispatchers.IO) {
            val baseUrl = requireBaseUrl()
            val payload = json.encodeToString(request)
            val req = Request.Builder()
                .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/search/smart"))
                .post(payload.toRequestBody(jsonMediaType))
                .build()
            val body = executeText(okHttpClient, req)
            json.decodeFromString<SearchResponseDto>(body).assets
        }

    suspend fun getAllAlbums(): List<AlbumResponseDto> = withContext(Dispatchers.IO) {
        val baseUrl = requireBaseUrl()
        val ownedReq = Request.Builder()
            .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/albums"))
            .get()
            .build()
        val owned = json.decodeFromString<List<AlbumResponseDto>>(executeText(okHttpClient, ownedReq))

        val shared = runCatching {
            val sharedReq = Request.Builder()
                .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/albums?shared=true"))
                .get()
                .build()
            json.decodeFromString<List<AlbumResponseDto>>(executeText(okHttpClient, sharedReq))
        }.getOrDefault(emptyList())

        val combined = LinkedHashMap<String, AlbumResponseDto>()
        owned.forEach { combined[it.id] = it }
        shared.forEach { album ->
            val existing = combined[album.id]
            combined[album.id] = if (existing == null) album.copy(shared = true)
            else existing.copy(shared = existing.shared || album.shared)
        }
        combined.values.toList()
    }

    suspend fun getAlbumDetail(albumId: String): AlbumResponseDto = withContext(Dispatchers.IO) {
        val baseUrl = requireBaseUrl()
        val req = Request.Builder()
            .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/albums/$albumId"))
            .get()
            .build()
        val body = executeText(okHttpClient, req)
        json.decodeFromString<AlbumResponseDto>(body)
    }

    suspend fun getAllPeople(): List<PersonResponseDto> = withContext(Dispatchers.IO) {
        val baseUrl = requireBaseUrl()
        val all = mutableListOf<PersonResponseDto>()
        var page = 1
        while (page <= 10) {
            val req = Request.Builder()
                .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/people?withHidden=false&size=500&page=$page"))
                .get()
                .build()
            val resp = json.decodeFromString<PeopleResponseDto>(executeText(okHttpClient, req))
            all.addAll(resp.people)
            if (!resp.hasNextPage || resp.people.isEmpty()) break
            page++
        }
        all.distinctBy { it.id }
    }

    suspend fun searchPeople(name: String): List<PersonResponseDto> = withContext(Dispatchers.IO) {
        val baseUrl = requireBaseUrl()
        val encoded = URLEncoder.encode(name.trim(), "UTF-8")
        val req = Request.Builder()
            .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/search/person?name=$encoded&withHidden=false"))
            .get()
            .build()
        val body = executeText(okHttpClient, req)
        json.decodeFromString<List<PersonResponseDto>>(body)
    }

    suspend fun getAssetInfo(assetId: String): AssetResponseDto = withContext(Dispatchers.IO) {
        val baseUrl = requireBaseUrl()
        val req = Request.Builder()
            .url(ImmichUrlHelper.apiEndpoint(baseUrl, "/assets/$assetId"))
            .get()
            .build()
        val body = executeText(okHttpClient, req)
        json.decodeFromString<AssetResponseDto>(body)
    }

    suspend fun downloadAssetOriginal(
        assetId: String,
        targetFile: File,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        val baseUrl = requireBaseUrl()
        targetFile.parentFile?.mkdirs()
        val tempFile = File(targetFile.parentFile, "${targetFile.name}.part")
        val req = Request.Builder()
            .url(ImmichUrlHelper.assetOriginalUrl(baseUrl, assetId))
            .header("Accept", "*/*")
            .get()
            .build()

        downloadOkHttpClient.newCall(req).execute().use { response ->
            if (!response.isSuccessful) {
                throw ImmichApiException(
                    response.code,
                    "Failed to download asset (HTTP ${response.code})"
                )
            }
            val body = response.body ?: throw ImmichApiException(response.code, "Empty response body")
            val total = body.contentLength()
            body.byteStream().use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var downloaded = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        coroutineContext.ensureActive()
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, total)
                    }
                    output.flush()
                }
            }
        }
        if (targetFile.exists()) targetFile.delete()
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
        targetFile
    }

    fun fetchThumbnailBytesSync(assetId: String, size: String = "thumbnail"): ByteArray? {
        val baseUrl = configProvider().serverUrl
        if (baseUrl.isBlank()) return null
        val req = Request.Builder()
            .url(ImmichUrlHelper.assetThumbnailUrl(baseUrl, assetId, size))
            .header("Accept", "image/*")
            .get()
            .build()
        return runCatching {
            imageOkHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        }.getOrNull()
    }

    fun fetchPersonThumbnailBytesSync(personId: String): ByteArray? {
        val baseUrl = configProvider().serverUrl
        if (baseUrl.isBlank()) return null
        val req = Request.Builder()
            .url(ImmichUrlHelper.personThumbnailUrl(baseUrl, personId))
            .header("Accept", "image/*")
            .get()
            .build()
        return runCatching {
            imageOkHttpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.bytes() else null
            }
        }.getOrNull()
    }

    private fun executeText(client: OkHttpClient, request: Request): String {
        client.newCall(request).execute().use { response ->
            val bodyText = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val snippet = bodyText.take(200).ifBlank { response.message }
                throw ImmichApiException(
                    response.code,
                    "HTTP ${response.code}: $snippet"
                )
            }
            return bodyText
        }
    }
}
