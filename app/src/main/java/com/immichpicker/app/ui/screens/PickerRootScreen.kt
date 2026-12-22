package com.immichpicker.app.ui.screens

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PhotoAlbum
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.SourceFilter
import com.immichpicker.app.data.model.TypeFilter
import com.immichpicker.app.data.repository.ResolvedMediaUri
import com.immichpicker.app.ui.components.DownloadProgressDialog
import com.immichpicker.app.ui.components.MediaGrid
import com.immichpicker.app.ui.components.SelectionBottomBar
import com.immichpicker.app.ui.util.FormatUtils
import com.immichpicker.app.viewmodel.DedupStats
import com.immichpicker.app.viewmodel.MainTab
import com.immichpicker.app.viewmodel.PickerUiState
import com.immichpicker.app.viewmodel.PickerViewModel

enum class LocalPermissionStatus {
    FULL,
    PARTIAL,
    DENIED
}

data class PickedTestItem(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PickerRootScreen(
    viewModel: PickerViewModel,
    permissionStatus: LocalPermissionStatus,
    testPickedItems: List<PickedTestItem>?,
    onDismissTestResults: () -> Unit,
    onTestSystemPicker: () -> Unit,
    onOpenCloudMediaSettings: () -> Unit,
    onRequestMediaPermissions: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onPlayVideo: (MediaItem) -> Unit,
    onSelectionResolved: (List<ResolvedMediaUri>) -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    // Layered back handling
    BackHandler(enabled = state.previewState != null) {
        viewModel.closePreview()
    }
    BackHandler(enabled = state.previewState == null && state.showSettings) {
        viewModel.closeSettings()
    }
    BackHandler(enabled = state.previewState == null && !state.showSettings && state.detailRoute != null) {
        viewModel.closeDetail()
    }
    BackHandler(
        enabled = state.previewState == null &&
            !state.showSettings &&
            state.detailRoute == null &&
            state.selectedItems.isNotEmpty()
    ) {
        viewModel.clearSelection()
    }
    BackHandler(
        enabled = state.previewState == null &&
            !state.showSettings &&
            state.detailRoute == null &&
            state.selectedItems.isEmpty() &&
            state.activeTab != MainTab.PHOTOS
    ) {
        viewModel.selectTab(MainTab.PHOTOS)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        if (state.showSettings) {
            SettingsScreen(
                config = state.serverConfig,
                connectionBusy = state.connectionBusy,
                connectionStatus = state.connectionStatusMessage,
                connectionError = state.connectionError,
                cacheSizeBytes = state.cacheSizeBytes,
                cloudProviderStatus = state.cloudProviderStatus,
                onSaveApiKey = viewModel::testAndSaveApiKey,
                onLoginPassword = viewModel::loginWithEmailPassword,
                onDisconnect = viewModel::disconnectServer,
                onClearCache = viewModel::clearDownloadCache,
                onTriggerPhotoPickerSync = viewModel::triggerPhotoPickerSync,
                onTestSystemPicker = onTestSystemPicker,
                onOpenCloudMediaSettings = onOpenCloudMediaSettings,
                onOpenAppSettings = onOpenAppSettings,
                onClose = viewModel::closeSettings
            )
        } else {
            Scaffold(
                snackbarHost = { SnackbarHost(snackbarHostState) },
                topBar = {
                    if (state.detailRoute == null) {
                        MainTopBar(
                            state = state,
                            onTestSystemPicker = onTestSystemPicker,
                            onRefresh = {
                                when (state.activeTab) {
                                    MainTab.PHOTOS -> viewModel.refreshTimeline(forceLocalScan = true)
                                    MainTab.ALBUMS -> viewModel.loadAlbums(forceLocalScan = true)
                                    MainTab.FAVORITES -> viewModel.refreshFavorites()
                                    MainTab.PEOPLE -> viewModel.loadPeople()
                                    MainTab.SEARCH -> viewModel.submitSearch()
                                }
                            },
                            onCycleColumns = viewModel::cycleGridColumns,
                            onOpenSettings = viewModel::openSettings
                        )
                    }
                },
                bottomBar = {
                    if (state.detailRoute == null) {
                        NavigationBar {
                            NavigationBarItem(
                                selected = state.activeTab == MainTab.PHOTOS,
                                onClick = { viewModel.selectTab(MainTab.PHOTOS) },
                                icon = { Icon(Icons.Default.PhotoLibrary, contentDescription = "Photos") },
                                label = { Text("Photos", maxLines = 1) }
                            )
                            NavigationBarItem(
                                selected = state.activeTab == MainTab.ALBUMS,
                                onClick = { viewModel.selectTab(MainTab.ALBUMS) },
                                icon = { Icon(Icons.Default.PhotoAlbum, contentDescription = "Albums") },
                                label = { Text("Albums", maxLines = 1) }
                            )
                            NavigationBarItem(
                                selected = state.activeTab == MainTab.FAVORITES,
                                onClick = { viewModel.selectTab(MainTab.FAVORITES) },
                                icon = { Icon(Icons.Default.Favorite, contentDescription = "Favorites") },
                                label = { Text("Favorites", maxLines = 1) }
                            )
                            NavigationBarItem(
                                selected = state.activeTab == MainTab.PEOPLE,
                                onClick = { viewModel.selectTab(MainTab.PEOPLE) },
                                icon = { Icon(Icons.Default.People, contentDescription = "People") },
                                label = { Text("People", maxLines = 1) }
                            )
                            NavigationBarItem(
                                selected = state.activeTab == MainTab.SEARCH,
                                onClick = { viewModel.selectTab(MainTab.SEARCH) },
                                icon = { Icon(Icons.Default.Search, contentDescription = "Search") },
                                label = { Text("Search", maxLines = 1) }
                            )
                        }
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    val detailRoute = state.detailRoute
                    if (detailRoute != null) {
                        DetailCollectionScreen(
                            route = detailRoute,
                            items = state.detailItems,
                            columns = state.serverConfig.gridColumns,
                            selectedItems = state.selectedItems,
                            isPickerMode = state.request.isPickerMode,
                            allowMultiple = state.request.allowMultiple,
                            isLoading = state.detailLoading,
                            isLoadingMore = state.detailLoadingMore,
                            hasMore = state.detailNextPage != null,
                            error = state.detailError,
                            onBack = viewModel::closeDetail,
                            onLoadMore = viewModel::loadMoreDetail,
                            onToggleSelect = viewModel::toggleSelection,
                            onOpenPreview = viewModel::openPreview
                        )
                    } else {
                        when (state.activeTab) {
                            MainTab.PHOTOS -> PhotosTabContent(
                                state = state,
                                permissionStatus = permissionStatus,
                                onRequestMediaPermissions = onRequestMediaPermissions,
                                onOpenSettings = viewModel::openSettings,
                                onSourceFilter = viewModel::setSourceFilter,
                                onTypeFilter = viewModel::setTypeFilter,
                                onRefresh = { viewModel.refreshTimeline(forceLocalScan = true) },
                                onLoadMore = viewModel::loadMoreTimeline,
                                onToggleSelect = viewModel::toggleSelection,
                                onOpenPreview = viewModel::openPreview
                            )

                            MainTab.ALBUMS -> AlbumsScreen(
                                segment = state.albumsSegment,
                                remoteAlbums = state.remoteAlbums,
                                localFolders = state.localFolders,
                                isConfigured = state.serverConfig.isConfigured,
                                isLoading = state.albumsLoading,
                                error = state.albumsError,
                                onSelectSegment = viewModel::setAlbumsSegment,
                                onOpenRemoteAlbum = viewModel::openRemoteAlbum,
                                onOpenLocalFolder = viewModel::openLocalFolder,
                                onRefresh = { viewModel.loadAlbums(forceLocalScan = true) },
                                onOpenSettings = viewModel::openSettings
                            )

                            MainTab.FAVORITES -> FavoritesTabContent(
                                state = state,
                                onRefresh = viewModel::refreshFavorites,
                                onLoadMore = viewModel::loadMoreFavorites,
                                onToggleSelect = viewModel::toggleSelection,
                                onOpenPreview = viewModel::openPreview
                            )

                            MainTab.PEOPLE -> PeopleScreen(
                                people = state.filteredPeople,
                                filterQuery = state.peopleFilterQuery,
                                isConfigured = state.serverConfig.isConfigured,
                                isLoading = state.peopleLoading,
                                error = state.peopleError,
                                onFilterChange = viewModel::setPeopleFilter,
                                onOpenPerson = viewModel::openPerson,
                                onRefresh = viewModel::loadPeople,
                                onOpenSettings = viewModel::openSettings
                            )

                            MainTab.SEARCH -> SearchScreen(
                                query = state.searchQuery,
                                mode = state.searchMode,
                                favoritesOnly = state.searchFavoritesOnly,
                                results = state.searchItems,
                                matchingPeople = state.searchMatchingPeople,
                                allPeople = state.people,
                                recentSearches = state.recentSearches,
                                columns = state.serverConfig.gridColumns,
                                selectedItems = state.selectedItems,
                                isPickerMode = state.request.isPickerMode,
                                allowMultiple = state.request.allowMultiple,
                                isLoading = state.searchLoading,
                                isLoadingMore = state.searchLoadingMore,
                                hasMore = state.searchNextPage != null,
                                error = state.searchError,
                                isConfigured = state.serverConfig.isConfigured,
                                onQueryChange = { viewModel.updateSearchQuery(it) },
                                onSubmitSearch = viewModel::submitSearch,
                                onSelectMode = viewModel::setSearchMode,
                                onToggleFavoritesOnly = viewModel::toggleSearchFavoritesOnly,
                                onSelectSuggestion = { viewModel.updateSearchQuery(it, immediate = true) },
                                onRemoveRecent = viewModel::removeRecentSearch,
                                onClearRecent = viewModel::clearRecentSearches,
                                onOpenPerson = viewModel::openPerson,
                                onLoadMore = viewModel::loadMoreSearch,
                                onToggleSelect = viewModel::toggleSelection,
                                onOpenPreview = viewModel::openPreview
                            )
                        }
                    }

                    // Floating Selection Bar
                    SelectionBottomBar(
                        selectedItems = state.selectedItems,
                        isPickerMode = state.request.isPickerMode,
                        onClear = viewModel::clearSelection,
                        onConfirm = { viewModel.resolveSelectedMedia(onSelectionResolved) },
                        modifier = Modifier.align(Alignment.BottomCenter)
                    )
                }
            }
        }

        // Full-Screen Preview Lightbox
        state.previewState?.let { preview ->
            PreviewOverlay(
                items = preview.items,
                initialIndex = preview.initialIndex,
                selectedIds = state.selectedIds,
                onToggleSelect = viewModel::toggleSelection,
                onPlayVideo = onPlayVideo,
                onClose = viewModel::closePreview
            )
        }

        // Download Progress Dialog
        state.downloadProgress?.let { progress ->
            DownloadProgressDialog(
                state = progress,
                onCancel = viewModel::cancelDownload
            )
        }

        // System Photo Picker Test Results Dialog
        if (!testPickedItems.isNullOrEmpty()) {
            PickerTestResultsDialog(
                items = testPickedItems,
                onTestAgain = {
                    onDismissTestResults()
                    onTestSystemPicker()
                },
                onDismiss = onDismissTestResults
            )
        }
    }
}

@Composable
private fun PickerTestResultsDialog(
    items: List<PickedTestItem>,
    onTestAgain: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Photo Picker Test (${items.size} selected)",
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(items, key = { it.uri.toString() }) { picked ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        AsyncImage(
                            model = picked.uri,
                            contentDescription = picked.displayName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(54.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = picked.displayName,
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${picked.mimeType} • ${FormatUtils.formatFileSize(picked.sizeBytes)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                            Text(
                                text = picked.uri.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Done")
            }
        },
        dismissButton = {
            TextButton(onClick = onTestAgain) {
                Text("Test Again")
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopBar(
    state: PickerUiState,
    onTestSystemPicker: () -> Unit,
    onRefresh: () -> Unit,
    onCycleColumns: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val title = when {
        state.request.isPickerMode -> {
            val typeLabel = when {
                state.request.allowImages && state.request.allowVideos -> "Pick Media"
                state.request.allowImages -> "Pick Photo"
                else -> "Pick Video"
            }
            if (state.request.allowMultiple && state.request.maxSelection < Int.MAX_VALUE) {
                "$typeLabel (max ${state.request.maxSelection})"
            } else {
                typeLabel
            }
        }
        else -> "Immich Picker"
    }

    val subtitle = when {
        state.serverConfig.isConfigured -> {
            val host = state.serverConfig.serverUrl.removePrefix("https://").removePrefix("http://")
            state.serverConfig.userEmail.ifBlank { host }
        }
        else -> "Local device only • Tap settings to connect Immich"
    }

    TopAppBar(
        title = {
            Column {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold)
                )
                Text(
                    text = subtitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        actions = {
            if (!state.request.isPickerMode) {
                TextButton(onClick = onTestSystemPicker) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(2.dp))
                    Text("Test")
                }
            }
            IconButton(onClick = onRefresh) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh")
            }
            IconButton(onClick = onCycleColumns) {
                Icon(Icons.Default.GridView, contentDescription = "Grid size")
            }
            IconButton(onClick = onOpenSettings) {
                Box {
                    Icon(Icons.Default.Settings, contentDescription = "Settings")
                    Box(
                        modifier = Modifier
                            .size(9.dp)
                            .align(Alignment.TopEnd)
                            .clip(CircleShape)
                            .background(
                                if (state.serverConfig.isConfigured) Color(0xFF10B981)
                                else Color(0xFFF59E0B)
                            )
                    )
                }
            }
        }
    )
}

@Composable
private fun PhotosTabContent(
    state: PickerUiState,
    permissionStatus: LocalPermissionStatus,
    onRequestMediaPermissions: () -> Unit,
    onOpenSettings: () -> Unit,
    onSourceFilter: (SourceFilter) -> Unit,
    onTypeFilter: (TypeFilter) -> Unit,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onToggleSelect: (MediaItem) -> Unit,
    onOpenPreview: (List<MediaItem>, Int) -> Unit
) {
    val displayedItems = state.filteredTimelineItems

    Column(modifier = Modifier.fillMaxSize()) {
        // Permission banner for ColorOS / Android 14-16 partial or denied access
        if (permissionStatus != LocalPermissionStatus.FULL) {
            Surface(
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Smartphone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = if (permissionStatus == LocalPermissionStatus.PARTIAL) {
                            "Partial local access active. Grant full access to deduplicate all local photos."
                        } else {
                            "Grant media access to include local storage without duplicates."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onRequestMediaPermissions) {
                        Text("Allow")
                    }
                }
            }
        }

        // Server connection prompt if not configured yet
        if (!state.serverConfig.isConfigured) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Connect your Immich server",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                        Text(
                            text = "Showing local storage now. Add your server URL & API key.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
                        )
                    }
                    Button(onClick = onOpenSettings) {
                        Text("Setup")
                    }
                }
            }
        }

        // Remote error banner (non-blocking — local items still work!)
        if (state.timelineError != null) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = state.timelineError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onRefresh) {
                        Text("Retry")
                    }
                }
            }
        }

        // Filter Chips + Dedup Summary
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = state.sourceFilter == SourceFilter.ALL,
                onClick = { onSourceFilter(SourceFilter.ALL) },
                label = { Text("All (${state.timelineItems.size})") }
            )
            FilterChip(
                selected = state.sourceFilter == SourceFilter.LOCAL_ONLY,
                onClick = { onSourceFilter(SourceFilter.LOCAL_ONLY) },
                label = { Text("On Device") },
                leadingIcon = {
                    Icon(Icons.Default.Smartphone, contentDescription = null, modifier = Modifier.size(15.dp))
                }
            )
            if (state.serverConfig.isConfigured) {
                FilterChip(
                    selected = state.sourceFilter == SourceFilter.REMOTE_ONLY,
                    onClick = { onSourceFilter(SourceFilter.REMOTE_ONLY) },
                    label = { Text("Immich Only") },
                    leadingIcon = {
                        Icon(Icons.Default.Cloud, contentDescription = null, modifier = Modifier.size(15.dp))
                    }
                )
            }
            if (state.request.allowImages && state.request.allowVideos) {
                FilterChip(
                    selected = state.typeFilter == TypeFilter.PHOTOS,
                    onClick = {
                        onTypeFilter(if (state.typeFilter == TypeFilter.PHOTOS) TypeFilter.ALL else TypeFilter.PHOTOS)
                    },
                    label = { Text("Photos") }
                )
                FilterChip(
                    selected = state.typeFilter == TypeFilter.VIDEOS,
                    onClick = {
                        onTypeFilter(if (state.typeFilter == TypeFilter.VIDEOS) TypeFilter.ALL else TypeFilter.VIDEOS)
                    },
                    label = { Text("Videos") }
                )
            }
        }

        if (state.timelineLoading && displayedItems.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        } else if (displayedItems.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("No media items found", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    TextButton(onClick = onRefresh) {
                        Text("Refresh")
                    }
                }
            }
        } else {
            MediaGrid(
                items = displayedItems,
                columns = state.serverConfig.gridColumns,
                selectedItems = state.selectedItems,
                isPickerMode = state.request.isPickerMode,
                allowMultiple = state.request.allowMultiple,
                groupByDate = true,
                isLoadingMore = state.timelineLoadingMore,
                hasMore = state.timelineNextPage != null,
                onLoadMore = onLoadMore,
                onToggleSelect = onToggleSelect,
                onOpenPreview = onOpenPreview,
                headerContent = if (state.dedupStats.syncedCount > 0) {
                    { DedupBadgeRow(stats = state.dedupStats) }
                } else null
            )
        }
    }
}

