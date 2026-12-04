package com.lightphone.chats.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.lightphone.chats.AndroidPhotoCodec
import com.lightphone.chats.BuildConfig
import com.lightphone.chats.ChatClient
import com.lightphone.chats.MAX_GALLERY_PHOTOS
import com.lightphone.chats.PhotoPermissionState
import com.lightphone.chats.encodePhotoFromStreams
import com.lightphone.chats.mapGalleryItems
import com.lightphone.chats.resolvePhotoPermission
import com.thelightphone.sdk.LightMedia
import com.thelightphone.sdk.LightScreen
import com.thelightphone.sdk.LightViewModel
import com.thelightphone.sdk.PermissionRequestLauncher
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SealedLightContext
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.checkPermission
import com.thelightphone.sdk.rememberPermissionRequestLauncher
import com.thelightphone.sdk.shared.LightServiceMethod
import com.thelightphone.sdk.shared.getOrNull
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightLazyScrollView
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * LightScreen photo picker for attaching an image to [roomId].
 *
 * Uses [SealedLightContext.media] to list device images and decode thumbnails,
 * requests READ_MEDIA_IMAGES via the SDK permission flow, streams downsampled
 * EXIF-oriented JPEG encoding off the main thread, and sends via [ChatClient.sendPhoto].
 */
class PickPhotoScreen(
    sealedActivity: SealedLightActivity,
    private val roomId: String,
) : LightScreen<Unit, PickPhotoViewModel>(sealedActivity) {

    override val viewModelClass: Class<PickPhotoViewModel>
        get() = PickPhotoViewModel::class.java

    override fun createViewModel(): PickPhotoViewModel =
        PickPhotoViewModel(roomId, lightContext)

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val mediaLauncher = rememberPermissionRequestLauncher(PERMISSION)
        LaunchedEffect(mediaLauncher) { viewModel.begin(mediaLauncher) }

        val permissionState = viewModel.permissionState.value
        val loadingPhotos = viewModel.loadingPhotos.value
        val photos = viewModel.photos.value
        val sendingItemId = viewModel.sendingItemId.value
        val sendError = viewModel.sendError.value
        val failedItem = viewModel.failedItem.value
        val sending = sendingItemId != null

        LightTheme(colors = themeColors) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                LightTopBar(
                    leftButton = LightBarButton.LightIcon(
                        icon = LightIcons.BACK,
                        onClick = { goBack() },
                        contentDescription = "Back",
                    ),
                    center = LightTopBarCenter.Text("Photos"),
                )
                if (sendError != null && !sending) {
                    val canRetry = failedItem != null
                    LightText(
                        text = sendError,
                        variant = LightTextVariant.Detail,
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (canRetry) {
                                    Modifier.lightClickable(
                                        onClick = { viewModel.retryFailedPick { goBack() } },
                                    )
                                } else {
                                    Modifier
                                },
                            )
                            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 12.dp),
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    when {
                        sending -> CenteredStatusText("Sending…", lighten = false)
                        permissionState == PhotoPermissionState.Denied ->
                            CenteredStatusText("Photo access is needed to pick a photo.")
                        permissionState != PhotoPermissionState.Granted -> Unit
                        loadingPhotos -> CenteredStatusText("Loading photos…")
                        photos.isEmpty() -> CenteredStatusText("No photos on this device.")
                        else -> LightLazyScrollView(
                            uniformItemHeightGridUnits = 4f,
                        ) {
                            items(photos, key = { it.id }) { photo ->
                                PhotoRow(
                                    photo = photo,
                                    media = lightContext.media,
                                    enabled = !sending,
                                    onPick = { viewModel.pickPhoto(photo) { goBack() } },
                                )
                            }
                        }
                    }
                }
                LightBottomBar(
                    modifier = Modifier.navigationBarsPadding(),
                    items = if (permissionState == PhotoPermissionState.Denied && !sending) {
                        listOf(
                            null,
                            LightBarButton.Text(
                                text = "ALLOW",
                                onClick = { viewModel.retryPermission() },
                            ),
                            null,
                        )
                    } else {
                        listOf(null, null, null)
                    },
                )
            }
        }
    }

    companion object {
        internal const val PERMISSION = "android.permission.READ_MEDIA_IMAGES"
    }
}

@Composable
private fun CenteredStatusText(
    text: String,
    lighten: Boolean = true,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 2f.gridUnitsAsDp()),
        contentAlignment = Alignment.Center,
    ) {
        LightText(
            text = text,
            variant = LightTextVariant.Copy,
            lighten = lighten,
            align = TextAlign.Center,
        )
    }
}

@Composable
private fun PhotoRow(
    photo: LightMedia.Item.Image,
    media: LightMedia,
    enabled: Boolean,
    onPick: () -> Unit,
) {
    var thumb by remember(photo.id) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(photo.id) {
        thumb = try {
            media.decodeImage(photo)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .lightClickable(enabled = enabled, onClick = onPick)
            .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.size(48.dp)) {
            val bitmap = thumb
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = photo.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        LightText(
            text = photo.name,
            variant = LightTextVariant.Paragraph,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 1.5f.gridUnitsAsDp()),
        )
    }
}

