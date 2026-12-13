package com.fenleon.chats.screens

import android.graphics.BitmapFactory
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import com.fenleon.chats.AndroidPhotoCodec
import com.fenleon.chats.BuildConfig
import com.fenleon.chats.ChatClient
import com.fenleon.chats.MAX_GALLERY_PHOTOS
import com.fenleon.chats.PhotoPermissionState
import com.fenleon.chats.encodePhotoFromStreams
import com.fenleon.chats.mapGalleryItems
import com.fenleon.chats.resolvePhotoPermission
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
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.gridUnitsAsDp
import com.thelightphone.sdk.ui.lightClickable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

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
        // The app's gesture buzz: tile taps and the long-press that enters
        // multiselect (same feel as the room-list long-press).
        val buzz = rememberHapticBuzz()
        val mediaLauncher = rememberPermissionRequestLauncher(PERMISSION)
        LaunchedEffect(mediaLauncher) { viewModel.begin(mediaLauncher) }

        val permissionState = viewModel.permissionState.value
        val loadingPhotos = viewModel.loadingPhotos.value
        val photos = viewModel.photos.value
        val sendingItemId = viewModel.sendingItemId.value
        val sendError = viewModel.sendError.value
        val failedItem = viewModel.failedItem.value
        val sending = sendingItemId != null
        // The tile the user tapped; non-null shows the fullscreen preview
        // (image + SEND, back returns to the grid).
        var selected by remember { mutableStateOf<LightMedia.Item.Image?>(null) }
        // Multiselect: a long-press adds the tile here; a non-empty set means
        // every other tile dims. Tapping toggles; the bottom X clears it.
        var selectedIds by remember { mutableStateOf<Set<Long>>(emptySet()) }
        val selecting = selectedIds.isNotEmpty()

        LightTheme(colors = themeColors) {
            val picked = selected
            if (picked != null) {
                LaunchedEffect(picked.id) { viewModel.requestPreview(picked) }
                PhotoPreview(
                    photo = picked,
                    thumbnail = viewModel.preview.value ?: viewModel.thumbnails[picked.id],
                    sending = sending,
                    error = sendError,
                    canRetry = failedItem?.id == picked.id,
                    onRetry = { viewModel.retryFailedPick { goBack() } },
                    onBack = { selected = null },
                    onSend = { viewModel.pickPhoto(picked) { goBack() } },
                )
            } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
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
                        permissionState == PhotoPermissionState.Denied -> CenteredStatusText(
                            text = "Photo access is needed to pick a photo.\nTap to allow",
                            onClick = { viewModel.retryPermission() },
                        )
                        permissionState != PhotoPermissionState.Granted -> Unit
                        loadingPhotos -> CenteredStatusText("Loading photos…")
                        photos.isEmpty() -> CenteredStatusText("No photos on this device.")
                        else -> PhotoGrid(
                            photos = photos,
                            thumbnails = viewModel.thumbnails,
                            selectedIds = selectedIds,
                            enabled = !sending,
                            onNeedThumbnail = viewModel::requestThumbnail,
                            onTap = { photo ->
                                buzz()
                                if (selecting) {
                                    selectedIds = if (photo.id in selectedIds) {
                                        selectedIds - photo.id
                                    } else {
                                        selectedIds + photo.id
                                    }
                                } else {
                                    selected = photo
                                }
                            },
                            onLongPress = { photo ->
                                buzz()
                                selectedIds = selectedIds + photo.id
                            },
                        )
                    }
                }
                LightBottomBar(
                    modifier = Modifier.navigationBarsPadding(),
                    items = if (selecting) {
                        if (sending) {
                            listOf(LightBarButton.Text(text = "sending", onClick = null))
                        } else {
                            val sendSelection = {
                                viewModel.sendAll(photos.filter { it.id in selectedIds }) { goBack() }
                            }
                            listOf(
                                LightBarButton.LightIcon(
                                    icon = LightIcons.CLOSE,
                                    onClick = { selectedIds = emptySet() },
                                    contentDescription = "Cancel selection",
                                ),
                                null,
                                LightBarButton.LightIcon(
                                    icon = LightIcons.SEND,
                                    onClick = sendSelection,
                                    contentDescription = "Send",
                                ),
                            )
                        }
                    } else {
                        listOf(
                            LightBarButton.Text(
                                text = "CANCEL",
                                onClick = { goBack() },
                            ),
                        )
                    },
                )
            }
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
    onClick: (() -> Unit)? = null,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(if (onClick != null) Modifier.lightClickable(onClick = onClick) else Modifier)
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