@Composable
private fun DedupBadgeRow(stats: DedupStats) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = Icons.Default.CloudDone,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(15.dp)
        )
        Text(
            text = "${stats.syncedCount} synced (deduplicated) • ${stats.remoteOnlyCount} cloud • ${stats.localOnlyCount} device-only",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FavoritesTabContent(
    state: PickerUiState,
    onRefresh: () -> Unit,
    onLoadMore: () -> Unit,
    onToggleSelect: (MediaItem) -> Unit,
    onOpenPreview: (List<MediaItem>, Int) -> Unit
) {
    when {
        state.favoritesLoading && state.favoriteItems.isEmpty() -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        state.favoritesError != null && state.favoriteItems.isEmpty() -> {
            ErrorRetryPrompt(error = state.favoritesError, onRetry = onRefresh)
        }
        state.favoriteItems.isEmpty() -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        Icons.Default.Favorite,
                        contentDescription = null,
                        modifier = Modifier.size(48.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("No favorite media yet", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "Favorites from Immich and your device appear here.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        else -> {
            MediaGrid(
                items = state.favoriteItems,
                columns = state.serverConfig.gridColumns,
                selectedItems = state.selectedItems,
                isPickerMode = state.request.isPickerMode,
                allowMultiple = state.request.allowMultiple,
                groupByDate = true,
                isLoadingMore = state.favoritesLoadingMore,
                hasMore = state.favoritesNextPage != null,
                onLoadMore = onLoadMore,
                onToggleSelect = onToggleSelect,
                onOpenPreview = onOpenPreview
            )
        }
    }
}
