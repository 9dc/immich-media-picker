package com.immichpicker.app.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.immichpicker.app.data.model.AuthMode
import com.immichpicker.app.data.model.LocalFolder
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaSource
import com.immichpicker.app.data.model.MediaType
import com.immichpicker.app.data.model.PersonItem
import com.immichpicker.app.data.model.PickerRequest
import com.immichpicker.app.data.model.RemoteAlbum
import com.immichpicker.app.data.model.SearchMode
import com.immichpicker.app.data.model.ServerConfig
import com.immichpicker.app.data.model.SourceFilter
import com.immichpicker.app.data.model.TypeFilter
import com.immichpicker.app.data.repository.MediaRepository
import com.immichpicker.app.data.repository.ResolvedMediaUri
import com.immichpicker.app.provider.CloudMediaSyncHelper
import com.immichpicker.app.provider.CloudProviderStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class MainTab {
    PHOTOS,
    ALBUMS,
    FAVORITES,
    PEOPLE,
    SEARCH
}

enum class AlbumsSegment {
    REMOTE_ALBUMS,
    DEVICE_FOLDERS
}

sealed interface DetailRoute {
    data class RemoteAlbumDetail(val album: RemoteAlbum) : DetailRoute
    data class LocalFolderDetail(val folder: LocalFolder) : DetailRoute
    data class PersonDetail(val person: PersonItem) : DetailRoute
}

data class DownloadProgressState(
    val currentIndex: Int,
    val totalCount: Int,
    val itemName: String,
    val fraction: Float
)

data class PreviewState(
    val items: List<MediaItem>,
    val initialIndex: Int
)

data class PickerUiState(
    val request: PickerRequest = PickerRequest(),
    val activeTab: MainTab = MainTab.PHOTOS,
    val detailRoute: DetailRoute? = null,
    val showSettings: Boolean = false,
    val serverConfig: ServerConfig = ServerConfig(),

    // Timeline (Unified Photos & Videos)
    val timelineItems: List<MediaItem> = emptyList(),
    val timelineLoading: Boolean = false,
    val timelineLoadingMore: Boolean = false,
    val timelineNextPage: Int? = 1,
    val timelineError: String? = null,
    val sourceFilter: SourceFilter = SourceFilter.ALL,
    val typeFilter: TypeFilter = TypeFilter.ALL,
    val dedupStats: DedupStats = DedupStats(),

    // Favorites
    val favoriteItems: List<MediaItem> = emptyList(),
    val favoritesLoading: Boolean = false,
    val favoritesLoadingMore: Boolean = false,
    val favoritesNextPage: Int? = 1,
    val favoritesError: String? = null,

    // Albums & Device Folders
    val albumsSegment: AlbumsSegment = AlbumsSegment.REMOTE_ALBUMS,
    val remoteAlbums: List<RemoteAlbum> = emptyList(),
    val localFolders: List<LocalFolder> = emptyList(),
    val albumsLoading: Boolean = false,
    val albumsError: String? = null,

    // People
    val people: List<PersonItem> = emptyList(),
    val peopleFilterQuery: String = "",
    val peopleLoading: Boolean = false,
    val peopleError: String? = null,

    // Detail Grid (Album / Local Folder / Person)
    val detailItems: List<MediaItem> = emptyList(),
    val detailLoading: Boolean = false,
    val detailLoadingMore: Boolean = false,
    val detailNextPage: Int? = null,
    val detailError: String? = null,

    // Search
    val searchQuery: String = "",
    val searchMode: SearchMode = SearchMode.SMART,
    val searchFavoritesOnly: Boolean = false,
    val searchItems: List<MediaItem> = emptyList(),
    val searchMatchingPeople: List<PersonItem> = emptyList(),
    val searchLoading: Boolean = false,
    val searchLoadingMore: Boolean = false,
    val searchNextPage: Int? = null,
    val searchError: String? = null,
    val recentSearches: List<String> = emptyList(),

    // Selection & Picking
    val selectedItems: List<MediaItem> = emptyList(),
    val previewState: PreviewState? = null,
    val downloadProgress: DownloadProgressState? = null,
    val snackbarMessage: String? = null,

    // Settings status
    val connectionBusy: Boolean = false,
    val connectionStatusMessage: String? = null,
    val connectionError: String? = null,
    val cacheSizeBytes: Long = 0L,
    val cloudProviderStatus: CloudProviderStatus? = null
) {
    val selectedIds: Set<String>
        get() = selectedItems.map { it.id }.toSet()

    val filteredTimelineItems: List<MediaItem>
        get() = timelineItems.filter { item ->
            val sourceOk = when (sourceFilter) {
                SourceFilter.ALL -> true
                SourceFilter.LOCAL_ONLY -> item.source == MediaSource.LOCAL || item.source == MediaSource.SYNCED
                SourceFilter.REMOTE_ONLY -> item.source == MediaSource.REMOTE
            }
            val typeOk = when (typeFilter) {
                TypeFilter.ALL -> true
                TypeFilter.PHOTOS -> item.type == MediaType.IMAGE
                TypeFilter.VIDEOS -> item.type == MediaType.VIDEO
            }
            sourceOk && typeOk
        }

    val filteredPeople: List<PersonItem>
        get() {
            val q = peopleFilterQuery.trim().lowercase()
            if (q.isEmpty()) return people
            return people.filter { it.displayName.lowercase().contains(q) }
        }
}

