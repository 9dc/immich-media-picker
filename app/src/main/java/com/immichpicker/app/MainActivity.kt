package com.immichpicker.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.immichpicker.app.data.model.MediaItem
import com.immichpicker.app.data.model.PickerRequest
import com.immichpicker.app.data.repository.ResolvedMediaUri
import com.immichpicker.app.ui.screens.LocalPermissionStatus
import com.immichpicker.app.ui.screens.PickedTestItem
import com.immichpicker.app.ui.screens.PickerRootScreen
import com.immichpicker.app.ui.theme.ImmichPickerTheme
import com.immichpicker.app.viewmodel.PickerViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val app: ImmichPickerApplication
        get() = application as ImmichPickerApplication

    private val viewModel: PickerViewModel by viewModels {
        PickerViewModel.Factory(
            repository = app.repository,
            initialRequest = parsePickerRequest(intent)
        )
    }

    private var permissionStatus by mutableStateOf(LocalPermissionStatus.DENIED)
    private var testPickedItems by mutableStateOf<List<PickedTestItem>?>(null)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionStatus = evaluateMediaPermissionStatus()
        viewModel.onPermissionsChanged()
    }

    private val testPhotoPickerLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        if (uris.isNotEmpty()) {
            testPickedItems = uris.map { inspectPickedUri(it) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        permissionStatus = evaluateMediaPermissionStatus()
        if (permissionStatus == LocalPermissionStatus.DENIED) {
            requestMediaPermissions()
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_SETTINGS, false) == true) {
            viewModel.openSettings()
        }

        setContent {
            ImmichPickerTheme {
                PickerRootScreen(
                    viewModel = viewModel,
                    permissionStatus = permissionStatus,
                    testPickedItems = testPickedItems,
                    onDismissTestResults = { testPickedItems = null },
                    onTestSystemPicker = ::launchTestPhotoPicker,
                    onOpenCloudMediaSettings = ::openCloudMediaSettings,
                    onRequestMediaPermissions = ::requestMediaPermissions,
                    onOpenAppSettings = ::openAppInfoSettings,
                    onPlayVideo = ::playVideoItem,
                    onSelectionResolved = ::handleResolvedSelection
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val updated = evaluateMediaPermissionStatus()
        if (updated != permissionStatus) {
            permissionStatus = updated
            viewModel.onPermissionsChanged()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        viewModel.updatePickerRequest(parsePickerRequest(intent))
        if (intent.getBooleanExtra(EXTRA_OPEN_SETTINGS, false)) {
            viewModel.openSettings()
        }
    }

    private fun parsePickerRequest(intent: Intent?): PickerRequest {
        if (intent == null) return PickerRequest()
        val action = intent.action ?: return PickerRequest()
        val isPicker = action == Intent.ACTION_GET_CONTENT ||
            action == Intent.ACTION_PICK ||
            action == MediaStore.ACTION_PICK_IMAGES ||
            action == "android.provider.action.PICK_IMAGES"

        if (!isPicker) return PickerRequest(isPickerMode = false)

        val extraMax = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            intent.hasExtra(MediaStore.EXTRA_PICK_IMAGES_MAX)
        ) {
            intent.getIntExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 1).coerceAtLeast(1)
        } else {
            null
        }

        val allowMultiple = intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false) ||
            (extraMax != null && extraMax > 1)
        val maxSelection = when {
            extraMax != null -> extraMax
            allowMultiple -> Int.MAX_VALUE
            else -> 1
        }

        val mimeTypes = buildList {
            intent.type?.let { add(it) }
            intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.let { addAll(it) }
        }.map { it.lowercase() }

        val (allowImages, allowVideos) = if (mimeTypes.isEmpty()) {
            true to true
        } else {
            val wildcard = mimeTypes.any { it == "*/*" || it == "vnd.android.cursor.dir/*" }
            val img = wildcard || mimeTypes.any { it.startsWith("image/") || it.contains("cursor.dir/image") }
            val vid = wildcard || mimeTypes.any { it.startsWith("video/") || it.contains("cursor.dir/video") }
            if (!img && !vid) true to true else img to vid
        }

        return PickerRequest(
            isPickerMode = true,
            allowMultiple = allowMultiple,
            maxSelection = maxSelection,
            allowImages = allowImages,
            allowVideos = allowVideos,
            callingPackage = callingPackage
        )
    }

    private fun handleResolvedSelection(resolved: List<ResolvedMediaUri>) {
        if (resolved.isEmpty()) return
        val isPicker = viewModel.uiState.value.request.isPickerMode
        if (isPicker) {
            finishWithPickedMedia(resolved)
        } else {
            shareMediaToOtherApps(resolved)
        }
    }

    private fun finishWithPickedMedia(resolved: List<ResolvedMediaUri>) {
        val first = resolved.first()
        val clip = ClipData.newUri(contentResolver, first.item.displayName, first.uri)
        for (i in 1 until resolved.size) {
            clip.addItem(ClipData.Item(resolved[i].uri))
        }
        val resultIntent = Intent().apply {
            data = first.uri
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        setResult(Activity.RESULT_OK, resultIntent)
        finish()
    }

    private fun shareMediaToOtherApps(resolved: List<ResolvedMediaUri>) {
        val shareIntent = if (resolved.size == 1) {
            val single = resolved.first()
            Intent(Intent.ACTION_SEND).apply {
                type = single.mimeType
                putExtra(Intent.EXTRA_STREAM, single.uri)
                clipData = ClipData.newUri(contentResolver, single.item.displayName, single.uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            val uris = ArrayList<Uri>(resolved.map { it.uri })
            val allImages = resolved.all { it.mimeType.startsWith("image/") }
            val allVideos = resolved.all { it.mimeType.startsWith("video/") }
            val commonMime = when {
                allImages -> "image/*"
                allVideos -> "video/*"
                else -> "*/*"
            }
            val clip = ClipData.newUri(contentResolver, resolved.first().item.displayName, resolved.first().uri)
            for (i in 1 until resolved.size) {
                clip.addItem(ClipData.Item(resolved[i].uri))
            }
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = commonMime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        startActivity(Intent.createChooser(shareIntent, "Share media"))
        viewModel.clearSelection()
    }

    private fun playVideoItem(item: MediaItem) {
        lifecycleScope.launch {
            runCatching {
                val resolved = app.repository.resolveItemsForPicking(listOf(item)).first()
                val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(resolved.uri, resolved.mimeType)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(viewIntent)
            }
        }
    }

    private fun requiredMediaPermissions(): Array<String> {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
            )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO
            )
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    private fun evaluateMediaPermissionStatus(): LocalPermissionStatus {
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> {
                val img = isGranted(Manifest.permission.READ_MEDIA_IMAGES)
                val vid = isGranted(Manifest.permission.READ_MEDIA_VIDEO)
                val selected = isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                when {
                    img && vid -> LocalPermissionStatus.FULL
                    img || vid || selected -> LocalPermissionStatus.PARTIAL
                    else -> LocalPermissionStatus.DENIED
                }
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                val img = isGranted(Manifest.permission.READ_MEDIA_IMAGES)
                val vid = isGranted(Manifest.permission.READ_MEDIA_VIDEO)
                when {
                    img && vid -> LocalPermissionStatus.FULL
                    img || vid -> LocalPermissionStatus.PARTIAL
                    else -> LocalPermissionStatus.DENIED
                }
            }
            else -> {
                if (isGranted(Manifest.permission.READ_EXTERNAL_STORAGE)) LocalPermissionStatus.FULL
                else LocalPermissionStatus.DENIED
            }
        }
    }

    private fun isGranted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun requestMediaPermissions() {
        permissionLauncher.launch(requiredMediaPermissions())
    }

    private fun openAppInfoSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null)
        )
        startActivity(intent)
    }

    private fun launchTestPhotoPicker() {
        testPhotoPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
        )
    }

    private fun openCloudMediaSettings() {
        runCatching {
            startActivity(Intent("android.provider.action.PICK_IMAGES_SETTINGS"))
        }
    }

    private fun inspectPickedUri(uri: Uri): PickedTestItem {
        var displayName = uri.lastPathSegment ?: "Picked item"
        var sizeBytes = 0L
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) cursor.getString(nameIdx)?.let { displayName = it }
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) sizeBytes = cursor.getLong(sizeIdx)
                }
            }
        }
        val mimeType = contentResolver.getType(uri) ?: "unknown"
        return PickedTestItem(
            uri = uri,
            displayName = displayName,
            mimeType = mimeType,
            sizeBytes = sizeBytes
        )
    }

    companion object {
        const val EXTRA_OPEN_SETTINGS = "com.immichpicker.app.EXTRA_OPEN_SETTINGS"
    }
}
