package com.fenleon.chats.screens

import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import com.fenleon.chats.ChatClient
import com.fenleon.chats.ChatSettings
import com.thelightphone.sdk.SealedLightActivity
import com.thelightphone.sdk.SimpleLightScreen
import com.thelightphone.sdk.ui.LightBarButton
import com.thelightphone.sdk.ui.LightBottomBar
import com.thelightphone.sdk.ui.LightIcons
import com.thelightphone.sdk.ui.LightTheme
import com.thelightphone.sdk.ui.LightThemeController
import com.thelightphone.sdk.ui.LightText
import com.thelightphone.sdk.ui.LightTextVariant
import com.thelightphone.sdk.ui.LightThemeTokens
import com.thelightphone.sdk.ui.LightTopBar
import com.thelightphone.sdk.ui.LightTopBarCenter
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** One photo in the viewer's vertical page strip. */
data class PhotoViewerPage(
    /** Image event id — keys the shared decoded-bitmap/encoded-media caches. */
    val eventId: String,
    /** Bytes already loaded by the thread row; null lets the viewer fetch. */
    val bytes: ByteArray? = null,
    /** Video rows: the viewer shows the extracted frame(s). */
    val video: Boolean = false,
)

/**
 * Fullscreen photo viewer: tapping an image row in the thread opens it here.
 * The photo is framed between the top and bottom bars; a tap switches to the
 * photo-only fullscreen (tap again for the bars). A multi-photo message batch
 * switches with a horizontal swipe — no movement, the old photo cuts and the
 * next fades in (a "X of N" title tracks a batch). Pinch zooms up to 5x and
 * pans while zoomed — fullscreen only; a tap while zoomed still returns to
 * the framed view. The back button closes.
 */
class FullscreenImageScreen(
    sealedActivity: SealedLightActivity,
    private val roomId: String,
    private val pages: List<PhotoViewerPage>,
    private val startIndex: Int = 0,
) : SimpleLightScreen<Unit>(sealedActivity) {

    private val caches = threadCaches()

    @Composable
    override fun Content() {
        val themeColors by LightThemeController.colors.collectAsState()
        val allowMobile by ChatSettings.downloadOverMobile.collectAsState()
        var index by remember {
            mutableIntStateOf(startIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0)))
        }
        // Tap toggles between the framed view (bars showing) and the
        // photo-only fullscreen.
        var immersive by remember { mutableStateOf(false) }
        var currentBytes by remember { mutableStateOf<ByteArray?>(null) }
        var saving by remember { mutableStateOf(false) }
        var saved by remember { mutableStateOf<Boolean?>(null) }
        val scope = rememberCoroutineScope()

        LightTheme(colors = themeColors) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(LightThemeTokens.colors.background),
            ) {
                // The photo area sits BETWEEN the bars when they are shown;
                // hiding them (tap) lets it fill the screen.
                Column(modifier = Modifier.fillMaxSize()) {
                    if (!immersive) {
                        LightTopBar(
                            leftButton = LightBarButton.LightIcon(
                                icon = LightIcons.BACK,
                                onClick = { goBack() },
                                contentDescription = "Back",
                            ),
                            // "X of N" only when the message has a batch.
                            center = if (pages.size > 1) {
                                LightTopBarCenter.Text("${index + 1} of ${pages.size}")
                            } else {
                                null
                            },
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        // Horizontal switching with no movement: the old photo
                        // cuts, the next fades in.
                        AnimatedContent(
                            targetState = index,
                            transitionSpec = {
                                fadeIn(tween(150)) togetherWith ExitTransition.None
                            },
                            label = "photoSwap",
                        ) { pageIndex ->
                            val page = pages.getOrNull(pageIndex)
                            if (page != null) {
                                PhotoPageContent(
                                    page = page,
                                    roomId = roomId,
                                    caches = caches,
                                    allowMobile = allowMobile,
                                    zoomEnabled = immersive,
                                    onTap = { immersive = !immersive },
                                    onBytes = { currentBytes = it },
                                    onSwipe = { next ->
                                        index = (index + if (next) 1 else -1)
                                            .coerceIn(0, pages.lastIndex)
                                    },
                                )
                            }
                        }
                    }
                    if (!immersive) {
                        LightBottomBar(
                            modifier = Modifier.navigationBarsPadding(),
                            items = listOf(
                                if (pages.getOrNull(index)?.video == true) {
                                    null
                                } else {
                                    LightBarButton.Text(
                                        text = "SAVE",
                                        enabled = currentBytes != null && !saving,
                                        onClick = {
                                            val bytes = currentBytes
                                            if (bytes != null && !saving) {
                                                saving = true
                                                scope.launch {
                                                    val gif = isGif(bytes)
                                                    val name = withContext(Dispatchers.IO) {
                                                        val extension = if (gif) "gif" else "jpg"
                                                        val mime = if (gif) "image/gif" else "image/jpeg"
                                                        lightContext.saveToMediaStore(
                                                            collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                                                            displayName = "chats-${System.currentTimeMillis()}.$extension",
                                                            mimeType = mime,
                                                            relativePath = "Pictures/Chats",
                                                            bytes = bytes,
                                                        )
                                                    }
                                                    saved = name != null
                                                    saving = false
                                                }
                                            }
                                        },
                                    )
                                },
                            ),
                        )
                    }
                }
                CopyFlashOverlay(
                    visible = saved != null,
                    onDismiss = { saved = null },
                    text = if (saved == false) "couldn't save" else "saved",
                )
            }
        }
    }
}

