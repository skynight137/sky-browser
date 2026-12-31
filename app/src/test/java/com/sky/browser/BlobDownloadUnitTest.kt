package com.sky.browser

import com.sky.browser.browser.BlobChunkAssembler
import com.sky.browser.browser.DownloadFilenameResolver
import com.sky.browser.browser.blobChunkChecksum
import com.sky.browser.browser.isDownloadManagerUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream

class BlobDownloadUnitTest {

    // ---- filename resolution ----

    @Test
    fun blobUuidBinBecomesApkFromMime() {
        assertEquals(
            "3f2a9c1e.apk",
            DownloadFilenameResolver.resolve(
                suggestedName = "3f2a9c1e.bin",
                mimeType = "application/vnd.android.package-archive"
            )
        )
    }

    @Test
    fun anchorDownloadNameWins() {
        assertEquals(
            "Sky-Browser-dev.apk",
            DownloadFilenameResolver.resolve(
                suggestedName = "Sky-Browser-dev.apk",
                mimeType = "application/octet-stream"
            )
        )
    }

    @Test
    fun contentDispositionWinsOverSuggested() {
        assertEquals(
            "release.apk",
            DownloadFilenameResolver.resolve(
                suggestedName = "uuid.bin",
                contentDisposition = "attachment; filename=\"release.apk\"",
                mimeType = "application/octet-stream"
            )
        )
    }

    @Test
    fun contentDispositionRfc5987() {
        assertEquals(
            "my app.apk",
            DownloadFilenameResolver.resolve(
                suggestedName = "uuid.bin",
                contentDisposition =
                    "attachment; filename*=UTF-8''my%20app.apk; filename=\"fallback.bin\""
            )
        )
    }

    @Test
    fun noExtensionGetsMimeExtension() {
        assertEquals(
            "download.pdf",
            DownloadFilenameResolver.resolve("download", mimeType = "application/pdf; charset=binary")
        )
        assertEquals(
            "photo.jpg",
            DownloadFilenameResolver.resolve("photo", mimeType = "image/jpeg")
        )
    }

    @Test
    fun realExtensionKeptEvenWhenMimeDiffers() {
        assertEquals(
            "archive.zip",
            DownloadFilenameResolver.resolve(
                "archive.zip",
                mimeType = "application/vnd.android.package-archive"
            )
        )
    }

    @Test
    fun binKeptWhenNothingKnown() {
        assertEquals(
            "data.bin",
            DownloadFilenameResolver.resolve("data.bin", mimeType = "application/octet-stream")
        )
        assertNull(DownloadFilenameResolver.extensionForMime("application/octet-stream"))
    }

