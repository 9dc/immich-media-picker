package com.immichpicker.app.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.OpenInFull
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.immichpicker.app.data.local.LocalVideoThumbRequest
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.MediaSource
import com.immichpicker.app.data.model.MediaType
import com.immichpicker.app.ui.util.FormatUtils
import com.immichpicker.app.viewmodel.DownloadProgressState

sealed interface GridEntry {
    data class Header(val title: String) : GridEntry
    data class Tile(val item: MediaItem, val flatIndex: Int) : GridEntry
}

fun buildDateGroupedEntries(items: List<MediaItem>): List<GridEntry> {
    if (items.isEmpty()) return emptyList()
    val now = System.currentTimeMillis()
    val out = ArrayList<GridEntry>(items.size + 16)
    var lastHeader: String? = null
    items.forEachIndexed { idx, item ->
        val header = FormatUtils.dateSectionHeader(item.timestampMs, now)
        if (header != lastHeader) {
            out.add(GridEntry.Header(header))
            lastHeader = header
        }
        out.add(GridEntry.Tile(item, idx))
    }
    return out
}

fun thumbnailModelFor(item: MediaItem): Any? {
    // Prefer local thumbnail for instant zero-network display on local & synced photos
    if (item.localUri != null) {
        return if (item.type == MediaType.VIDEO) {
            // For synced videos, Immich's thumbnail URL is tiny & fast, but local frame works offline too
            item.thumbnailUrl ?: LocalVideoThumbRequest(item.localUri)
        } else {
            item.localUri
        }
    }
    return item.thumbnailUrl
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MediaGrid(
    items: List<MediaItem>,
    columns: Int,
    selectedItems: List<MediaItem>,
    isPickerMode: Boolean,
    allowMultiple: Boolean,
    groupByDate: Boolean,
    isLoadingMore: Boolean,
    hasMore: Boolean,
    onLoadMore: () -> Unit,
    onToggleSelect: (MediaItem) -> Unit,
    onOpenPreview: (List<MediaItem>, Int) -> Unit,
    modifier: Modifier = Modifier,
    bottomPaddingDp: Int = 96,
    headerContent: (@Composable () -> Unit)? = null
) {
    val gridState = rememberLazyGridState()
    val selectedIndexMap = remember(selectedItems) {
        selectedItems.mapIndexed { idx, item -> item.id to (idx + 1) }.toMap()
    }
    val hasActiveSelection = selectedItems.isNotEmpty()
    val entries = remember(items, groupByDate) {
        if (groupByDate) buildDateGroupedEntries(items)
        else items.mapIndexed { idx, item -> GridEntry.Tile(item, idx) }
    }

    val shouldLoadMore by remember(hasMore, isLoadingMore, entries.size) {
        derivedStateOf {
            if (!hasMore || isLoadingMore || entries.isEmpty()) return@derivedStateOf false
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= entries.size - (columns * 5)
        }
    }

    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) onLoadMore()
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 4.dp,
            end = 4.dp,
            top = 4.dp,
            bottom = bottomPaddingDp.dp
        ),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        if (headerContent != null) {
            item(key = "__grid_header__", span = { GridItemSpan(maxLineSpan) }) {
                headerContent()
            }
        }

        itemsIndexed(
            items = entries,
            key = { index, entry ->
                when (entry) {
                    is GridEntry.Header -> "hdr_${entry.title}_$index"
                    is GridEntry.Tile -> entry.item.id
                }
            },
            span = { _, entry ->
                when (entry) {
                    is GridEntry.Header -> GridItemSpan(maxLineSpan)
                    is GridEntry.Tile -> GridItemSpan(1)
                }
            }
        ) { _, entry ->
            when (entry) {
                is GridEntry.Header -> {
                    Text(
                        text = entry.title,
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }

                is GridEntry.Tile -> {
                    val item = entry.item
                    val selNum = selectedIndexMap[item.id]
                    val isSelected = selNum != null
                    MediaGridTile(
                        item = item,
                        selectionNumber = selNum,
                        showSelectionRing = isPickerMode || hasActiveSelection,
                        showNumber = allowMultiple || !isPickerMode,
                        onClick = {
                            if (isPickerMode || hasActiveSelection) {
                                onToggleSelect(item)
                            } else {
                                onOpenPreview(items, entry.flatIndex)
                            }
                        },
                        onLongClick = {
                            if (isPickerMode) {
                                onOpenPreview(items, entry.flatIndex)
                            } else {
                                onToggleSelect(item)
                            }
                        },
                        onExpandClick = {
                            onOpenPreview(items, entry.flatIndex)
                        },
                        isSelected = isSelected
                    )
                }
            }
        }

        if (isLoadingMore) {
            item(key = "__loading_more__", span = { GridItemSpan(maxLineSpan) }) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGridTile(
    item: MediaItem,
    selectionNumber: Int?,
    showSelectionRing: Boolean,
    showNumber: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onExpandClick: () -> Unit
) {
    val primaryColor = MaterialTheme.colorScheme.primary
    val model = remember(item.id, item.localUri, item.thumbnailUrl) { thumbnailModelFor(item) }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(if (isSelected) 10.dp else 4.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .then(
                if (isSelected) Modifier.border(2.5.dp, primaryColor, RoundedCornerShape(10.dp))
                else Modifier
            )
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
    ) {
        AsyncImage(
            model = model,
            contentDescription = item.displayName,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .padding(if (isSelected) 3.dp else 0.dp)
                .clip(RoundedCornerShape(if (isSelected) 7.dp else 0.dp))
        )

        // Subtle bottom scrim for legibility of icons & video duration
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(34.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.55f))
                    )
                )
        )

        // Top-right selection badge
        if (showSelectionRing) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(
                        if (isSelected) primaryColor else Color.Black.copy(alpha = 0.35f)
                    )
                    .border(
                        width = 1.5.dp,
                        color = if (isSelected) primaryColor else Color.White.copy(alpha = 0.9f),
                        shape = CircleShape
                    ),
                contentAlignment = Alignment.Center
            ) {
                if (isSelected) {
                    if (showNumber && selectionNumber != null) {
                        Text(
                            text = selectionNumber.toString(),
                            color = MaterialTheme.colorScheme.onPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = "Selected",
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }

        // Top-left preview button when selected (lets user inspect before picking)
        if (isSelected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .size(24.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.5f))
                    .combinedClickable(onClick = onExpandClick),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.OpenInFull,
                    contentDescription = "Preview",
                    tint = Color.White,
                    modifier = Modifier.size(13.dp)
                )
            }
        }

        // Bottom-left source + favorite badges
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = 5.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            val sourceIcon = when (item.source) {
                MediaSource.SYNCED -> Icons.Default.CloudDone
                MediaSource.REMOTE -> Icons.Default.Cloud
                MediaSource.LOCAL -> Icons.Default.Smartphone
            }
            val sourceTint = when (item.source) {
                MediaSource.SYNCED -> Color(0xFF6EE7B7)
                MediaSource.REMOTE -> Color(0xFF93C5FD)
                MediaSource.LOCAL -> Color.White.copy(alpha = 0.9f)
            }
            Icon(
                imageVector = sourceIcon,
                contentDescription = item.source.name,
                tint = sourceTint,
                modifier = Modifier.size(13.dp)
            )
            if (item.isFavorite) {
                Icon(
                    imageVector = Icons.Default.Favorite,
                    contentDescription = "Favorite",
                    tint = Color(0xFFFCA5A5),
                    modifier = Modifier.size(12.dp)
                )
            }
        }

        // Bottom-right video duration
        if (item.type == MediaType.VIDEO) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(horizontal = 5.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = "Video",
                    tint = Color.White,
                    modifier = Modifier.size(14.dp)
                )
                if (item.durationMs > 0L) {
                    Text(
                        text = FormatUtils.formatDuration(item.durationMs),
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }
}

