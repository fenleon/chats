package com.lightphone.chats

import com.lightphone.chats.server.MatrixRepository
import com.thelightphone.sdk.LightMedia
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class PhotoAttachmentTest {

    @Test
    fun normalizePhotoFileNamePreservesJpegAndRewritesOtherExtensions() {
        assertEquals("IMG_001.jpg", normalizePhotoFileName("IMG_001.jpg"))
        assertEquals("IMG_002.JPEG", normalizePhotoFileName("IMG_002.JPEG"))
        assertEquals("screenshot.jpg", normalizePhotoFileName("screenshot.png"))
        assertEquals("animated.jpg", normalizePhotoFileName("animated.webp"))
        assertEquals("my.vacation.photo.jpg", normalizePhotoFileName("my.vacation.photo.heic"))
        assertEquals("image 42.jpg", normalizePhotoFileName("image 42"))
        assertEquals("photo.jpg", normalizePhotoFileName(""))
        assertEquals("photo.jpg", normalizePhotoFileName("   "))
        assertEquals("photo.jpg", normalizePhotoFileName(null))
        assertEquals("trimmed.jpg", normalizePhotoFileName("  trimmed.png  "))
    }

    @Test
    fun mapGalleryItemsDeduplicatesNormalizesBlankNamesAndCapsLimit() {
        val input = listOf(
            LightMedia.Item.Image(id = 10L, name = "first.jpg", sizeBytes = 1024L),
            LightMedia.Item.Image(id = 10L, name = "duplicate.jpg", sizeBytes = 1024L),
            LightMedia.Item.Image(id = 20L, name = "   ", sizeBytes = 512L),
            LightMedia.Item.Image(id = 30L, name = "  third.png ", sizeBytes = 0L),
            LightMedia.Item.Image(id = 40L, name = "fourth.jpg", sizeBytes = 2048L),
        )

        val mapped = mapGalleryItems(input, maxCount = 3)
        assertEquals(3, mapped.size)
        assertEquals(LightMedia.Item.Image(10L, "first.jpg", 1024L), mapped[0])
        assertEquals(LightMedia.Item.Image(20L, "Photo 20", 512L), mapped[1])
        assertEquals(LightMedia.Item.Image(30L, "third.png", 0L), mapped[2])
        assertEquals(emptyList(), mapGalleryItems(input, maxCount = 0))
    }

    @Test
    fun computePhotoSampleSizeUsesPowerOfTwoStepsMatchingCompressionBudget() {
        val maxDim = MatrixRepository.SENT_PHOTO_MAX_DIMENSION
        assertEquals(1, computePhotoSampleSize(800, 600, maxDim))
        assertEquals(1, computePhotoSampleSize(maxDim, maxDim, maxDim))
        assertEquals(1, computePhotoSampleSize(maxDim * 2 - 1, 1000, maxDim))
        assertEquals(2, computePhotoSampleSize(maxDim * 2, 1000, maxDim))
        assertEquals(2, computePhotoSampleSize(1000, maxDim * 4 - 1, maxDim))
        assertEquals(4, computePhotoSampleSize(1000, maxDim * 4, maxDim))
        assertEquals(1, computePhotoSampleSize(0, 0, maxDim))
        assertEquals(1, computePhotoSampleSize(4096, 3072, 0))
    }

    @Test
    fun buildPhotoPayloadUsesRepositoryCompressionConstantsAndDecodedDimensions() {
        val raw = byteArrayOf(1, 2, 3, 4)
        val compressed = byteArrayOf(9, 8, 7)
        var capturedMaxDim = -1
        var capturedQuality = -1

        val payload = buildPhotoPayload(
            rawBytes = raw,
            fileName = "camera.png",
            compress = { bytes, maxDim, quality ->
                assertContentEquals(raw, bytes)
                capturedMaxDim = maxDim
                capturedQuality = quality
                compressed
            },
            decodeDimensions = { bytes ->
                assertContentEquals(compressed, bytes)
                1600 to 1200
            },
        )

        assertNotNull(payload)
        assertEquals(MatrixRepository.SENT_PHOTO_MAX_DIMENSION, capturedMaxDim)
        assertEquals(MatrixRepository.SENT_PHOTO_JPEG_QUALITY, capturedQuality)
        assertContentEquals(compressed, payload.jpeg)
        assertEquals("camera.jpg", payload.fileName)
        assertEquals(SENT_PHOTO_MIME_TYPE, payload.mimeType)
        assertEquals(1600, payload.width)
        assertEquals(1200, payload.height)
    }

    @Test
    fun buildPhotoPayloadRejectsEmptyInputFailedCompressionOrInvalidDimensions() {
        val nonEmpty = byteArrayOf(1, 2, 3)

        assertNull(
            buildPhotoPayload(
                rawBytes = ByteArray(0),
                fileName = "empty.jpg",
                compress = { _, _, _ -> byteArrayOf(1) },
                decodeDimensions = { 100 to 100 },
            ),
        )
        assertNull(
            buildPhotoPayload(
                rawBytes = nonEmpty,
                fileName = "bad.jpg",
                compress = { _, _, _ -> null },
                decodeDimensions = { 100 to 100 },
            ),
        )
        assertNull(
            buildPhotoPayload(
                rawBytes = nonEmpty,
                fileName = "zero.jpg",
                compress = { _, _, _ -> ByteArray(0) },
                decodeDimensions = { 100 to 100 },
            ),
        )
        assertNull(
            buildPhotoPayload(
                rawBytes = nonEmpty,
                fileName = "nodims.jpg",
                compress = { _, _, _ -> byteArrayOf(5, 6) },
                decodeDimensions = { null },
            ),
        )
        assertNull(
            buildPhotoPayload(
                rawBytes = nonEmpty,
                fileName = "baddims.jpg",
                compress = { _, _, _ -> byteArrayOf(5, 6) },
                decodeDimensions = { 0 to 100 },
            ),
        )
    }

    @Test
    fun resolvePhotoPermissionPreventsPromptLoopOnDenial() {
        assertEquals(
            PhotoPermissionState.Granted,
            resolvePhotoPermission(granted = true, canLaunchPrompt = false, fromPromptReturn = false),
        )
        assertEquals(
            PhotoPermissionState.Requesting,
            resolvePhotoPermission(granted = false, canLaunchPrompt = true, fromPromptReturn = false),
        )
        assertEquals(
            PhotoPermissionState.Denied,
            resolvePhotoPermission(granted = false, canLaunchPrompt = true, fromPromptReturn = true),
        )
        assertEquals(
            PhotoPermissionState.Denied,
            resolvePhotoPermission(granted = false, canLaunchPrompt = false, fromPromptReturn = false),
        )
        assertEquals(
            PhotoPermissionState.Granted,
            resolvePhotoPermission(granted = true, canLaunchPrompt = true, fromPromptReturn = true),
        )
    }
}
