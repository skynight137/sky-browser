package com.sky.browser.browser

import java.net.URLDecoder

/**
 * Pure download-filename resolution, shared by http/data/blob downloads.
 *
 * The old path fed every URL through URLUtil.guessFileName with an
 * application/octet-stream fallback, so a blob: APK (whose URL is an opaque
 * UUID and whose real name/type live only in the page) always landed as
 * "<uuid>.bin" and had to be renamed by hand. Resolution order here:
 *
 * 1. Content-Disposition filename (filename* RFC 5987 wins over filename).
 * 2. The page's own suggested name (anchor `download` attribute for blob:,
 *    otherwise the guessed name).
 * 3. Extension from the real MIME type (blob.type / data: header / server),
 *    then from magic bytes when the MIME type is generic.
 *
 * A ".bin" extension is only kept when nothing better is known.
 */
object DownloadFilenameResolver {

    private val GENERIC_MIMES = setOf(
        "", "application/octet-stream", "binary/octet-stream",
        "application/x-download", "application/force-download"
    )

    private val MIME_EXTENSIONS = mapOf(
        "application/vnd.android.package-archive" to "apk",
        "application/zip" to "zip",
        "application/x-zip-compressed" to "zip",
        "application/pdf" to "pdf",
        "image/png" to "png",
        "image/jpeg" to "jpg",
        "image/gif" to "gif",
        "image/webp" to "webp",
        "image/svg+xml" to "svg",
        "image/x-icon" to "ico",
        "image/vnd.microsoft.icon" to "ico",
        "video/mp4" to "mp4",
        "video/webm" to "webm",
        "audio/mpeg" to "mp3",
        "audio/ogg" to "ogg",
        "audio/wav" to "wav",
        "audio/x-wav" to "wav",
        "text/plain" to "txt",
        "text/html" to "html",
        "text/csv" to "csv",
        "application/json" to "json",
        "application/xml" to "xml",
        "text/xml" to "xml",
        "application/gzip" to "gz",
        "application/x-gzip" to "gz",
        "application/x-tar" to "tar",
        "application/x-7z-compressed" to "7z",
        "application/vnd.rar" to "rar",
        "application/x-rar-compressed" to "rar",
        "application/msword" to "doc",
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" to "docx",
        "application/vnd.ms-excel" to "xls",
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" to "xlsx",
        "application/vnd.ms-powerpoint" to "ppt",
        "application/vnd.openxmlformats-officedocument.presentationml.presentation" to "pptx",
        "application/epub+zip" to "epub"
    )

    /** Normalizes a MIME type: lowercase, parameters stripped. */
    fun normalizeMime(mimeType: String?): String =
        mimeType.orEmpty().substringBefore(';').trim().lowercase()

    fun isGenericMime(mimeType: String?): Boolean =
        normalizeMime(mimeType) in GENERIC_MIMES

    /** Extension for a MIME type, or null when unknown/generic. */
    fun extensionForMime(mimeType: String?): String? =
        MIME_EXTENSIONS[normalizeMime(mimeType)]