@Composable
fun SelectionBottomBar(
    selectedItems: List<MediaItem>,
    isPickerMode: Boolean,
    onClear: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = selectedItems.isNotEmpty(),
        enter = slideInVertically { it } + fadeIn(),
        exit = slideOutVertically { it } + fadeOut(),
        modifier = modifier
    ) {
        Surface(
            tonalElevation = 8.dp,
            shadowElevation = 10.dp,
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClear, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Clear selection")
                }

                LazyRow(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(selectedItems.takeLast(6), key = { it.id }) { item ->
                        AsyncImage(
                            model = thumbnailModelFor(item),
                            contentDescription = item.displayName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surface)
                        )
                    }
                }

                Spacer(Modifier.width(8.dp))

                Button(
                    onClick = onConfirm,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    if (!isPickerMode) {
                        Icon(
                            imageVector = Icons.Default.Share,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text("Share (${selectedItems.size})")
                    } else {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (selectedItems.size == 1) "Select" else "Select (${selectedItems.size})"
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun DownloadProgressDialog(
    state: DownloadProgressState,
    onCancel: () -> Unit
) {
    AlertDialog(
        onDismissRequest = {},
        title = {
            Text(
                text = "Preparing media (${state.currentIndex}/${state.totalCount})",
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = state.itemName,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (state.fraction >= 0f) {
                    LinearProgressIndicator(
                        progress = { state.fraction.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Cancel")
            }
        }
    )
}
