package com.vscodroid.distro

import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/**
 * Verification and unpacking for a rootfs archive.
 *
 * Both halves are written against hostile input. The archive comes off the
 * network, and its contents become a filesystem the user's terminal runs in, so an
 * entry naming `../../` or a symlink pointing outside the tree is not a corrupt
 * archive to be retried: it is the whole compromise. The zip path in
 * ToolchainHttpDownloader refuses the same shapes for the same reason, and the
 * rules are restated here rather than shared because the formats differ and a
 * shared helper would grow into the union of both.
 *
 * Nothing here touches Android, so the rules are held by a JVM test with archives
 * built for it rather than by a device. What a JVM test cannot settle, that the
 * extracted loader is then executable under the app's SELinux domain, is the
 * instrumented suite's question.
 */
object RootfsImage {

    /** Refused above these. A rootfs that wants more is not one of the two catalog entries. */
    const val MAX_ENTRIES = 200_000
    const val MAX_BYTES = 3L * 1024 * 1024 * 1024

    class Refused(reason: String) : Exception(reason)

    /**
     * The digest of [file], lowercase hex.
     *
     * Streamed, because a rootfs is hundreds of megabytes and reading it into an
     * array to hash it would be the largest allocation in the app.
     */
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Unpacks [archive] into [dest], which must be empty or absent.
     *
     * Returns the number of bytes written. Throws [Refused] for anything that
     * would place a file, a directory or a link outside [dest], and leaves what it
     * wrote behind on purpose: the caller deletes the staging directory, and a
     * partial tree that is cleaned up by its owner is easier to reason about than
     * one this function half-removed.
     */
    fun extractTarGz(archive: File, dest: File, isCancelled: () -> Boolean = { false }): Long {
        if (dest.exists() && dest.list()?.isNotEmpty() == true) {
            throw Refused("destination is not empty: $dest")
        }
        if (!dest.exists() && !dest.mkdirs()) throw Refused("cannot create $dest")
        val destPath = dest.canonicalFile.toPath()

        GZIPInputStream(archive.inputStream().buffered(64 * 1024), 64 * 1024).use { input ->
            var entries = 0
            var written = 0L
            var longName: String? = null
            while (true) {
                if (isCancelled()) throw Refused("cancelled")
                val header = readFully(input, 512) ?: break
                if (header.all { it == 0.toByte() }) break
                val name = parseName(header)
                val prefix = field(header, 345, 155)
                val fullName = if (longName != null) {
                    longName!!.also { longName = null }
                } else if (prefix.isNotEmpty()) {
                    "$prefix/$name"
                } else {
                    name
                }
                val size = parseOctalLong(field(header, 124, 12))
                val mode = parseOctal(field(header, 100, 8))
                val type = header[156].toInt().toChar()

                when (type) {
                    // GNU long name: the body is the name of the next entry.
                    'L' -> {
                        val length = (padded(size) ?: throw Refused("truncated long name")).toInt()
                        longName = String(readFully(input, length) ?: throw Refused("truncated long name"))
                            .trimEnd('\u0000')
                        continue
                    }
                    // PAX and global headers are metadata this unpacker does not use.
                    'x', 'g', 'K' -> {
                        skipFully(input, padded(size) ?: throw Refused("truncated pax header"))
                        continue
                    }
                }

                entries++
                if (entries > MAX_ENTRIES) throw Refused("more than $MAX_ENTRIES entries")

                val target = resolve(destPath, fullName)
                when (type) {
                    '5' -> {
                        if (!target.toFile().mkdirs() && !target.toFile().isDirectory) {
                            throw Refused("cannot create $target")
                        }
                        skipFully(input, padded(size) ?: throw Refused("truncated entry"))
                    }
                    '0', '\u0000', '7' -> {
                        if (mode and 0b1000_0000_0000 != 0) throw Refused("$fullName is setuid")
                        target.parent?.toFile()?.mkdirs()
                        val bytes = copyEntry(input, target, size, isCancelled)
                        written += bytes
                        if (written > MAX_BYTES) throw Refused("more than $MAX_BYTES bytes")
                        // Mode is applied from the header rather than left to the
                        // umask: a guest binary without its execute bit is a
                        // distribution that answers "permission denied" to every
                        // command, and the archive is the only record of the bit.
                        applyMode(target.toFile(), mode)
                        val padding = (padded(size) ?: throw Refused("truncated entry")) - size
                        skipFully(input, padding)
                    }
                    '2' -> {
                        val linkTarget = field(header, 157, 100)
                        // A link is resolved against its own directory, so the
                        // check is on where it lands, not on what it says.
                        val parentPath = target.parent ?: throw Refused("$fullName has no parent")
                        val resolved = parentPath.resolve(linkTarget).normalize()
                        if (!resolved.startsWith(destPath)) throw Refused("$fullName escapes through a link")
                        target.parent?.toFile()?.mkdirs()
                        val link = target.toFile()
                        link.delete()
                        java.nio.file.Files.createSymbolicLink(link.toPath(), java.nio.file.Paths.get(linkTarget))
                        skipFully(input, padded(size) ?: throw Refused("truncated entry"))
                    }
                    '1' -> {
                        // Hard links are staged rather than created: Android refuses
                        // link(2) on a rootfs, which is why proot runs with
                        // --link2symlink and why a hard link here becomes a copy.
                        val linkTarget = resolve(destPath, field(header, 157, 100))
                        target.parent?.toFile()?.mkdirs()
                        val source = linkTarget.toFile()
                        if (!source.isFile) throw Refused("$fullName links a missing target")
                        source.copyTo(target.toFile(), overwrite = true)
                        skipFully(input, padded(size) ?: throw Refused("truncated entry"))
                    }
                    else -> throw Refused("$fullName is an entry type this unpacker refuses: $type")
                }
            }
            return written
        }
    }

