package com.jccdex.toolkits.dappconnect.model

import com.jccdex.toolkits.core.error.ToolkitException
import com.jccdex.toolkits.core.rpc.ErrorCodes
import java.util.Base64

/** Social targets accepted by `ccdao_shareImage`. Saving to the album uses `ccdao_saveImage`. */
enum class ShareChannel(
    val wire: String
) {
    WECHAT("wechat"),
    QQ("qq");

    companion object {
        fun fromWire(value: String?): ShareChannel? = entries.firstOrNull { it.wire == value }
    }
}

/** Custom RPC error codes of the image share / save bridge (kept in the 32000 wallet-error range). */
object ShareErrorCodes {
    /** The host has not been configured for image sharing (no [com.jccdex.toolkits.dappconnect.provider.ShareProvider] injected). */
    const val NOT_CONFIGURED = 32010

    /** The target app (WeChat / QQ) is not installed. */
    const val APP_NOT_INSTALLED = 32011

    /** The user denied the album permission. */
    const val PERMISSION_DENIED = 32012

    /** Any other share / save failure. */
    const val FAILED = 32013
}

/** Failure of an image share / save request, carrying a stable [ShareErrorCodes] code. */
class ShareException(
    message: String,
    errorCode: Int,
    cause: Throwable? = null
) : ToolkitException(message, errorCode, cause) {
    companion object {
        fun notConfigured(message: String) = ShareException(message, ShareErrorCodes.NOT_CONFIGURED)

        fun appNotInstalled(message: String) = ShareException(message, ShareErrorCodes.APP_NOT_INSTALLED)

        fun permissionDenied(message: String) = ShareException(message, ShareErrorCodes.PERMISSION_DENIED)

        fun failed(
            message: String,
            cause: Throwable? = null
        ) = ShareException(message, ShareErrorCodes.FAILED, cause)

        fun invalidParams(message: String) = ShareException(message, ErrorCodes.INVALID_PARAMS)
    }
}

/** Normalizes the optional `title` of `ccdao_shareImage`. */
object ShareTitle {
    const val MAX_CHARS = 64

    /** Blank → null; otherwise cut to [MAX_CHARS] Unicode code points (never splits a surrogate pair). */
    fun normalize(raw: String?): String? {
        if (raw == null || raw.isBlank()) return null
        if (raw.codePointCount(0, raw.length) <= MAX_CHARS) return raw
        return raw.substring(0, raw.offsetByCodePoints(0, MAX_CHARS))
    }
}

/**
 * Decodes and validates the base64 image carried by `ccdao_shareImage` / `ccdao_saveImage`.
 *
 * Contract (aligned with Swift and fasting-checkin TECH.md):
 * - Standard **padded** base64 only (lenient unpadded input is rejected).
 * - PNG / JPEG magic; decoded size ≤ [MAX_IMAGE_BYTES].
 * - Dimensions from PNG IHDR / JPEG SOF **before** any full bitmap decode:
 *   each side ≤ [MAX_IMAGE_SIDE_PX], width×height ≤ [MAX_IMAGE_PIXELS].
 */
object ShareImagePayload {
    /** Decoded size cap (a 3x poster PNG is well under 2 MB). */
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    /** Max width or height in pixels (header / bounds check). */
    const val MAX_IMAGE_SIDE_PX = 8192

    /** Max width × height in pixels. */
    const val MAX_IMAGE_PIXELS = 32 * 1024 * 1024

    private const val MAX_BASE64_CHARS = MAX_IMAGE_BYTES / 3 * 4 + 8
    private const val MAX_DATA_URL_HEADER_CHARS = 64
    private val DATA_URL_HEADER = Regex("^data:image/(?:png|jpe?g);base64,", RegexOption.IGNORE_CASE)
    private val BASE64_BODY = Regex("^[A-Za-z0-9+/]*={0,2}$")

    /**
     * Accepts raw base64 or a `data:image/(png|jpeg);base64,` URL; only PNG / JPEG bytes are allowed.
     * Any other `data:` header and any non-base64 character (besides ASCII whitespace) is rejected.
     * Base64 must include standard padding (`length % 4 == 0`).
     *
     * @throws ShareException (invalid params) on malformed, oversized or non-image input
     */
    fun decode(raw: String): ByteArray {
        if (raw.length > MAX_BASE64_CHARS + MAX_DATA_URL_HEADER_CHARS) {
            throw ShareException.invalidParams("Image too large")
        }
        // ASCII-only trim (Swift parity): Unicode spaces like EM SPACE / VT are rejected later.
        val trimmed = trimAsciiWhitespace(raw)
        val base64 =
            if (trimmed.startsWith("data:", ignoreCase = true)) {
                val header =
                    DATA_URL_HEADER.find(trimmed)
                        ?: throw ShareException.invalidParams("Unsupported data URL")
                trimmed.substring(header.value.length)
            } else {
                trimmed
            }
        if (base64.isBlank()) throw ShareException.invalidParams("Missing image")
        if (base64.length > MAX_BASE64_CHARS) throw ShareException.invalidParams("Image too large")
        val compact = base64.filterNot { it == '\n' || it == '\r' || it == ' ' || it == '\t' }
        if (compact.isEmpty()) throw ShareException.invalidParams("Missing image")
        if (compact.length % 4 != 0 || !BASE64_BODY.matches(compact)) {
            throw ShareException.invalidParams("Image is not valid base64")
        }
        val bytes =
            try {
                Base64.getDecoder().decode(compact)
            } catch (_: IllegalArgumentException) {
                throw ShareException.invalidParams("Image is not valid base64")
            }
        if (bytes.size > MAX_IMAGE_BYTES) throw ShareException.invalidParams("Image too large")
        if (!isPng(bytes) && !isJpeg(bytes)) {
            throw ShareException.invalidParams("Only PNG or JPEG images are supported")
        }
        val (width, height) =
            readDimensions(bytes)
                ?: throw ShareException.invalidParams("Image dimensions could not be read")
        if (width <= 0 || height <= 0) {
            throw ShareException.invalidParams("Image dimensions could not be read")
        }
        if (width > MAX_IMAGE_SIDE_PX || height > MAX_IMAGE_SIDE_PX) {
            throw ShareException.invalidParams(
                "Image side exceeds $MAX_IMAGE_SIDE_PX px"
            )
        }
        val pixels = width.toLong() * height.toLong()
        if (pixels > MAX_IMAGE_PIXELS) {
            throw ShareException.invalidParams(
                "Image exceeds $MAX_IMAGE_PIXELS pixels"
            )
        }
        return bytes
    }