/**
 * The native LP3 picker's layout: a full-bleed 3-column grid of square tiles
 * (nine per screen at 1080 px) with an overlay scrollbar that fades in while
 * scrolling and out shortly after it stops. Tiles show a light/dark grey
 * checker placeholder until their thumbnail decodes, then cross-fade to the
 * photo.
 */
@Composable
private fun PhotoGrid(
    photos: List<LightMedia.Item.Image>,
    thumbnails: Map<Long, ImageBitmap>,
    selectedIds: Set<Long>,
    enabled: Boolean,
    onNeedThumbnail: (LightMedia.Item.Image) -> Unit,
    onTap: (LightMedia.Item.Image) -> Unit,
    onLongPress: (LightMedia.Item.Image) -> Unit,
) {
    val columns = 3
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    var barVisible by remember { mutableStateOf(false) }
    // Keep the bar up while a finger is on it (drag/track tap), so a slow
    // scroll is not interrupted by the idle timeout. A counter: the bar's
    // drag and tap detectors can both report the same gesture.
    var barTouches by remember { mutableIntStateOf(0) }
    val barTouching = barTouches > 0
    LaunchedEffect(gridState.isScrollInProgress, barTouching) {
        if (gridState.isScrollInProgress || barTouching) {
            barVisible = true
        } else if (barVisible) {
            delay(500)
            barVisible = false
        }
    }
    val barAlpha by animateFloatAsState(
        targetValue = if (barVisible) 1f else 0f,
        animationSpec = tween(250),
        label = "photoScrollBar",
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val cellPx = with(density) { (maxWidth / columns).toPx() }
        val rows = (photos.size + columns - 1) / columns
        val viewportPx = with(density) { maxHeight.toPx() }
        val maxScrollPx = (rows * cellPx - viewportPx).coerceAtLeast(0f)
        val scrollPx by remember(cellPx, maxScrollPx) {
            derivedStateOf {
                val first = gridState.layoutInfo.visibleItemsInfo.firstOrNull()
                    ?: return@derivedStateOf 0f
                ((first.index / columns) * cellPx + gridState.firstVisibleItemScrollOffset)
                    .coerceIn(0f, maxScrollPx)
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(columns),
            state = gridState,
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(photos, key = { _, photo -> photo.id }) { index, photo ->
                PhotoCell(
                    photo = photo,
                    thumbnail = thumbnails[photo.id],
                    enabled = enabled,
                    dim = selectedIds.isNotEmpty() && photo.id !in selectedIds,
                    darkTile = ((index / columns) + (index % columns)) % 2 == 0,
                    onNeedThumbnail = { onNeedThumbnail(photo) },
                    onTap = { onTap(photo) },
                    onLongPress = { onLongPress(photo) },
                )
            }
        }

        if (maxScrollPx > 0f && (barVisible || barAlpha > 0.01f)) {
            ThreadScrollBar(
                contentScrollOffsetPx = scrollPx,
                maxContentScrollOffsetPx = maxScrollPx,
                onScrollTo = { targetPx ->
                    val row = (targetPx / cellPx).toInt().coerceIn(0, rows - 1)
                    val offset = (targetPx - row * cellPx).roundToInt()
                    scope.launch { gridState.scrollToItem(row * columns, offset) }
                },
                onTouching = { touching ->
                    barTouches = (barTouches + if (touching) 1 else -1).coerceAtLeast(0)
                },
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    // Matches the rail's distance from the right edge (the
                    // 2 gu track centers it at 1 gu), so the line neither
                    // touches the top nor the bottom of the screen.
                    .padding(vertical = 1f.gridUnitsAsDp())
                    .alpha(barAlpha),
            )
        }
    }
}

@Composable
private fun PhotoCell(
    photo: LightMedia.Item.Image,
    thumbnail: ImageBitmap?,
    enabled: Boolean,
    dim: Boolean,
    darkTile: Boolean,
    onNeedThumbnail: () -> Unit,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    // The decode lives in the view model, so scrolling a tile off-screen and
    // back keeps its bitmap (no re-decode).
    LaunchedEffect(photo.id) { onNeedThumbnail() }
    // The gesture detector below is keyed on the id + enabled only, so the
    // callbacks must be read through updated state — otherwise a cell keeps
    // the mode it was first composed in (tap kept toggling selection after
    // multiselect ended).
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLongPress by rememberUpdatedState(onLongPress)
    val fade by animateFloatAsState(
        targetValue = if (thumbnail != null) 1f else 0f,
        animationSpec = tween(220),
        label = "photoFade",
    )
    val dimAlpha by animateFloatAsState(
        targetValue = if (dim) 0.3f else 1f,
        animationSpec = tween(150),
        label = "photoDim",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            // The native picker's loading tiles are flat greys (LP3 capture:
            // ~#B6/#97); alternate light/dark so the grid reads as filled
            // until each thumbnail fades in over them.
            .background(if (darkTile) Color(0xFF4A4A4A) else Color(0xFF8C8C8C))
            .alpha(dimAlpha)
            .pointerInput(photo.id, enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onTap = { currentOnTap() },
                    onLongPress = { currentOnLongPress() },
                )
            },
    ) {
        thumbnail?.let { bitmap ->
            Image(
                bitmap = bitmap,
                contentDescription = photo.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .alpha(fade),
            )
        }
    }
}