    private fun copyEntry(input: InputStream, target: java.nio.file.Path, size: Long, isCancelled: () -> Boolean): Long {
        var remaining = size
        var written = 0L
        FileOutputStream(target.toFile()).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (remaining > 0) {
                if (isCancelled()) throw Refused("cancelled")
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read <= 0) throw Refused("archive ended inside $target")
                output.write(buffer, 0, read)
                remaining -= read
                written += read
            }
        }
        return written
    }

    /**
     * The single place a path from an archive becomes a path on this device.
     *
     * Canonical rather than normalised: a directory entry earlier in the archive
     * can make a later ordinary name point somewhere else, and only a resolved
     * path answers where. The prefix check is on the canonical destination so a
     * symlinked staging directory cannot widen it.
     */
    private fun resolve(dest: java.nio.file.Path, name: String): java.nio.file.Path {
        if (name.isBlank()) throw Refused("an entry has no name")
        if (name.startsWith("/")) throw Refused("$name is absolute")
        if (name.split('/').any { it == ".." }) throw Refused("$name walks up the tree")
        val candidate = dest.resolve(name).normalize()
        if (!candidate.startsWith(dest)) throw Refused("$name escapes the destination")
        return candidate
    }

    /**
     * Applies the header's permission bits.
     *
     * `setReadable` and friends take an `ownerOnly` flag, so what reaches the file
     * is the union the app can express: a bit granted to anyone other than the
     * owner is granted to everyone, because the process that reads this tree is
     * the owner and there is no second account on the device to grant it to. The
     * execute bit is the one that matters: a guest binary without it is a
     * distribution that answers every command with "permission denied".
     */
    private fun applyMode(target: File, mode: Int) {
        val ownerBits = (mode shr 6) and 0b111
        val otherBits = ((mode shr 3) and 0b111) or (mode and 0b111)
        target.setReadable(true, otherBits and 0b100 == 0)
        target.setWritable(ownerBits and 0b010 != 0, otherBits and 0b010 == 0)
        target.setExecutable(ownerBits and 0b001 != 0, otherBits and 0b001 == 0)
    }

    private fun padded(size: Long): Long? = if (size < 0) null else (size + 511) / 512 * 512

    private fun parseName(header: ByteArray): String =
        field(header, 0, 100).ifEmpty { throw Refused("an entry has no name") }

    private fun field(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset)
    }

    /**
     * One field, read as a number.
     *
     * Two widths, because the header uses both: a size is a Long and a mode is an
     * Int, and reading a size with the Int parser is how a 2 GiB member overflows
     * into a negative number that the padding arithmetic then turns into a read
     * past the end of the entry. 11 octal digits is the widest field a ustar header
     * carries, which needs 33 bits.
     */
    private fun parseOctalLong(text: String): Long {
        val trimmed = text.trim('\u0000', ' ')
        if (trimmed.isEmpty()) return 0L
        return try {
            trimmed.toLong(8)
        } catch (_: NumberFormatException) {
            throw Refused("a numeric field is not octal: $trimmed")
        }
    }

    private fun parseOctal(text: String): Int = parseOctalLong(text).toInt()

    private fun readFully(input: InputStream, count: Int): ByteArray? {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read <= 0) return if (offset == 0) null else throw Refused("archive ended inside a header")
            offset += read
        }
        return buffer
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val buffer = ByteArray(8 * 1024)
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
            if (read <= 0) throw Refused("archive ended inside an entry")
            remaining -= read
        }
    }
}