    /** PNG IHDR or JPEG SOF size without allocating a bitmap. */
    fun readDimensions(bytes: ByteArray): Pair<Int, Int>? =
        when {
            isPng(bytes) -> readPngSize(bytes)
            isJpeg(bytes) -> readJpegSize(bytes)
            else -> null
        }

    private fun isPng(b: ByteArray): Boolean =
        b.size > 8 &&
            b[0] == 0x89.toByte() &&
            b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() &&
            b[3] == 0x47.toByte()

    private fun isJpeg(b: ByteArray): Boolean = b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()

    private fun readPngSize(b: ByteArray): Pair<Int, Int>? {
        // signature(8) + len(4) + "IHDR"(4) + width(4) + height(4)
        if (b.size < 24) return null
        if (b[12] != 'I'.code.toByte() ||
            b[13] != 'H'.code.toByte() ||
            b[14] != 'D'.code.toByte() ||
            b[15] != 'R'.code.toByte()
        ) {
            return null
        }
        val width = u32be(b, 16)
        val height = u32be(b, 20)
        if (width > Int.MAX_VALUE || height > Int.MAX_VALUE) return null
        return width.toInt() to height.toInt()
    }

    private fun readJpegSize(b: ByteArray): Pair<Int, Int>? {
        var i = 2
        // Need at least marker(1+) + length(2); SOF dims need through i+6 once length starts at i.
        while (i + 1 < b.size) {
            if (b[i] != 0xFF.toByte()) {
                i += 1
                continue
            }
            var marker = b[i + 1].toInt() and 0xFF
            i += 2
            while (marker == 0xFF && i < b.size) {
                marker = b[i].toInt() and 0xFF
                i += 1
            }
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01) continue
            if (marker in 0xD0..0xD7) continue
            if (i + 1 >= b.size) return null
            val segLen = ((b[i].toInt() and 0xFF) shl 8) or (b[i + 1].toInt() and 0xFF)
            if (segLen < 2) return null
            // SOF0–SOF15 except DHT(0xC4), JPG(0xC8), DAC(0xCC)
            val isSof =
                marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isSof) {
                // Length field (2) + precision (1) + height (2) + width (2) ⇒ segLen >= 8, bytes through i+6.
                if (segLen < 8 || i + 7 > b.size) return null
                val height = ((b[i + 3].toInt() and 0xFF) shl 8) or (b[i + 4].toInt() and 0xFF)
                val width = ((b[i + 5].toInt() and 0xFF) shl 8) or (b[i + 6].toInt() and 0xFF)
                return width to height
            }
            if (i + segLen > b.size) return null
            i += segLen
        }
        return null
    }

    private fun u32be(
        b: ByteArray,
        off: Int
    ): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    private fun trimAsciiWhitespace(s: String): String {
        var start = 0
        var end = s.length

        fun isAsciiWs(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r'
        while (start < end && isAsciiWs(s[start])) start++
        while (end > start && isAsciiWs(s[end - 1])) end--
        return if (start == 0 && end == s.length) s else s.substring(start, end)
    }
}

/**
 * Best-effort extraction of `network` + `nonce` from a (possibly oversized) postMessage JSON
 * string without allocating a full parse of a multi-megabyte body.
 *
 * Requires the provider UUID `nonce` (not numeric `id`): injected provider `requestQueue` is keyed
 * on `nonce`, so settling with `id` would not clear the pending callback.
 */
object PostMessagePeek {
    private const val PEEK_CHARS = 4096
    private val NETWORK = Regex("\"network\"\\s*:\\s*\"([^\"]+)\"")
    private val NONCE = Regex("\"nonce\"\\s*:\\s*\"([^\"]+)\"")

    data class Ids(
        val network: String,
        val nonce: String
    )

    fun peekIds(json: String): Ids? {
        val peek = if (json.length <= PEEK_CHARS) json else json.substring(0, PEEK_CHARS)
        val network = NETWORK.find(peek)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return null
        val nonce = NONCE.find(peek)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return null
        return Ids(network, nonce)
    }
}
