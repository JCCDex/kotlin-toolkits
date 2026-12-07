package com.jccdex.toolkits.dappconnect

import com.jccdex.toolkits.core.rpc.ErrorCodes
import com.jccdex.toolkits.dappconnect.middleware.IEthMiddleware
import com.jccdex.toolkits.dappconnect.middleware.ISwtcMiddleware
import com.jccdex.toolkits.dappconnect.model.DAppMethod
import com.jccdex.toolkits.dappconnect.model.PostMessagePeek
import com.jccdex.toolkits.dappconnect.model.ShareChannel
import com.jccdex.toolkits.dappconnect.model.ShareErrorCodes
import com.jccdex.toolkits.dappconnect.model.ShareException
import com.jccdex.toolkits.dappconnect.model.ShareImagePayload
import com.jccdex.toolkits.dappconnect.model.ShareTitle
import com.jccdex.toolkits.dappconnect.model.UserRejectedException
import com.jccdex.toolkits.dappconnect.provider.ShareProvider
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.Base64
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Minimal PNG whose IHDR reports [width]×[height] (no full IDAT needed for ShareImagePayload). */
private fun pngWithSize(
    width: Int,
    height: Int
): ByteArray {
    val b = ByteArray(24)
    b[0] = 0x89.toByte()
    b[1] = 0x50
    b[2] = 0x4E
    b[3] = 0x47
    b[4] = 0x0D
    b[5] = 0x0A
    b[6] = 0x1A
    b[7] = 0x0A
    b[11] = 13 // IHDR data length
    b[12] = 'I'.code.toByte()
    b[13] = 'H'.code.toByte()
    b[14] = 'D'.code.toByte()
    b[15] = 'R'.code.toByte()

    fun putBe(
        off: Int,
        v: Int
    ) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }
    putBe(16, width)
    putBe(20, height)
    return b
}

/** Minimal JPEG SOF0 whose frame size is [width]×[height] (segLen = 8). */
private fun jpegWithSize(
    width: Int,
    height: Int
): ByteArray {
    // FF D8 SOI, FF C0 SOF0, length=8, precision, height, width
    return byteArrayOf(
        0xFF.toByte(),
        0xD8.toByte(),
        0xFF.toByte(),
        0xC0.toByte(),
        0x00,
        0x08,
        0x08,
        (height ushr 8).toByte(),
        height.toByte(),
        (width ushr 8).toByte(),
        width.toByte()
    )
}

private val PNG_BYTES = pngWithSize(1, 1)
private val PNG_BASE64: String = Base64.getEncoder().encodeToString(PNG_BYTES)
private val JPEG_BYTES = jpegWithSize(1, 1)

class ShareImagePayloadTest {
    @Test
    fun decode_acceptsRawBase64AndDataUrl() {
        assertContentEquals(PNG_BYTES, ShareImagePayload.decode(PNG_BASE64))
        assertContentEquals(PNG_BYTES, ShareImagePayload.decode("data:image/png;base64,$PNG_BASE64"))
    }

    @Test
    fun decode_acceptsJpeg() {
        assertContentEquals(JPEG_BYTES, ShareImagePayload.decode(Base64.getEncoder().encodeToString(JPEG_BYTES)))
    }

    @Test
    fun decode_rejectsBlankInvalidAndNonImage() {
        listOf("", "   ", "not base64 !!!", Base64.getEncoder().encodeToString("hello world".toByteArray())).forEach {
                raw ->
            val e = assertFailsWith<ShareException> { ShareImagePayload.decode(raw) }
            assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
        }
    }

    @Test
    fun decode_acceptsWrappedBase64() {
        val wrapped = PNG_BASE64.chunked(4).joinToString("\r\n")
        assertContentEquals(PNG_BYTES, ShareImagePayload.decode(wrapped))
    }