    @Test
    fun magicSniffing() {
        val pk = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)
        // ZIP container alone is zip, never a guessed apk.
        assertEquals("zip", DownloadFilenameResolver.extensionFromMagic(pk))
        assertEquals(
            "apk",
            DownloadFilenameResolver.extensionFromMagic(
                pk, listOf("AndroidManifest.xml", "classes.dex")
            )
        )
        assertEquals(
            "file.apk",
            DownloadFilenameResolver.resolve(
                "file.bin",
                mimeType = "application/octet-stream",
                head = pk,
                zipEntryNames = listOf("AndroidManifest.xml")
            )
        )
        assertEquals(
            "pdf",
            DownloadFilenameResolver.extensionFromMagic("%PDF-1.7".toByteArray())
        )
        assertEquals(
            "png",
            DownloadFilenameResolver.extensionFromMagic(
                byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            )
        )
        assertNull(DownloadFilenameResolver.extensionFromMagic(byteArrayOf(1, 2, 3)))
        assertNull(DownloadFilenameResolver.extensionFromMagic(null))
    }

    @Test
    fun sanitizeStripsPathsAndControls() {
        assertEquals("evil.apk", DownloadFilenameResolver.sanitize("../../evil.apk"))
        assertEquals("a_b.apk", DownloadFilenameResolver.sanitize("a:b.apk"))
        assertEquals("download", DownloadFilenameResolver.sanitize("  "))
        assertEquals("download", DownloadFilenameResolver.sanitize(null))
    }

    @Test
    fun uniqueNameSuffixes() {
        assertEquals(
            "app.apk",
            DownloadFilenameResolver.uniqueName("app.apk", setOf("other.apk"))
        )
        assertEquals(
            "app (2).apk",
            DownloadFilenameResolver.uniqueName(
                "app.apk", setOf("app.apk", "app (1).apk")
            )
        )
        assertEquals(
            "README (1)",
            DownloadFilenameResolver.uniqueName("README", setOf("README"))
        )
    }

    // ---- chunk reassembly ----

    @Test
    fun chunksReassembleInOrder() {
        val out = ByteArrayOutputStream()
        val assembler = BlobChunkAssembler(expectedSize = 11, maxBytes = 1024) {
            out.write(it)
        }
        assembler.accept(0, "hello ".toByteArray())
        assembler.accept(1, "world".toByteArray())
        assembler.finish()
        assertEquals("hello world", out.toString("UTF-8"))
        assertEquals(11L, assembler.receivedBytes)
    }

    @Test
    fun emptyBlobFinishes() {
        val assembler = BlobChunkAssembler(expectedSize = 0, maxBytes = 1024) { }
        assembler.finish()
    }

    @Test
    fun outOfOrderAndDuplicateChunksRejected() {
        val assembler = BlobChunkAssembler(expectedSize = 10, maxBytes = 1024) { }
        assertThrows(IllegalStateException::class.java) {
            assembler.accept(1, "x".toByteArray())
        }
        // A failed assembler stays failed.
        assertThrows(IllegalStateException::class.java) {
            assembler.accept(0, "x".toByteArray())
        }
    }

    @Test
    fun overflowAndShortTransferRejected() {
        val over = BlobChunkAssembler(expectedSize = 3, maxBytes = 1024) { }
        assertThrows(IllegalStateException::class.java) {
            over.accept(0, "toolong".toByteArray())
        }
        val short = BlobChunkAssembler(expectedSize = 10, maxBytes = 1024) { }
        short.accept(0, "abc".toByteArray())
        assertThrows(IllegalStateException::class.java) { short.finish() }
    }

    @Test
    fun sizeOverCapRejectedAtStart() {
        assertThrows(IllegalArgumentException::class.java) {
            BlobChunkAssembler(expectedSize = 600L * 1024 * 1024, maxBytes = 512L * 1024 * 1024) { }
        }
    }

    // ---- DownloadManager vs MediaStore URI gate (live dev-98 FAILED flip) ----

    @Test
    fun downloadManagerUrisRecognized() {
        assertEquals(true, isDownloadManagerUri("content://downloads/my_downloads/42"))
        assertEquals(true, isDownloadManagerUri("content://downloads/all_downloads/42"))
    }

    @Test
    fun mediaStoreBlobUriIsNotDownloadManager() {
        // Blob/data downloads are recorded with this URI; querying
        // DownloadManager with its id flipped them to FAILED.
        assertEquals(false, isDownloadManagerUri("content://media/external/downloads/568"))
        assertEquals(false, isDownloadManagerUri("content://downloads/my_downloads/"))
        assertEquals(false, isDownloadManagerUri("content://downloads/my_downloads/abc"))
        assertEquals(false, isDownloadManagerUri("file:///storage/emulated/0/Download/a.apk"))
        assertEquals(false, isDownloadManagerUri(null))
        assertEquals(false, isDownloadManagerUri(""))
    }

    // ---- chunk checksum (must match the JS producer exactly) ----

    @Test
    fun chunkChecksumMatchesJsFnv1a() {
        assertEquals(2166136261L, blobChunkChecksum(ByteArray(0)))
        assertEquals(1335831723L, blobChunkChecksum("hello".toByteArray()))
        assertEquals(
            2426689733L,
            blobChunkChecksum(ByteArray(256) { it.toByte() })
        )
    }
}