class PickPhotoViewModel(
    private val roomId: String,
    private val lightContext: SealedLightContext,
) : LightViewModel<Unit>() {

    val permissionState = mutableStateOf(PhotoPermissionState.Checking)
    val loadingPhotos = mutableStateOf(false)
    val photos = mutableStateOf<List<LightMedia.Item.Image>>(emptyList())
    val sendingItemId = mutableStateOf<Long?>(null)
    val sendError = mutableStateOf<String?>(null)
    val failedItem = mutableStateOf<LightMedia.Item.Image?>(null)

    private var permissionLauncher: PermissionRequestLauncher? = null
    private var awaitingPermission = false
    private var initialized = false

    override fun onAppPause() {
        super.onAppPause()
        ChatClient.stopSync()
    }

    override fun onScreenShow(screen: SimpleLightScreen<Unit>) {
        super.onScreenShow(screen)
        ChatClient.startSync()
        if (awaitingPermission) {
            awaitingPermission = false
            checkPermissionAndLoad(fromPromptReturn = true)
        } else if (permissionState.value == PhotoPermissionState.Denied) {
            checkPermissionAndLoad(fromPromptReturn = true)
        }
    }

    /** Runs the initial permission check once when the screen composes. */
    fun begin(launcher: PermissionRequestLauncher?) {
        permissionLauncher = launcher
        if (initialized) return
        initialized = true
        checkPermissionAndLoad(fromPromptReturn = false)
    }

    /** Re-requests READ_MEDIA_IMAGES when the user taps ALLOW after a denial. */
    fun retryPermission() {
        checkPermissionAndLoad(fromPromptReturn = false)
    }

    private fun checkPermissionAndLoad(fromPromptReturn: Boolean) {
        viewModelScope.launch {
            val result = checkPermission(PickPhotoScreen.PERMISSION).getOrNull()?.permissionResult
            if (result == null) {
                // In release builds never bypass the SDK permission check.
                // On a debug emulator without com.lightos installed, Android
                // Context.checkSelfPermission is plugin-blocked in tool code,
                // so debug builds fall back to checking whether MediaStore
                // exposes images (empty when READ_MEDIA_IMAGES is not granted).
                if (BuildConfig.DEBUG) {
                    val probed = loadGalleryItems()
                    if (probed.isNotEmpty()) {
                        photos.value = probed
                        loadingPhotos.value = false
                        permissionState.value = PhotoPermissionState.Granted
                        return@launch
                    }
                }
                permissionState.value = PhotoPermissionState.Denied
                return@launch
            }
            val granted = result == LightServiceMethod.GetPermission.Result.Granted
            val canLaunch = permissionLauncher != null &&
                result != LightServiceMethod.GetPermission.Result.BlockedByServer
            val next = resolvePhotoPermission(
                granted = granted,
                canLaunchPrompt = canLaunch,
                fromPromptReturn = fromPromptReturn,
            )
            permissionState.value = next
            when (next) {
                PhotoPermissionState.Granted -> loadPhotos()
                PhotoPermissionState.Requesting -> {
                    awaitingPermission = true
                    permissionLauncher?.launch()
                }
                PhotoPermissionState.Denied,
                PhotoPermissionState.Checking,
                -> Unit
            }
        }
    }

    private fun loadPhotos() {
        loadingPhotos.value = true
        sendError.value = null
        failedItem.value = null
        viewModelScope.launch {
            photos.value = loadGalleryItems()
            loadingPhotos.value = false
        }
    }

    private suspend fun loadGalleryItems(): List<LightMedia.Item.Image> {
        val loaded = withContext(Dispatchers.IO) {
            try {
                lightContext.media.loadImages(limit = MAX_GALLERY_PHOTOS).items
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "loadImages failed", e)
                emptyList()
            }
        }
        return mapGalleryItems(loaded, MAX_GALLERY_PHOTOS)
    }

    /** Retries sending the last photo whose upload failed. */
    fun retryFailedPick(onSent: () -> Unit) {
        val item = failedItem.value ?: return
        android.util.Log.i(TAG, "Retrying photo send: id=${item.id} name=${item.name}")
        pickPhoto(item, onSent)
    }

    /** Streams downsampled EXIF-oriented JPEG encode and sends [item] off the main thread. */
    fun pickPhoto(item: LightMedia.Item.Image, onSent: () -> Unit) {
        if (sendingItemId.value != null) return
        sendingItemId.value = item.id
        sendError.value = null
        viewModelScope.launch {
            val sent = withContext(Dispatchers.IO) {
                try {
                    val payload = encodePhotoFromStreams(
                        fileName = item.name,
                        codec = AndroidPhotoCodec,
                    ) { block ->
                        lightContext.media.readItem(item) { input -> block(input) }
                    } ?: return@withContext false
                    android.util.Log.i(
                        TAG,
                        "Encoded photo: name=${payload.fileName} ${payload.width}x${payload.height} bytes=${payload.jpeg.size}",
                    )
                    ChatClient.sendPhoto(roomId, payload)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "pickPhoto failed", e)
                    false
                }
            }
            sendingItemId.value = null
            if (sent) {
                failedItem.value = null
                onSent()
            } else {
                failedItem.value = item
                sendError.value = "Couldn't send photo — tap to retry."
            }
        }
    }

    companion object {
        private const val TAG = "PickPhoto"
    }
}