    @Test
    fun decode_rejectsUnpaddedBase64() {
        // Same vector as Swift: 10 decoded bytes → base64 that needs `=` padding.
        val ten = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x01)
        val padded = Base64.getEncoder().encodeToString(ten)
        val unpadded = padded.trimEnd('=')
        assert(unpadded.length % 4 != 0)
        val e = assertFailsWith<ShareException> { ShareImagePayload.decode(unpadded) }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
        assertEquals("Image is not valid base64", e.message)
        // Padded form of the same alphabet still fails later (no IHDR) — padding gate alone passes.
        val e2 = assertFailsWith<ShareException> { ShareImagePayload.decode(padded) }
        assertEquals(ErrorCodes.INVALID_PARAMS, e2.errorCode)
    }

    @Test
    fun decode_rejectsForeignDataUrlsAndStrayCharacters() {
        listOf(
            "data:text/html;base64,$PNG_BASE64",
            "data:image/svg+xml;base64,$PNG_BASE64",
            "data:image/png,$PNG_BASE64",
            "x$PNG_BASE64,y",
            "$PNG_BASE64!!"
        ).forEach { raw ->
            val e = assertFailsWith<ShareException>(raw) { ShareImagePayload.decode(raw) }
            assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
        }
        assertContentEquals(PNG_BYTES, ShareImagePayload.decode("DATA:IMAGE/JPEG;BASE64,$PNG_BASE64"))
    }

    @Test
    fun decode_rejectsHugeRawStringWithoutDecoding() {
        val e =
            assertFailsWith<ShareException> {
                ShareImagePayload.decode(
                    "A".repeat(ShareImagePayload.MAX_IMAGE_BYTES * 2)
                )
            }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
    }

    @Test
    fun decode_rejectsOversizedPayload() {
        val big =
            ByteArray(ShareImagePayload.MAX_IMAGE_BYTES + 1).also {
                System.arraycopy(PNG_BYTES, 0, it, 0, PNG_BYTES.size)
            }
        val e = assertFailsWith<ShareException> { ShareImagePayload.decode(Base64.getEncoder().encodeToString(big)) }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
        assertEquals("Image too large", e.message)
    }

    @Test
    fun decode_rejectsOversizedSideFromHeader() {
        val side = pngWithSize(ShareImagePayload.MAX_IMAGE_SIDE_PX + 1, 1)
        val e = assertFailsWith<ShareException> { ShareImagePayload.decode(Base64.getEncoder().encodeToString(side)) }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
        assertEquals("Image side exceeds ${ShareImagePayload.MAX_IMAGE_SIDE_PX} px", e.message)

        val jpegSide = jpegWithSize(1, ShareImagePayload.MAX_IMAGE_SIDE_PX + 1)
        val e2 =
            assertFailsWith<ShareException> {
                ShareImagePayload.decode(Base64.getEncoder().encodeToString(jpegSide))
            }
        assertEquals(ErrorCodes.INVALID_PARAMS, e2.errorCode)
    }

    @Test
    fun decode_rejectsOversizedPixelCountFromHeader() {
        // 8192 × 8192 = 67_108_864 > 32M, but each side is still within the side cap.
        val huge = pngWithSize(8192, 8192)
        val e = assertFailsWith<ShareException> { ShareImagePayload.decode(Base64.getEncoder().encodeToString(huge)) }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
        assertEquals("Image exceeds ${ShareImagePayload.MAX_IMAGE_PIXELS} pixels", e.message)
    }

    @Test
    fun decode_acceptsExactSideAndPixelBudgetBoundaries() {
        // 8192×4096 == MAX_IMAGE_PIXELS (32<<20); side exact 8192; one pixel over rejects.
        val exactPixels = pngWithSize(8192, 4096)
        assertContentEquals(
            exactPixels,
            ShareImagePayload.decode(Base64.getEncoder().encodeToString(exactPixels))
        )
        val exactSide = pngWithSize(8192, 1)
        assertContentEquals(exactSide, ShareImagePayload.decode(Base64.getEncoder().encodeToString(exactSide)))
        val over =
            assertFailsWith<ShareException> {
                ShareImagePayload.decode(Base64.getEncoder().encodeToString(pngWithSize(8192, 4097)))
            }
        assertEquals(ErrorCodes.INVALID_PARAMS, over.errorCode)
        assertEquals("Image exceeds ${ShareImagePayload.MAX_IMAGE_PIXELS} pixels", over.message)
    }

    @Test
    fun decode_readsMinimalJpegSofAndRejectsShortSegLen() {
        val ok = jpegWithSize(2, 3)
        assertEquals(2 to 3, ShareImagePayload.readDimensions(ok))
        assertContentEquals(ok, ShareImagePayload.decode(Base64.getEncoder().encodeToString(ok)))
        // segLen=2 → not a valid SOF payload; must not invent dims from trailing bytes.
        val shortSof =
            byteArrayOf(
                0xFF.toByte(),
                0xD8.toByte(),
                0xFF.toByte(),
                0xC0.toByte(),
                0x00,
                0x02,
                0x08,
                0x00,
                0x01,
                0x00,
                0x01
            )
        assertEquals(null, ShareImagePayload.readDimensions(shortSof))
    }

    @Test
    fun decode_rejectsUnicodeWhitespaceEdges() {
        val e =
            assertFailsWith<ShareException> {
                ShareImagePayload.decode("\u2003$PNG_BASE64")
            }
        assertEquals(ErrorCodes.INVALID_PARAMS, e.errorCode)
    }

    @Test
    fun title_isBlankToNullAndCutByCodePoint() {
        assertEquals(null, ShareTitle.normalize(null))
        assertEquals(null, ShareTitle.normalize("   "))
        assertEquals("streak v1", ShareTitle.normalize("streak v1"))
        val emoji = "\uD83D\uDE00"
        val cut = ShareTitle.normalize(emoji.repeat(ShareTitle.MAX_CHARS + 5))
        assertEquals(emoji.repeat(ShareTitle.MAX_CHARS), cut)
    }

    @Test
    fun methodsAndChannelsParse() {
        assertEquals(DAppMethod.CCDAO_SHAREIMAGE, DAppMethod.fromValue("ccdao_shareImage"))
        assertEquals(DAppMethod.CCDAO_SAVEIMAGE, DAppMethod.fromValue("ccdao_saveImage"))
        assertEquals(ShareChannel.WECHAT, ShareChannel.fromWire("wechat"))
        assertEquals(ShareChannel.QQ, ShareChannel.fromWire("qq"))
        assertEquals(null, ShareChannel.fromWire("moments"))
        assertEquals(null, ShareChannel.fromWire("qzone"))
        assertEquals(null, ShareChannel.fromWire("album"))
    }

    @Test
    fun postMessagePeek_requiresNetworkAndNonceNotId() {
        val withNonce = """{"name":"x","network":"swtc","nonce":"n-1","pad":"${"a".repeat(5000)}"}"""
        assertEquals(PostMessagePeek.Ids("swtc", "n-1"), PostMessagePeek.peekIds(withNonce))
        // `id` alone must not settle provider requestQueue (keyed on UUID nonce).
        assertNull(PostMessagePeek.peekIds("""{"network":"eth","id":"7","pad":"${"b".repeat(5000)}"}"""))
        assertNull(PostMessagePeek.peekIds("""{"name":"x","pad":"y"}"""))
    }
}