    /**
     * Extension from magic bytes, or null when unrecognized. A ZIP container
     * is an APK only when [zipEntryNames] proves it (AndroidManifest.xml at
     * the root); without entry evidence it stays "zip", never a guessed apk.
     */
    fun extensionFromMagic(head: ByteArray?, zipEntryNames: Collection<String>? = null): String? {
        if (head == null || head.isEmpty()) return null
        fun startsWith(vararg bytes: Int): Boolean =
            head.size >= bytes.size && bytes.indices.all { head[it] == bytes[it].toByte() }
        fun asciiAt(offset: Int, text: String): Boolean =
            head.size >= offset + text.length &&
                text.indices.all { head[offset + it] == text[it].code.toByte() }
        return when {
            // PK\x03\x04 local file, PK\x05\x06 empty archive, PK\x07\x08 spanned.
            startsWith(0x50, 0x4B, 0x03, 0x04) ||
                startsWith(0x50, 0x4B, 0x05, 0x06) ||
                startsWith(0x50, 0x4B, 0x07, 0x08) ->
                if (zipEntryNames?.any { it == "AndroidManifest.xml" } == true) "apk" else "zip"
            asciiAt(0, "%PDF-") -> "pdf"
            startsWith(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> "png"
            startsWith(0xFF, 0xD8, 0xFF) -> "jpg"
            asciiAt(0, "GIF87a") || asciiAt(0, "GIF89a") -> "gif"
            asciiAt(0, "RIFF") && asciiAt(8, "WEBP") -> "webp"
            startsWith(0x1F, 0x8B) -> "gz"
            asciiAt(4, "ftyp") -> "mp4"
            asciiAt(0, "ID3") || startsWith(0xFF, 0xFB) -> "mp3"
            else -> null
        }
    }

    /** Filename from a Content-Disposition header, or null when absent. */
    fun contentDispositionFilename(contentDisposition: String?): String? {
        if (contentDisposition.isNullOrBlank()) return null
        // RFC 5987: filename*=UTF-8''name%20here.apk (wins over filename=).
        Regex("""filename\*\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)?.groupValues?.get(1)?.trim()?.trim('"')
            ?.let { raw ->
                val encoded = raw.substringAfter("''", raw)
                val decoded = runCatching {
                    URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8")
                }.getOrNull()
                if (!decoded.isNullOrBlank()) return decoded
            }
        Regex("""filename\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)?.groupValues?.get(1)
            ?.takeIf { it.isNotBlank() }?.let { return it }
        Regex("""filename\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
            .find(contentDisposition)?.groupValues?.get(1)?.trim()?.trim('"')
            ?.takeIf { it.isNotBlank() }?.let { return it }
        return null
    }

    /** Strips path separators/control chars; never returns a blank name. */
    fun sanitize(filename: String?): String {
        val cleaned = filename.orEmpty()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]"), "_")
            .trim()
            .trim('.')
            .trim()
        return cleaned.ifBlank { "download" }
    }

    private fun extensionOf(filename: String): String =
        filename.substringAfterLast('.', "").lowercase()
            .takeIf { it.isNotEmpty() && it.length <= 10 && it.all { c -> c.isLetterOrDigit() } }
            ?: ""

    private fun withExtension(filename: String, extension: String): String {
        val base = filename.removeSuffix(".${extensionOf(filename)}")
            .removeSuffix(".")
            .ifBlank { "download" }
        val cappedBase = if (base.length > 180) base.take(180).trimEnd() else base
        return "$cappedBase.$extension"
    }

    /**
     * Resolves the final filename. [suggestedName] is the page/server hint
     * (anchor download attribute or guessed name); [head]/[zipEntryNames]
     * are content evidence used only when the MIME type is generic or the
     * name would otherwise end in .bin.
     */
    fun resolve(
        suggestedName: String?,
        contentDisposition: String? = null,
        mimeType: String? = null,
        head: ByteArray? = null,
        zipEntryNames: Collection<String>? = null
    ): String {
        val fromDisposition = contentDispositionFilename(contentDisposition)
        var name = sanitize(fromDisposition ?: suggestedName)
        val knownExtension = extensionForMime(mimeType)
            ?: extensionFromMagic(head, zipEntryNames)
        val currentExtension = extensionOf(name)
        name = when {
            // No extension at all: add the known one.
            currentExtension.isEmpty() ->
                if (knownExtension != null) withExtension(name, knownExtension) else name
            // .bin is a placeholder, not knowledge: replace when we know better.
            currentExtension == "bin" && knownExtension != null ->
                withExtension(name, knownExtension)
            else -> name
        }
        return name
    }

    /** "name.apk" -> "name (1).apk" until unused (pre-Q file writes). */
    fun uniqueName(filename: String, existing: Set<String>): String {
        if (filename !in existing) return filename
        val extension = extensionOf(filename)
        val base = if (extension.isEmpty()) filename
            else filename.removeSuffix(".$extension")
        var n = 1
        while (true) {
            val candidate = if (extension.isEmpty()) "$base ($n)"
                else "$base ($n).$extension"
            if (candidate !in existing) return candidate
            n++
        }
    }
}

/**
 * True only for Android DownloadManager record URIs
 * (`content://downloads/my_downloads/<id>` while downloading,
 * `content://downloads/all_downloads/<id>` once resolved).
 *
 * Blob/data downloads are written through MediaStore and recorded as
 * `content://media/external/downloads/<id>` — a different provider whose
 * row id means nothing to DownloadManager. Querying DownloadManager with
 * a MediaStore id finds no row and flipped finished blob downloads to
 * FAILED in the Downloads list (live dev-98), so every DownloadManager
 * lookup must gate on this first.
 */
fun isDownloadManagerUri(uri: String?): Boolean {
    if (uri.isNullOrBlank()) return false
    val prefix = "content://downloads/"
    if (!uri.startsWith(prefix)) return false
    val rest = uri.removePrefix(prefix)
    val collection = rest.substringBefore('/')
    val id = rest.substringAfter('/', "")
    return (collection == "my_downloads" || collection == "all_downloads") &&
        id.isNotEmpty() && id.all { it.isDigit() }
}

/**
 * FNV-1a 32-bit checksum of one blob chunk, computed identically by the
 * page producer (JS) and verified natively before the chunk is written.
 * Order/size checks alone cannot see same-size corruption in transport;
 * a checksum mismatch fails the transfer instead of saving a corrupt file.
 */
fun blobChunkChecksum(bytes: ByteArray): Long {
    var hash = 0x811c9dc5L
    for (b in bytes) {
        hash = hash xor (b.toLong() and 0xFF)
        hash = (hash * 0x01000193L) and 0xFFFFFFFFL
    }
    return hash
}

/**
 * Sequential chunk reassembly for blob downloads: chunks must arrive in
 * order, exactly fill the declared size, and never exceed the cap. Pure
 * logic — the caller supplies the sink (temp file) and decoded bytes.
 */
class BlobChunkAssembler(
    val expectedSize: Long,
    val maxBytes: Long,
    private val sink: (ByteArray) -> Unit
) {
    var receivedBytes: Long = 0L
        private set
    private var nextIndex: Int = 0
    private var failed: String? = null

    init {
        require(expectedSize >= 0) { "negative blob size" }
        require(expectedSize <= maxBytes) {
            "file too large (${expectedSize / (1024 * 1024)} MB, over ${maxBytes / (1024 * 1024)} MB)"
        }
    }

    /** Accepts one chunk; throws IllegalStateException on any violation. */
    fun accept(index: Int, bytes: ByteArray) {
        failed?.let { throw IllegalStateException(it) }
        try {
            check(index == nextIndex) {
                "chunk out of order (got $index, expected $nextIndex)"
            }
            check(receivedBytes + bytes.size <= expectedSize) {
                "received more bytes than declared size"
            }
            check(receivedBytes + bytes.size <= maxBytes) { "file too large" }
            sink(bytes)
            receivedBytes += bytes.size
            nextIndex++
        } catch (e: Exception) {
            failed = e.message ?: "chunk rejected"
            throw IllegalStateException(failed, e)
        }
    }

    /** Verifies the transfer is complete; throws when short. */
    fun finish() {
        failed?.let { throw IllegalStateException(it) }
        check(receivedBytes == expectedSize) {
            "incomplete transfer ($receivedBytes of $expectedSize bytes)"
        }
    }
}