/**
 * One photo of the viewer: fetches its bytes (unless the thread row already
 * loaded them), then renders the still/GIF/flipbook at fit scale.
 */
@Composable
private fun PhotoPageContent(
    page: PhotoViewerPage,
    roomId: String,
    caches: ThreadCaches,
    allowMobile: Boolean,
    /** Pinch zoom is a fullscreen-only gesture (tap to enter it). */
    zoomEnabled: Boolean,
    onTap: () -> Unit,
    onBytes: (ByteArray?) -> Unit,
    onSwipe: (next: Boolean) -> Unit,
) {
    // Seed from the row's shared cache so the first frame paints immediately;
    // a page the row never composed fetches its display JPEG here.
    var bytes by remember(page.eventId) {
        mutableStateOf(page.bytes ?: caches.media[page.eventId])
    }
    LaunchedEffect(bytes) { onBytes(bytes) }
    LaunchedEffect(page.eventId, allowMobile) {
        if (bytes == null) {
            val loaded = withContext(Dispatchers.IO) {
                ChatClient.getMessageMedia(roomId, page.eventId, allowMobile)
            }
            if (loaded != null && caches.isCurrent()) caches.media.put(page.eventId, loaded)
            bytes = loaded
        }
    }
    // The page stays interactive while its bytes load — the gesture surface is
    // built even before `data` lands, so a swipe never gets stuck here.
    val data = bytes
    // GIF bytes keep their animation: decode via ImageDecoder into an
    // AnimatedImageDrawable and play it (the thread row stays a static
    // first frame — animated rows would burn the battery for a scroll-past).
    // Flipbook containers (WhatsApp GIFs sent as silent mp4 loops —
    // [chatsFlipbook]) cycle their extracted frames. Everything else
    // decodes to a still, seeded from the shared decode cache so the
    // thread row finds the bitmap already decoded when this viewer closes.
    val gif = data != null && isGif(data)
    val bitmap by produceState<ImageBitmap?>(caches.bitmaps[page.eventId]?.bitmap, data) {
        val payload = data ?: return@produceState
        if (value == null && !gif) {
            value = withContext(Dispatchers.Default) {
                // Keep the flipbook flag intact — the thread row reads it
                // from this cache when the viewer closes.
                val decoded = chatsFlipbook.firstFrame(payload)
                    ?: BitmapFactory.decodeByteArray(payload, 0, payload.size)
                        ?.asImageBitmap()?.let { DecodedBitmap(it, false) }
                decoded?.also {
                    if (caches.isCurrent()) caches.bitmaps.put(page.eventId, it)
                }?.bitmap
            }
        }
    }
    val animated by produceState<AnimatedImageDrawable?>(null, data) {
        val payload = data ?: return@produceState
        if (value == null && gif) {
            value = withContext(Dispatchers.Default) {
                ImageDecoder.decodeDrawable(
                    ImageDecoder.createSource(payload, 0, payload.size)
                ) as? AnimatedImageDrawable
            }
        }
    }
    val flipbook by produceState<Flipbook?>(null, data) {
        val payload = data ?: return@produceState
        if (value == null && !gif) {
            value = withContext(Dispatchers.Default) { chatsFlipbook.parse(payload) }
        }
    }
    val image = bitmap
    // Zoom/pan state, keyed on the photo so a new image starts at 1x.
    var scale by remember(data) { mutableFloatStateOf(1f) }
    var pan by remember(data) { mutableStateOf(Offset.Zero) }
    var boxSize by remember(data) { mutableStateOf(IntSize.Zero) }
    val swipeThresholdPx = with(LocalDensity.current) { 40.dp.toPx() }
    // Leaving fullscreen resets the zoom — the framed view is always 1x.
    LaunchedEffect(zoomEnabled) {
        if (!zoomEnabled) {
            scale = 1f
            pan = Offset.Zero
        }
    }
    // One gesture handler for tap (toggle fullscreen), fullscreen pinch
    // zoom/pan, and the horizontal swipe that switches photos at 1x. Swipes
    // never drag the photo — the switch is a cut + fade.
    val imageModifier = Modifier
        .fillMaxSize()
        .onSizeChanged { boxSize = it }
        // Not keyed on the bytes: a fetch landing mid-swipe must not restart
        // the gesture and swallow the swipe.
        .pointerInput(zoomEnabled) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                var moved = 0f
                var panTotalX = 0f
                var transformed = false
                var pressed = true
                while (pressed) {
                    val event = awaitPointerEvent()
                    val pointers = event.changes.count { it.pressed }
                    if (pointers > 1) {
                        transformed = true
                        if (zoomEnabled) {
                            val zoomChange = event.calculateZoom()
                            if (zoomChange != 1f) {
                                scale = (scale * zoomChange).coerceIn(1f, 5f)
                                if (scale <= 1f) pan = Offset.Zero
                            }
                            if (scale > 1f) {
                                pan = clampPan(pan + event.calculatePan(), scale, boxSize)
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } else if (zoomEnabled && scale > 1f) {
                        val panChange = event.calculatePan()
                        pan = clampPan(pan + panChange, scale, boxSize)
                        moved += panChange.getDistance()
                        event.changes.forEach { it.consume() }
                    } else {
                        event.changes.firstOrNull()?.let { change ->
                            val delta = change.positionChange()
                            panTotalX += delta.x
                            moved += delta.getDistance()
                        }
                    }
                    pressed = event.changes.any { it.pressed }
                }
                // A still tap always toggles the bars (even zoomed); a
                // horizontal drag at 1x switches photos.
                if (transformed) return@awaitEachGesture
                if (scale <= 1f && abs(panTotalX) > swipeThresholdPx) {
                    onSwipe(panTotalX < 0f)
                } else if (moved < swipeThresholdPx / 2f) {
                    onTap()
                }
            }
        }
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationX = pan.x
            translationY = pan.y
        }

    Box(modifier = Modifier.fillMaxSize()) {
        if (animated != null) {
            Image(
                painter = remember { GifPainter(animated!!) },
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = imageModifier,
            )
        } else if (flipbook is Flipbook.Mp4) {
            // v1 flipbook: the raw silent-mp4 loop, decoded on demand
            // ([Mp4GifDecoder]) — full native fps, one frame in memory.
            val mp4 = (flipbook as Flipbook.Mp4).payload
            val frame by produceState<ImageBitmap?>(null, mp4) {
                val decoder = withContext(Dispatchers.Default) {
                    runCatching { Mp4GifDecoder(mp4) }.getOrNull()
                }
                if (decoder == null) {
                    value = null
                } else try {
                    while (isActive) {
                        val decoded = withContext(Dispatchers.Default) {
                            runCatching { decoder.nextFrame() }.getOrNull()
                        }
                        if (decoded == null) {
                            decoder.rewind()
                            continue
                        }
                        value = decoded.first.asImageBitmap()
                        delay(decoded.second.coerceAtLeast(16))
                    }
                } finally {
                    withContext(Dispatchers.Default) { decoder.release() }
                }
            }
            frame?.let { current ->
                Image(
                    bitmap = current,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = imageModifier,
                )
            } ?: image?.let { still ->
                // First decode hasn't landed (or the codec failed) —
                // the static thumbnail holds the space.
                Image(
                    bitmap = still,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = imageModifier,
                )
            }
        } else if (flipbook != null) {
            // v0 flipbook (cached rows): cycle the extracted frames at
            // the pace the companion measured out of the video.
            val frames = (flipbook as Flipbook.Frames).frames
            val frameMs = (flipbook as Flipbook.Frames).frameMs
            var frameIdx by remember(data) { mutableIntStateOf(0) }
            LaunchedEffect(data) {
                while (true) {
                    delay(frameMs.toLong())
                    frameIdx = (frameIdx + 1) % frames.size
                }
            }
            Image(
                bitmap = frames[frameIdx],
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = imageModifier,
            )
        } else if (image != null) {
            Image(
                bitmap = image,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = imageModifier,
            )
        } else {
            // Not loaded yet: say so, and keep the swipe/tap surface alive.
            Box(
                modifier = imageModifier,
                contentAlignment = Alignment.Center,
            ) {
                LightText(
                    text = "loading",
                    variant = LightTextVariant.Detail,
                )
            }
        }
    }
}