@RunWith(RobolectricTestRunner::class)
class ShareImageBridgeTest {
    private class Captured {
        val successes: MutableList<Any?> = java.util.Collections.synchronizedList(mutableListOf())
        val errors: MutableList<Pair<Int, String>> = java.util.Collections.synchronizedList(mutableListOf())
    }

    private fun newInterface(provider: ShareProvider?): Pair<WebAppInterface, Captured> {
        val captured = Captured()
        val iface =
            object : WebAppInterface(mockk<IEthMiddleware>(relaxed = true), mockk<ISwtcMiddleware>(relaxed = true)) {
                override fun sendSuccessResponse(
                    network: String,
                    nonce: String,
                    result: Any?
                ) {
                    captured.successes.add(result)
                }

                override fun sendErrorResponseWithCode(
                    network: String,
                    nonce: String,
                    code: Int,
                    error: String
                ) {
                    captured.errors.add(code to error)
                }
            }
        iface.setOrigin("https://app.example")
        iface.setShareProvider(provider)
        return iface to captured
    }

    private fun request(
        name: String,
        params: Any?
    ): String =
        JSONObject()
            .put("name", name)
            .put("network", "swtc")
            .put("id", "1")
            .put("nonce", "1")
            .apply { params?.let { put("params", it) } }
            .toString()