data class DedupStats(
    val syncedCount: Int = 0,
    val localOnlyCount: Int = 0,
    val remoteOnlyCount: Int = 0
)

class PickerViewModel(
    private val repository: MediaRepository,
    initialRequest: PickerRequest
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        PickerUiState(
            request = initialRequest,
            serverConfig = repository.preferences.config.value,
            recentSearches = repository.preferences.recentSearches.value,
            cacheSizeBytes = repository.getDownloadCacheSizeBytes()
        )
    )
    val uiState: StateFlow<PickerUiState> = _uiState.asStateFlow()

    private val remoteTimelineBuffer = mutableListOf<MediaItem>()
    private val remoteFavoritesBuffer = mutableListOf<MediaItem>()
    private var localItemsCache: List<MediaItem> = emptyList()

    private var searchJob: Job? = null
    private var resolveJob: Job? = null

    init {
        viewModelScope.launch {
            repository.preferences.config.collect { cfg ->
                _uiState.update { it.copy(serverConfig = cfg) }
            }
        }
        viewModelScope.launch {
            repository.preferences.recentSearches.collect { recent ->
                _uiState.update { it.copy(recentSearches = recent) }
            }
        }
        refreshAll(forceLocalScan = true)
    }

    fun updatePickerRequest(request: PickerRequest) {
        val current = _uiState.value.request
        if (current != request) {
            _uiState.update {
                it.copy(
                    request = request,
                    selectedItems = emptyList(),
                    detailRoute = null
                )
            }
            refreshAll(forceLocalScan = true)
        }
    }

    fun onPermissionsChanged() {
        refreshAll(forceLocalScan = true)
    }

    fun refreshAll(forceLocalScan: Boolean = true) {
        refreshTimeline(forceLocalScan = forceLocalScan)
        if (_uiState.value.activeTab == MainTab.ALBUMS || _uiState.value.remoteAlbums.isNotEmpty()) {
            loadAlbums(forceLocalScan = false)
        }
        if (_uiState.value.activeTab == MainTab.FAVORITES || _uiState.value.favoriteItems.isNotEmpty()) {
            refreshFavorites()
        }
        if (_uiState.value.activeTab == MainTab.PEOPLE || _uiState.value.people.isNotEmpty()) {
            loadPeople()
        }
    }

    fun selectTab(tab: MainTab) {
        _uiState.update { it.copy(activeTab = tab, detailRoute = null) }
        when (tab) {
            MainTab.PHOTOS -> {
                if (_uiState.value.timelineItems.isEmpty() && !_uiState.value.timelineLoading) {
                    refreshTimeline(forceLocalScan = false)
                }
            }
            MainTab.ALBUMS -> {
                if ((_uiState.value.remoteAlbums.isEmpty() && _uiState.value.localFolders.isEmpty()) && !_uiState.value.albumsLoading) {
                    loadAlbums(forceLocalScan = false)
                }
            }
            MainTab.FAVORITES -> {
                if (_uiState.value.favoriteItems.isEmpty() && !_uiState.value.favoritesLoading) {
                    refreshFavorites()
                }
            }
            MainTab.PEOPLE -> {
                if (_uiState.value.people.isEmpty() && !_uiState.value.peopleLoading) {
                    loadPeople()
                }
            }
            MainTab.SEARCH -> {
                if (_uiState.value.people.isEmpty() && _uiState.value.serverConfig.isConfigured && !_uiState.value.peopleLoading) {
                    loadPeople()
                }
            }
        }
    }

    fun setAlbumsSegment(segment: AlbumsSegment) {
        _uiState.update { it.copy(albumsSegment = segment) }
    }

    fun setSourceFilter(filter: SourceFilter) {
        _uiState.update { it.copy(sourceFilter = filter) }
    }

    fun setTypeFilter(filter: TypeFilter) {
        _uiState.update { it.copy(typeFilter = filter) }
    }

    fun cycleGridColumns() {
        val next = when (_uiState.value.serverConfig.gridColumns) {
            3 -> 4
            4 -> 5
            else -> 3
        }
        repository.preferences.setGridColumns(next)
    }

    fun openSettings() {
        _uiState.update {
            it.copy(
                showSettings = true,
                connectionError = null,
                connectionStatusMessage = null,
                cacheSizeBytes = repository.getDownloadCacheSizeBytes(),
                cloudProviderStatus = repository.getCloudProviderStatus()
            )
        }
    }

    fun closeSettings() {
        _uiState.update { it.copy(showSettings = false) }
    }

    fun refreshTimeline(forceLocalScan: Boolean = true) {
        viewModelScope.launch {
            val req = _uiState.value.request
            _uiState.update { it.copy(timelineLoading = true, timelineError = null) }

            localItemsCache = repository.loadLocalMedia(
                allowImages = req.allowImages,
                allowVideos = req.allowVideos,
                forceRefresh = forceLocalScan
            )
            // Show local items immediately while remote loads
            if (remoteTimelineBuffer.isEmpty() && localItemsCache.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        timelineItems = localItemsCache,
                        dedupStats = computeStats(localItemsCache)
                    )
                }
            }

            remoteTimelineBuffer.clear()
            val pageResult = repository.fetchRemoteTimelinePage(
                page = 1,
                allowImages = req.allowImages,
                allowVideos = req.allowVideos
            )
            remoteTimelineBuffer.addAll(pageResult.items)

            val merged = repository.mergeTimeline(remoteTimelineBuffer, localItemsCache)
            _uiState.update {
                it.copy(
                    timelineItems = merged,
                    timelineLoading = false,
                    timelineNextPage = pageResult.nextPage,
                    timelineError = pageResult.remoteError,
                    dedupStats = computeStats(merged)
                )
            }
        }
    }

    fun loadMoreTimeline() {
        val state = _uiState.value
        val nextPage = state.timelineNextPage ?: return
        if (state.timelineLoading || state.timelineLoadingMore) return

        viewModelScope.launch {
            val req = state.request
            _uiState.update { it.copy(timelineLoadingMore = true) }
            val pageResult = repository.fetchRemoteTimelinePage(
                page = nextPage,
                allowImages = req.allowImages,
                allowVideos = req.allowVideos
            )
            if (pageResult.items.isNotEmpty()) {
                remoteTimelineBuffer.addAll(pageResult.items)
                val merged = repository.mergeTimeline(remoteTimelineBuffer, localItemsCache)
                _uiState.update {
                    it.copy(
                        timelineItems = merged,
                        timelineLoadingMore = false,
                        timelineNextPage = pageResult.nextPage,
                        dedupStats = computeStats(merged)
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        timelineLoadingMore = false,
                        timelineNextPage = null
                    )
                }
            }
        }
    }

    fun refreshFavorites() {
        viewModelScope.launch {
            val req = _uiState.value.request
            _uiState.update { it.copy(favoritesLoading = true, favoritesError = null) }
            val localAll = repository.loadLocalMedia(req.allowImages, req.allowVideos)
            val localFavs = localAll.filter { it.isFavorite }

            remoteFavoritesBuffer.clear()
            val pageResult = repository.fetchRemoteFavoritesPage(
                page = 1,
                allowImages = req.allowImages,
                allowVideos = req.allowVideos
            )
            remoteFavoritesBuffer.addAll(pageResult.items)
            // Link remote favorites to local copies (even if not marked favorite locally) AND include local favorites
            val linkedRemoteFavs = repository.attachLocalMatches(remoteFavoritesBuffer, req.allowImages, req.allowVideos)
            val merged = repository.mergeTimeline(linkedRemoteFavs, localFavs)
            _uiState.update {
                it.copy(
                    favoriteItems = merged,
                    favoritesLoading = false,
                    favoritesNextPage = pageResult.nextPage,
                    favoritesError = pageResult.remoteError
                )
            }
        }
    }

    fun loadMoreFavorites() {
        val state = _uiState.value
        val nextPage = state.favoritesNextPage ?: return
        if (state.favoritesLoading || state.favoritesLoadingMore) return

        viewModelScope.launch {
            val req = state.request
            _uiState.update { it.copy(favoritesLoadingMore = true) }
            val pageResult = repository.fetchRemoteFavoritesPage(
                page = nextPage,
                allowImages = req.allowImages,
                allowVideos = req.allowVideos
            )
            if (pageResult.items.isNotEmpty()) {
                remoteFavoritesBuffer.addAll(pageResult.items)
                val localFavs = repository.loadLocalMedia(req.allowImages, req.allowVideos).filter { it.isFavorite }
                val linked = repository.attachLocalMatches(remoteFavoritesBuffer, req.allowImages, req.allowVideos)
                val merged = repository.mergeTimeline(linked, localFavs)
                _uiState.update {
                    it.copy(
                        favoriteItems = merged,
                        favoritesLoadingMore = false,
                        favoritesNextPage = pageResult.nextPage
                    )
                }
            } else {
                _uiState.update { it.copy(favoritesLoadingMore = false, favoritesNextPage = null) }
            }
        }
    }

    fun loadAlbums(forceLocalScan: Boolean = true) {
        viewModelScope.launch {
            val req = _uiState.value.request
            _uiState.update { it.copy(albumsLoading = true, albumsError = null) }
            val folders = repository.getLocalFolders(req.allowImages, req.allowVideos, forceLocalScan)
            val remoteResult = repository.loadRemoteAlbums()
            _uiState.update {
                it.copy(
                    localFolders = folders,
                    remoteAlbums = remoteResult.getOrDefault(it.remoteAlbums),
                    albumsLoading = false,
                    albumsError = remoteResult.exceptionOrNull()?.message
                )
            }
        }
    }

    fun loadPeople() {
        viewModelScope.launch {
            _uiState.update { it.copy(peopleLoading = true, peopleError = null) }
            val result = repository.loadPeople()
            _uiState.update {
                it.copy(
                    people = result.getOrDefault(emptyList()),
                    peopleLoading = false,
                    peopleError = result.exceptionOrNull()?.message
                )
            }
        }
    }

    fun setPeopleFilter(query: String) {
        _uiState.update { it.copy(peopleFilterQuery = query) }
    }

    fun openRemoteAlbum(album: RemoteAlbum) {
        _uiState.update {
            it.copy(
                detailRoute = DetailRoute.RemoteAlbumDetail(album),
                detailItems = emptyList(),
                detailLoading = true,
                detailError = null,
                detailNextPage = null
            )
        }
        viewModelScope.launch {
            val req = _uiState.value.request
            val res = repository.loadAlbumAssets(album.id, page = 1, req.allowImages, req.allowVideos)
            _uiState.update {
                it.copy(
                    detailItems = res.items,
                    detailLoading = false,
                    detailNextPage = res.nextPage,
                    detailError = res.remoteError
                )
            }
        }
    }

    fun openLocalFolder(folder: LocalFolder) {
        _uiState.update {
            it.copy(
                detailRoute = DetailRoute.LocalFolderDetail(folder),
                detailItems = emptyList(),
                detailLoading = true,
                detailError = null,
                detailNextPage = null
            )
        }
        viewModelScope.launch {
            val req = _uiState.value.request
            val items = repository.getLocalItemsInFolder(folder.bucketId, req.allowImages, req.allowVideos)
            _uiState.update {
                it.copy(
                    detailItems = items,
                    detailLoading = false,
                    detailNextPage = null
                )
            }
        }
    }

    fun openPerson(person: PersonItem) {
        _uiState.update {
            it.copy(
                detailRoute = DetailRoute.PersonDetail(person),
                detailItems = emptyList(),
                detailLoading = true,
                detailError = null,
                detailNextPage = null
            )
        }
        viewModelScope.launch {
            val req = _uiState.value.request
            val res = repository.loadPersonAssets(person.id, page = 1, req.allowImages, req.allowVideos)
            _uiState.update {
                it.copy(
                    detailItems = res.items,
                    detailLoading = false,
                    detailNextPage = res.nextPage,
                    detailError = res.remoteError
                )
            }
        }
    }

    fun loadMoreDetail() {
        val state = _uiState.value
        val route = state.detailRoute ?: return
        val nextPage = state.detailNextPage ?: return
        if (state.detailLoading || state.detailLoadingMore) return

        viewModelScope.launch {
            val req = state.request
            _uiState.update { it.copy(detailLoadingMore = true) }
            val res = when (route) {
                is DetailRoute.RemoteAlbumDetail ->
                    repository.loadAlbumAssets(route.album.id, nextPage, req.allowImages, req.allowVideos)
                is DetailRoute.PersonDetail ->
                    repository.loadPersonAssets(route.person.id, nextPage, req.allowImages, req.allowVideos)
                is DetailRoute.LocalFolderDetail -> return@launch
            }
            val combined = (state.detailItems + res.items).distinctBy { it.id }
            _uiState.update {
                it.copy(
                    detailItems = combined,
                    detailLoadingMore = false,
                    detailNextPage = res.nextPage
                )
            }
        }
    }

    fun closeDetail() {
        _uiState.update { it.copy(detailRoute = null, detailItems = emptyList(), detailError = null) }
    }

    // --- Search ---

    fun updateSearchQuery(query: String, immediate: Boolean = false) {
        _uiState.update { it.copy(searchQuery = query) }
        searchJob?.cancel()
        if (query.trim().isEmpty()) {
            _uiState.update {
                it.copy(
                    searchItems = emptyList(),
                    searchMatchingPeople = emptyList(),
                    searchLoading = false,
                    searchError = null,
                    searchNextPage = null
                )
            }
            return
        }
        searchJob = viewModelScope.launch {
            if (!immediate) delay(350L)
            executeSearch(page = 1, saveToHistory = immediate)
        }
    }

    fun submitSearch() {
        searchJob?.cancel()
        val q = _uiState.value.searchQuery.trim()
        if (q.isEmpty()) return
        searchJob = viewModelScope.launch {
            executeSearch(page = 1, saveToHistory = true)
        }
    }

    fun setSearchMode(mode: SearchMode) {
        _uiState.update { it.copy(searchMode = mode) }
        if (_uiState.value.searchQuery.trim().isNotEmpty()) {
            submitSearch()
        }
    }

    fun toggleSearchFavoritesOnly() {
        _uiState.update { it.copy(searchFavoritesOnly = !it.searchFavoritesOnly) }
        if (_uiState.value.searchQuery.trim().isNotEmpty()) {
            submitSearch()
        }
    }

    fun removeRecentSearch(query: String) {
        repository.preferences.removeRecentSearch(query)
    }

    fun clearRecentSearches() {
        repository.preferences.clearRecentSearches()
    }

    fun loadMoreSearch() {
        val state = _uiState.value
        val nextPage = state.searchNextPage ?: return
        if (state.searchLoading || state.searchLoadingMore || state.searchQuery.isBlank()) return
        viewModelScope.launch {
            executeSearch(page = nextPage, saveToHistory = false)
        }
    }

    private suspend fun executeSearch(page: Int, saveToHistory: Boolean) {
        val state = _uiState.value
        val query = state.searchQuery.trim()
        if (query.isEmpty()) return
        if (saveToHistory) {
            repository.preferences.addRecentSearch(query)
        }
        _uiState.update {
            if (page == 1) it.copy(searchLoading = true, searchError = null)
            else it.copy(searchLoadingMore = true)
        }
        val req = state.request
        val result = repository.searchUnified(
            query = query,
            mode = state.searchMode,
            page = page,
            favoritesOnly = state.searchFavoritesOnly,
            allowImages = req.allowImages,
            allowVideos = req.allowVideos
        )
        _uiState.update { current ->
            val updatedItems = if (page == 1) {
                result.items
            } else {
                (current.searchItems + result.items).distinctBy { it.id }
            }
            current.copy(
                searchItems = updatedItems,
                searchMatchingPeople = if (page == 1) result.matchingPeople else current.searchMatchingPeople,
                searchLoading = false,
                searchLoadingMore = false,
                searchNextPage = result.nextPage,
                searchError = result.remoteError
            )
        }
    }

    // --- Selection & Preview ---

    fun toggleSelection(item: MediaItem) {
        _uiState.update { state ->
            val existing = state.selectedItems
            val isAlreadySelected = existing.any { it.id == item.id }
            if (isAlreadySelected) {
                return@update state.copy(selectedItems = existing.filterNot { it.id == item.id })
            }
            val allowMulti = !state.request.isPickerMode || state.request.allowMultiple
            if (!allowMulti) {
                return@update state.copy(selectedItems = listOf(item))
            }
            if (existing.size >= state.request.maxSelection) {
                return@update state.copy(
                    snackbarMessage = "You can select up to ${state.request.maxSelection} items"
                )
            }
            state.copy(selectedItems = existing + item)
        }
    }

    fun clearSelection() {
        _uiState.update { it.copy(selectedItems = emptyList()) }
    }

    fun openPreview(items: List<MediaItem>, index: Int) {
        if (items.isEmpty()) return
        _uiState.update {
            it.copy(
                previewState = PreviewState(
                    items = items,
                    initialIndex = index.coerceIn(0, items.lastIndex)
                )
            )
        }
    }

    fun closePreview() {
        _uiState.update { it.copy(previewState = null) }
    }

    fun resolveSelectedMedia(onReady: (List<ResolvedMediaUri>) -> Unit) {
        val items = _uiState.value.selectedItems
        if (items.isEmpty()) return
        resolveJob?.cancel()
        resolveJob = viewModelScope.launch {
            _uiState.update {
                it.copy(
                    downloadProgress = DownloadProgressState(
                        currentIndex = 1,
                        totalCount = items.size,
                        itemName = items.first().displayName,
                        fraction = 0f
                    )
                )
            }
            val result = runCatching {
                repository.resolveItemsForPicking(items) { idx, total, name, frac ->
                    _uiState.update {
                        it.copy(
                            downloadProgress = DownloadProgressState(idx, total, name, frac)
                        )
                    }
                }
            }
            _uiState.update {
                it.copy(
                    downloadProgress = null,
                    cacheSizeBytes = repository.getDownloadCacheSizeBytes()
                )
            }
            result.onSuccess { resolved ->
                onReady(resolved)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(snackbarMessage = err.message ?: "Failed to prepare selected files")
                }
            }
        }
    }

    fun cancelDownload() {
        resolveJob?.cancel()
        _uiState.update { it.copy(downloadProgress = null) }
    }

    fun clearSnackbar() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    // --- Settings / Connection ---

    fun testAndSaveApiKey(
        serverUrl: String,
        apiKey: String,
        customHeadersRaw: String
    ) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(connectionBusy = true, connectionError = null, connectionStatusMessage = null)
            }
            val candidate = ServerConfig(
                serverUrl = serverUrl,
                authMode = AuthMode.API_KEY,
                credential = apiKey.trim(),
                customHeadersRaw = customHeadersRaw.trim(),
                gridColumns = _uiState.value.serverConfig.gridColumns
            )
            val result = runCatching { repository.apiClient.testConnection(candidate) }
            result.onSuccess { info ->
                val saved = candidate.copy(
                    userName = info.user.name,
                    userEmail = info.user.email,
                    serverVersion = info.serverVersion
                )
                repository.preferences.saveConfig(saved)
                repository.notifyCloudMediaChanged(fullResync = true)
                val verPart = if (info.serverVersion.isNotBlank()) " • Immich ${info.serverVersion}" else ""
                _uiState.update {
                    it.copy(
                        connectionBusy = false,
                        connectionStatusMessage = "Connected as ${info.user.email.ifBlank { info.user.name }}$verPart",
                        cloudProviderStatus = repository.getCloudProviderStatus()
                    )
                }
                refreshAll(forceLocalScan = false)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        connectionBusy = false,
                        connectionError = err.message ?: "Connection failed"
                    )
                }
            }
        }
    }

    fun loginWithEmailPassword(
        serverUrl: String,
        email: String,
        password: String,
        customHeadersRaw: String
    ) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(connectionBusy = true, connectionError = null, connectionStatusMessage = null)
            }
            val tempCfg = ServerConfig(serverUrl = serverUrl, customHeadersRaw = customHeadersRaw)
            val loginRes = runCatching {
                repository.apiClient.loginWithPassword(
                    serverUrl = serverUrl,
                    email = email,
                    password = password,
                    customHeaders = tempCfg.parsedCustomHeaders()
                )
            }
            loginRes.onSuccess { login ->
                val candidate = ServerConfig(
                    serverUrl = serverUrl,
                    authMode = AuthMode.BEARER_TOKEN,
                    credential = login.accessToken,
                    userName = login.name,
                    userEmail = login.userEmail,
                    customHeadersRaw = customHeadersRaw.trim(),
                    gridColumns = _uiState.value.serverConfig.gridColumns
                )
                val testInfo = runCatching { repository.apiClient.testConnection(candidate) }.getOrNull()
                val saved = candidate.copy(
                    userName = testInfo?.user?.name?.ifBlank { login.name } ?: login.name,
                    userEmail = testInfo?.user?.email?.ifBlank { login.userEmail } ?: login.userEmail,
                    serverVersion = testInfo?.serverVersion.orEmpty()
                )
                repository.preferences.saveConfig(saved)
                repository.notifyCloudMediaChanged(fullResync = true)
                val verPart = if (saved.serverVersion.isNotBlank()) " • Immich ${saved.serverVersion}" else ""
                _uiState.update {
                    it.copy(
                        connectionBusy = false,
                        connectionStatusMessage = "Signed in as ${saved.userEmail.ifBlank { saved.userName }}$verPart",
                        cloudProviderStatus = repository.getCloudProviderStatus()
                    )
                }
                refreshAll(forceLocalScan = false)
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        connectionBusy = false,
                        connectionError = err.message ?: "Sign-in failed"
                    )
                }
            }
        }
    }

    fun disconnectServer() {
        repository.preferences.clearCredentials()
        repository.notifyCloudMediaChanged(fullResync = true)
        remoteTimelineBuffer.clear()
        remoteFavoritesBuffer.clear()
        _uiState.update {
            it.copy(
                remoteAlbums = emptyList(),
                people = emptyList(),
                connectionStatusMessage = "Disconnected from Immich server",
                connectionError = null,
                cloudProviderStatus = repository.getCloudProviderStatus()
            )
        }
        refreshTimeline(forceLocalScan = false)
    }

    fun triggerPhotoPickerSync(fullResync: Boolean) {
        val ok = repository.notifyCloudMediaChanged(fullResync = fullResync)
        _uiState.update {
            it.copy(
                cloudProviderStatus = repository.getCloudProviderStatus(),
                snackbarMessage = if (ok) {
                    if (fullResync) "Triggered full Android Photo Picker re-sync"
                    else "Notified Android Photo Picker to sync new media"
                } else {
                    "Connect Immich server first before syncing Photo Picker"
                }
            )
        }
    }

    fun clearDownloadCache() {
        val freed = repository.clearDownloadCache()
        _uiState.update {
            it.copy(
                cacheSizeBytes = repository.getDownloadCacheSizeBytes(),
                snackbarMessage = "Cleared ${com.immichpicker.app.ui.util.FormatUtils.formatFileSize(freed)} of cached downloads"
            )
        }
    }

    private fun computeStats(items: List<MediaItem>): DedupStats {
        var synced = 0
        var localOnly = 0
        var remoteOnly = 0
        for (item in items) {
            when (item.source) {
                MediaSource.SYNCED -> synced++
                MediaSource.LOCAL -> localOnly++
                MediaSource.REMOTE -> remoteOnly++
            }
        }
        return DedupStats(syncedCount = synced, localOnlyCount = localOnly, remoteOnlyCount = remoteOnly)
    }

    class Factory(
        private val repository: MediaRepository,
        private val initialRequest: PickerRequest
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PickerViewModel(repository, initialRequest) as T
        }
    }
}