/**
 * Fullscreen preview of the tapped tile — the feed viewer's grammar (image
 * fitted on black, back top-left) with SEND in the bottom bar instead of
 * SAVE. Back returns to the grid; SEND streams and pops the picker.
 */
@Composable
private fun PhotoPreview(
    photo: LightMedia.Item.Image,
    thumbnail: ImageBitmap?,
    sending: Boolean,
    error: String?,
    canRetry: Boolean,
    onRetry: () -> Unit,
    onBack: () -> Unit,
    onSend: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(LightThemeTokens.colors.background),
    ) {
        // The photo owns everything above the bar; the bar itself stays a
        // solid black strip, like the native picker.
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                // Tapping the photo (anywhere in the letterboxed area) goes
                // back to the grid, like the feed viewer.
                .lightClickable(onClick = onBack),
        ) {
            thumbnail?.let { bitmap ->
                Image(
                    bitmap = bitmap,
                    contentDescription = photo.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            if (error != null && !sending) {
                LightText(
                    text = error,
                    variant = LightTextVariant.Detail,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .then(
                            if (canRetry) Modifier.lightClickable(onClick = onRetry) else Modifier,
                        )
                        .padding(horizontal = 2f.gridUnitsAsDp(), vertical = 1f.gridUnitsAsDp()),
                )
            }
        }
        LightBottomBar(
            modifier = Modifier.navigationBarsPadding(),
            items = if (sending) {
                listOf(LightBarButton.Text(text = "sending", onClick = null))
            } else {
                listOf(
                    LightBarButton.LightIcon(
                        icon = LightIcons.CLOSE,
                        onClick = onBack,
                        contentDescription = "Back to photos",
                    ),
                    null,
                    LightBarButton.LightIcon(
                        icon = LightIcons.SEND,
                        onClick = onSend,
                        contentDescription = "Send",
                    ),
                )
            },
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

    /**
     * Decoded grid thumbnails by photo id. Decoding lives here, not in the
     * grid cell, so scrolling a tile off-screen and back keeps its bitmap.
     * Tiles decode at grid size (360 px), so the cache can hold a long
     * gallery without pinning full-size bitmaps; FIFO-capped well beyond the
     * visible window so up/down scrolling doesn't thrash it.
     */
    val thumbnails = mutableStateMapOf<Long, ImageBitmap>()
    private val thumbnailOrder = ArrayDeque<Long>()
    private val thumbnailRequests = mutableSetOf<Long>()

    /** Full-size (≤1080 px) decode of the tile in the preview. */
    val preview = mutableStateOf<ImageBitmap?>(null)
    private var previewId: Long? = null

    fun requestThumbnail(photo: LightMedia.Item.Image) {
        if (thumbnails.containsKey(photo.id) || !thumbnailRequests.add(photo.id)) return
        viewModelScope.launch {
            val bitmap = try {
                decodeSampled(photo, GRID_THUMBNAIL_EDGE)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            thumbnailRequests.remove(photo.id)
            if (bitmap != null) {
                thumbnails[photo.id] = bitmap
                thumbnailOrder.addLast(photo.id)
                while (thumbnailOrder.size > THUMBNAIL_CACHE_SIZE) {
                    val evicted = thumbnailOrder.removeFirst()
                    if (evicted != photo.id) thumbnails.remove(evicted)
                }
            }
        }
    }

    fun requestPreview(photo: LightMedia.Item.Image) {
        if (previewId == photo.id && preview.value != null) return
        previewId = photo.id
        preview.value = null
        viewModelScope.launch {
            val bitmap = try {
                lightContext.media.decodeImage(photo)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (previewId == photo.id) preview.value = bitmap
        }
    }

    /** Decodes [photo] downsampled so its longest edge is at most [maxEdge] px
     *  (the SDK's decodeImage always goes to 1080 px — too big to cache per
     *  grid tile). Opens the stream twice: bounds first, then the sampled read. */
    private suspend fun decodeSampled(
        photo: LightMedia.Item.Image,
        maxEdge: Int,
    ): ImageBitmap? {
        val bounds = lightContext.media.readItem(photo) { input ->
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeStream(input, null, options)
            options
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > maxEdge || bounds.outHeight / sample > maxEdge) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return lightContext.media.readItem(photo) { input ->
            BitmapFactory.decodeStream(input, null, options)?.asImageBitmap()
        }
    }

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
    fun pickPhoto(item: LightMedia.Item.Image, onSent: () -> Unit) =
        sendAll(listOf(item), onSent)

    /** Sends [items] as one message each, in order; stops at the first failure
     *  (the retry line then re-sends that photo). */
    fun sendAll(items: List<LightMedia.Item.Image>, onSent: () -> Unit) {
        if (sendingItemId.value != null || items.isEmpty()) return
        sendError.value = null
        failedItem.value = null
        viewModelScope.launch {
            for (item in items) {
                sendingItemId.value = item.id
                android.util.Log.i(TAG, "Sending photo: id=${item.id} name=${item.name}")
                if (!sendPhoto(item)) {
                    sendingItemId.value = null
                    failedItem.value = item
                    sendError.value = "Couldn't send photo — tap to retry."
                    return@launch
                }
            }
            sendingItemId.value = null
            onSent()
        }
    }

    private suspend fun sendPhoto(item: LightMedia.Item.Image): Boolean =
        withContext(Dispatchers.IO) {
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

    companion object {
        private const val TAG = "PickPhoto"
        private const val THUMBNAIL_CACHE_SIZE = 120
        private const val GRID_THUMBNAIL_EDGE = 360
    }
}