    private fun shareRequest(
        channel: String,
        image: String = PNG_BASE64,
        title: String? = null
    ): String =
        request(
            "ccdao_shareImage",
            JSONArray().put(
                JSONObject().put("channel", channel).put("image", image).apply { title?.let { put("title", it) } }
            )
        )

    private fun awaitIo() = runBlocking { delay(300) }

    @Test
    fun shareImage_forwardsDecodedImageChannelTitleAndOrigin() {
        val provider = mockk<ShareProvider>(relaxed = true)
        val (iface, captured) = newInterface(provider)
        iface.postMessage(shareRequest("wechat", title = "streak v1"))
        awaitIo()
        coVerify {
            provider.shareImage(
                ShareChannel.WECHAT,
                match { it.contentEquals(PNG_BYTES) },
                "streak v1",
                "https://app.example"
            )
        }
        assertEquals(0, captured.errors.size)
        assertEquals(true, (captured.successes.single() as JSONObject).getBoolean("ok"))
    }

    @Test
    fun shareImage_withoutProvider_answersNotConfigured() {
        val (iface, captured) = newInterface(null)
        iface.postMessage(shareRequest("qq"))
        awaitIo()
        assertEquals(ShareErrorCodes.NOT_CONFIGURED, captured.errors.single().first)
    }

    @Test
    fun shareImage_invalidParamsWinOverMissingProvider() {
        val (iface, captured) = newInterface(null)
        iface.postMessage(shareRequest("album"))
        awaitIo()
        iface.postMessage(shareRequest("wechat", image = "###"))
        awaitIo()
        assertEquals(List(2) { ErrorCodes.INVALID_PARAMS }, captured.errors.map { it.first })
    }

    @Test
    fun shareImage_nonStringFieldsAreNotCoerced() {
        val provider = mockk<ShareProvider>(relaxed = true)
        val (iface, captured) = newInterface(provider)
        iface.postMessage(
            request("ccdao_shareImage", JSONArray().put(JSONObject().put("channel", 1).put("image", PNG_BASE64)))
        )
        awaitIo()
        iface.postMessage(
            request("ccdao_saveImage", JSONArray().put(JSONObject().put("image", 12345)))
        )
        awaitIo()
        iface.postMessage(
            request(
                "ccdao_shareImage",
                JSONArray().put(JSONObject().put("channel", "wechat").put("image", PNG_BASE64).put("title", 42))
            )
        )
        awaitIo()
        assertEquals(List(3) { ErrorCodes.INVALID_PARAMS }, captured.errors.map { it.first })
        coVerify(exactly = 0) { provider.shareImage(any(), any(), any(), any()) }
        coVerify(exactly = 0) { provider.saveImage(any(), any()) }
    }

    @Test
    fun shareImage_providerTimeoutMapsToFailed() {
        val previous = WebAppInterface.shareProviderTimeoutMs
        WebAppInterface.shareProviderTimeoutMs = 80L
        try {
            val provider = mockk<ShareProvider>()
            val (iface, captured) = newInterface(provider)
            coEvery { provider.shareImage(any(), any(), any(), any()) } coAnswers { delay(1_000) }
            iface.postMessage(shareRequest("wechat"))
            runBlocking { delay(400) }
            assertEquals(listOf(ShareErrorCodes.FAILED to "Share or save timed out"), captured.errors)
            assertEquals(0, captured.successes.size)
        } finally {
            WebAppInterface.shareProviderTimeoutMs = previous
        }
    }

    @Test
    fun shareImage_rejectsUnknownChannelAndBadImage() {
        val provider = mockk<ShareProvider>(relaxed = true)
        val (iface, captured) = newInterface(provider)
        listOf(
            shareRequest("album"),
            shareRequest("moments"),
            shareRequest("qzone"),
            shareRequest("wechat", image = "###"),
            request("ccdao_shareImage", JSONArray())
        ).forEach {
            iface.postMessage(it)
            awaitIo()
        }
        assertEquals(
            List(5) { ErrorCodes.INVALID_PARAMS },
            captured.errors.map {
                it.first
            }
        )
        coVerify(exactly = 0) { provider.shareImage(any(), any(), any(), any()) }
    }

