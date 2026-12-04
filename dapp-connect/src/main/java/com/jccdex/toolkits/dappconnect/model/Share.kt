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

/** Decodes and validates the base64 image carried by `ccdao_shareImage` / `ccdao_saveImage`. */
object ShareImagePayload {
    /** Decoded size cap (a 3x poster PNG is well under 2 MB). */
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    private const val MAX_BASE64_CHARS = MAX_IMAGE_BYTES / 3 * 4 + 8
    private const val MAX_DATA_URL_HEADER_CHARS = 64
    private val DATA_URL_HEADER = Regex("^data:image/(?:png|jpe?g);base64,", RegexOption.IGNORE_CASE)

    /**
     * Accepts raw base64 or a `data:image/(png|jpeg);base64,` URL; only PNG / JPEG bytes are allowed.
     * Any other `data:` header and any non-base64 character (besides ASCII whitespace) is rejected.
     *
     * @throws ShareException (invalid params) on malformed, oversized or non-image input
     */
    fun decode(raw: String): ByteArray {
        if (raw.length > MAX_BASE64_CHARS + MAX_DATA_URL_HEADER_CHARS) {
            throw ShareException.invalidParams(
                "Image too large"
            )
        }
        val trimmed = raw.trim()
        val base64 =
            if (trimmed.startsWith("data:", ignoreCase = true)) {
                val header = DATA_URL_HEADER.find(trimmed) ?: throw ShareException.invalidParams("Unsupported data URL")
                trimmed.substring(header.value.length)
            } else {
                trimmed
            }
        if (base64.isBlank()) throw ShareException.invalidParams("Missing image")
        if (base64.length > MAX_BASE64_CHARS) throw ShareException.invalidParams("Image too large")
        val bytes =
            try {
                Base64.getDecoder().decode(base64.filterNot { it == '\n' || it == '\r' || it == ' ' || it == '\t' })
            } catch (_: IllegalArgumentException) {
                throw ShareException.invalidParams("Image is not valid base64")
            }
        if (bytes.size > MAX_IMAGE_BYTES) throw ShareException.invalidParams("Image too large")
        if (!isPng(bytes) && !isJpeg(bytes)) throw ShareException.invalidParams("Only PNG or JPEG images are supported")
        return bytes
    }

    private fun isPng(b: ByteArray): Boolean =
        b.size > 8 &&
            b[0] == 0x89.toByte() &&
            b[1] == 0x50.toByte() &&
            b[2] == 0x4E.toByte() &&
            b[3] == 0x47.toByte()

    private fun isJpeg(b: ByteArray): Boolean = b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()
}
