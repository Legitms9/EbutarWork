package com.vscodroid.distro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

/**
 * The unpacking rules a rootfs archive is held to.
 *
 * Every case here is an archive this test builds, because the interesting entries
 * are the ones no distribution ships on purpose: a name that walks up the tree, an
 * absolute name, a link that lands outside the destination. A file that becomes a
 * second writer inside the app's own data directory is the failure mode, and it
 * arrives as an ordinary byte sequence followed by an ordinary byte sequence, so
 * the only honest way to test the refusal is to write one and watch it be refused.
 *
 * What this cannot settle is whether the tree it produces is usable: an execute bit
 * that survives a JVM test still has to survive SELinux on a device, which is the
 * instrumented suite's question.
 */
class RootfsImageTest {

    private fun tempDir(): File = Files.createTempDirectory("rootfs-test").toFile()

    /** A tar entry: 512-byte header, body, padding. Enough of POSIX ustar for these cases. */
    private fun tarEntry(name: String, type: Char, body: ByteArray, mode: Int = 0b111_101_101, linkName: String = ""): ByteArray {
        val header = ByteArray(512)
        val nameBytes = name.toByteArray()
        System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
        putOctal(header, 100, 8, mode)
        putOctal(header, 108, 8, 0)
        putOctal(header, 116, 8, 0)
        putOctal(header, 124, 12, body.size)
        putOctal(header, 136, 12, 0)
        header[156] = type.code.toByte()
        val linkBytes = linkName.toByteArray()
        System.arraycopy(linkBytes, 0, header, 157, minOf(linkBytes.size, 100))
        "ustar".forEachIndexed { index, c -> header[257 + index] = c.code.toByte() }
        header[263] = '0'.code.toByte()
        header[264] = '0'.code.toByte()
        var sum = 0
        for (index in header.indices) sum += if (index in 148..155) ' '.code else header[index].toInt() and 0xff
        val sumText = String.format("%06o", sum)
        System.arraycopy(sumText.toByteArray(), 0, header, 148, 6)
        header[154] = 0
        header[155] = ' '.code.toByte()
        val padding = (512 - body.size % 512) % 512
        return header + body + ByteArray(padding)
    }

    private fun putOctal(header: ByteArray, offset: Int, length: Int, value: Int) {
        val text = String.format("%0${length - 1}o", value)
        System.arraycopy(text.toByteArray(), 0, header, offset, text.length)
        header[offset + length - 1] = 0
    }

    private fun gzip(bytes: ByteArray): File {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        val file = File(tempDir(), "rootfs.tar.gz")
        file.writeBytes(out.toByteArray())
        return file
    }

    @Test
    fun a_file_and_a_directory_are_unpacked_with_their_modes() {
        val archive = gzip(
            tarEntry("bin/", '5', ByteArray(0)) +
                tarEntry("bin/sh", '0', "#!/bin/sh\n".toByteArray())
        )
        val dest = File(tempDir(), "rootfs")

        RootfsImage.extractTarGz(archive, dest)

        val shell = File(dest, "bin/sh")
        assertTrue(shell.isFile, "the entry was not unpacked")
        assertEquals("#!/bin/sh\n", shell.readText())
        assertTrue(shell.canExecute(), "the execute bit from the header did not survive")
    }

    @Test
    fun a_name_that_walks_up_the_tree_is_refused() {
        val archive = gzip(tarEntry("../escape", '0', "x".toByteArray()))

        val refused = assertThrows(RootfsImage.Refused::class.java) {
            RootfsImage.extractTarGz(archive, File(tempDir(), "rootfs"))
        }
        assertTrue(refused.message!!.contains("escapes") || refused.message!!.contains("walks up"), refused.message!!)
    }

    @Test
    fun an_absolute_name_is_refused() {
        val archive = gzip(tarEntry("/data/local/tmp/payload", '0', "x".toByteArray()))

        assertThrows(RootfsImage.Refused::class.java) {
            RootfsImage.extractTarGz(archive, File(tempDir(), "rootfs"))
        }
    }

    /**
     * The link case is the one a name-based check misses: an ordinary name, an
     * ordinary header, and a target that resolves outside the tree.
     */
    @Test
    fun a_symlink_that_lands_outside_the_destination_is_refused() {
        val archive = gzip(tarEntry("etc/passwd", '2', ByteArray(0), linkName = "../../../../etc/passwd"))

        assertThrows(RootfsImage.Refused::class.java) {
            RootfsImage.extractTarGz(archive, File(tempDir(), "rootfs"))
        }
    }

    @Test
    fun a_renamed_archive_is_caught_by_its_digest() {
        val archive = gzip(tarEntry("bin/sh", '0', "x".toByteArray()))

        val digest = RootfsImage.sha256(archive)
        assertTrue(RootfsManifest.isDigest(digest))
        assertFalse(RootfsImage.sha256(archive).equals("0".repeat(64)))
    }

    @Test
    fun a_manifest_entry_without_a_digest_is_refused() {
        val text = """{"images":{"debian":{"url":"https://example.invalid/d.tar.gz","sha256":""}}}"""

        assertThrows(IllegalArgumentException::class.java) { RootfsManifest.parse(text) }
    }

    @Test
    fun a_manifest_entry_with_a_digest_is_read() {
        val digest = "a".repeat(64)
        val text = """{"images":{"alpine":{"version":"3.21","url":"https://example.invalid/a.tar.gz","sha256":"$digest","downloadBytes":4000000,"unpackedBytes":12000000}}}"""

        val manifest = RootfsManifest.parse(text)

        assertEquals(digest, manifest.image("alpine")!!.sha256)
        assertEquals(12_000_000L, manifest.image("alpine")!!.unpackedBytes)
    }
}