    @Test
    fun shareImage_rejectsOversizedDimensionsBeforeProvider() {
        val provider = mockk<ShareProvider>(relaxed = true)
        val (iface, captured) = newInterface(provider)
        val huge = Base64.getEncoder().encodeToString(pngWithSize(8193, 1))
        iface.postMessage(shareRequest("wechat", image = huge))
        awaitIo()
        assertEquals(ErrorCodes.INVALID_PARAMS, captured.errors.single().first)
        coVerify(exactly = 0) { provider.shareImage(any(), any(), any(), any()) }
    }

    @Test
    fun shareAndSave_runOneAtATime() {
        val provider = mockk<ShareProvider>()
        val (iface, captured) = newInterface(provider)
        coEvery { provider.shareImage(any(), any(), any(), any()) } coAnswers { delay(400) }
        coEvery { provider.saveImage(any(), any()) } returns Unit
        iface.postMessage(shareRequest("wechat"))
        iface.postMessage(request("ccdao_saveImage", JSONArray().put(JSONObject().put("image", PNG_BASE64))))
        awaitIo()
        assertEquals(listOf(ShareErrorCodes.FAILED), captured.errors.map { it.first })
        coVerify(exactly = 0) { provider.saveImage(any(), any()) }
        runBlocking { delay(500) }
        assertEquals(1, captured.successes.size)

        iface.postMessage(request("ccdao_saveImage", JSONArray().put(JSONObject().put("image", PNG_BASE64))))
        awaitIo()
        coVerify(exactly = 1) { provider.saveImage(any(), any()) }
        assertEquals(2, captured.successes.size)
    }

    @Test
    fun shareImage_mapsProviderFailuresToStableCodes() {
        val provider = mockk<ShareProvider>()
        val (iface, captured) = newInterface(provider)
        coEvery {
            provider.shareImage(ShareChannel.QQ, any(), any(), any())
        } throws ShareException.appNotInstalled("QQ is not installed")
        coEvery {
            provider.shareImage(ShareChannel.WECHAT, any(), any(), any())
        } throws UserRejectedException("cancelled")
        iface.postMessage(shareRequest("qq"))
        awaitIo()
        iface.postMessage(shareRequest("wechat"))
        awaitIo()
        assertEquals(
            listOf(ShareErrorCodes.APP_NOT_INSTALLED, ErrorCodes.USER_REJECTED),
            captured.errors.map { it.first }
        )
    }

    @Test
    fun saveImage_callsProviderAndMapsPermissionDenied() {
        val provider = mockk<ShareProvider>()
        val (iface, captured) = newInterface(provider)
        coEvery { provider.saveImage(any(), any()) } returns Unit
        iface.postMessage(request("ccdao_saveImage", JSONArray().put(JSONObject().put("image", PNG_BASE64))))
        awaitIo()
        coVerify { provider.saveImage(match { it.contentEquals(PNG_BYTES) }, "https://app.example") }
        assertNotNull(captured.successes.singleOrNull())

        coEvery { provider.saveImage(any(), any()) } throws ShareException.permissionDenied("denied")
        iface.postMessage(request("ccdao_saveImage", JSONArray().put(JSONObject().put("image", PNG_BASE64))))
        awaitIo()
        assertEquals(ShareErrorCodes.PERMISSION_DENIED, captured.errors.single().first)
    }

    @Test
    fun postMessage_oversizedEnvelope_bestEffortRejectWithNonce() {
        val (iface, captured) = newInterface(null)
        val pad = "a".repeat(13 * 1024 * 1024)
        val oversized =
            "{\"name\":\"ccdao_saveImage\",\"network\":\"swtc\",\"id\":\"big-1\",\"nonce\":\"n-big\",\"pad\":\"$pad\"}"
        iface.postMessage(oversized)
        awaitIo()
        assertEquals(listOf(ErrorCodes.INVALID_REQUEST to "Request payload too large"), captured.errors)
        assertEquals(0, captured.successes.size)
    }
}