/** Keeps the zoomed photo's pan inside its own bounds. */
private fun clampPan(pan: Offset, scale: Float, boxSize: IntSize): Offset {
    val maxPanX = ((scale - 1f) * boxSize.width / 2f).coerceAtLeast(0f)
    val maxPanY = ((scale - 1f) * boxSize.height / 2f).coerceAtLeast(0f)
    return Offset(
        pan.x.coerceIn(-maxPanX, maxPanX),
        pan.y.coerceIn(-maxPanY, maxPanY),
    )
}

private fun isGif(bytes: ByteArray) = bytes.size > 3 &&
    bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
    bytes[2] == 'F'.code.toByte() && bytes[3] == '8'.code.toByte()

/**
 * Painter for an [AnimatedImageDrawable]: the drawable invalidates itself per
 * animation frame through its [Drawable.Callback]; bumping a snapshot state
 * re-runs [onDraw]. Driven from the main-thread handler the drawable expects.
 */
private class GifPainter(private val drawable: AnimatedImageDrawable) : Painter() {
    private val frame = mutableIntStateOf(0)
    private val handler = Handler(Looper.getMainLooper())

    init {
        drawable.callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) {
                frame.intValue++
            }
            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) {
                handler.postAtTime(what, `when`)
            }
            override fun unscheduleDrawable(who: Drawable, what: Runnable) {
                handler.removeCallbacks(what)
            }
        }
        drawable.start()
    }

    override val intrinsicSize: Size
        get() = if (drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0)
            Size(drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
        else Size.Unspecified

    override fun DrawScope.onDraw() {
        // Observed snapshot read — each animation frame invalidates the draw.
        frame.intValue
        // ContentScale.Fit by hand: the drawable's bounds are unset at decode,
        // and the painter's intrinsic size alone doesn't drive the Image's
        // scaling here.
        val iw = drawable.intrinsicWidth
        val ih = drawable.intrinsicHeight
        if (iw > 0 && ih > 0) {
            val scale = minOf(size.width / iw, size.height / ih)
            val dw = iw * scale
            val dh = ih * scale
            drawable.setBounds(
                ((size.width - dw) / 2f).toInt(),
                ((size.height - dh) / 2f).toInt(),
                ((size.width + dw) / 2f).toInt(),
                ((size.height + dh) / 2f).toInt(),
            )
        }
        drawable.draw(drawContext.canvas.nativeCanvas)
    }
}
