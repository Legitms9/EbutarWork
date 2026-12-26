package com.vscodroid.distro

import android.content.Context
import com.vscodroid.util.Logger
import com.vscodroid.util.StorageManager
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Installing and removing one distribution's rootfs.
 *
 * The shape is ToolchainManager's, deliberately and without sharing code: download
 * to a staging directory, verify, unpack there, and rename into place only once
 * every step has succeeded. A rename is the one operation that leaves either the
 * old state or the new one, so an interrupted install never produces a rootfs that
 * looks installed and is not.
 *
 * Two rules are enforced here rather than in the caller. A rootfs is never
 * installed from a digest the caller supplied alone: the digest is checked against
 * the bytes on disk, and a mismatch deletes what was unpacked. And nothing is
 * removed except through [StorageManager.deleteRecursive] anchored at the app's
 * own files directory, so a distro id that has been tampered with cannot turn
 * "remove" into a delete somewhere else.
 */
class RootfsInstaller(private val context: Context) {

    private val tag = "RootfsInstaller"

    /** Where a distro is unpacked before it is renamed into place. */
    private fun stagingDir(id: String) = File(context.filesDir, "home/.vscodroid/distros-staging/$id")

    private fun stateFile(id: String) = File(RootfsCatalog.rootDir(context, id), "installed.json")

    /** Whether a distro's rootfs is complete, by the presence of its state file. */
    fun isInstalled(id: String): Boolean = stateFile(id).isFile && RootfsCatalog.rootfsDir(context, id).isDirectory

    /**
     * Free space a distro needs, which is its archive plus its unpacked tree plus a
     * margin.
     *
     * Both copies exist at once during an install, which is why the archive is in
     * the sum rather than treated as transient. The margin is the same 50 MB the
     * toolchain pre-flights use, for the same reason: a device admitted with less
     * than that is admitted to an install that will not finish.
     */
    fun requiredBytes(distro: RootfsCatalog.Distro, image: RootfsManifest.Image?): Long =
        (image?.unpackedBytes ?: distro.estimatedBytes) + (image?.downloadBytes ?: distro.downloadBytes) + 50L * 1024 * 1024

    fun hasRoomFor(bytes: Long): Boolean = context.filesDir.usableSpace > bytes

    /**
     * Installs [archive], which must hash to [sha256], as the distro [id].
     *
     * Returns the installed rootfs directory. The caller deletes nothing on
     * failure: the staging directory holds the only copy of a partially unpacked
     * tree and [discardStaging] is the single place that removes it, so a retry
     * starts from an empty directory rather than from whatever the last attempt
     * left.
     */
    fun installFromArchive(id: String, archive: File, sha256: String, isCancelled: () -> Boolean = { false }): File {
        val distro = RootfsCatalog.find(id) ?: throw IllegalArgumentException("unknown distro: $id")
        if (!RootfsManifest.isDigest(sha256)) throw IllegalArgumentException("not a digest: $sha256")

        val actual = RootfsImage.sha256(archive)
        if (!actual.equals(sha256, ignoreCase = true)) {
            throw IOException("digest mismatch for $id: expected $sha256, archive is $actual")
        }
        if (isInstalled(id)) throw IOException("$id is already installed")

        val staging = stagingDir(id)
        discardStaging(id)
        if (!staging.mkdirs()) throw IOException("cannot create ${staging.absolutePath}")
        try {
            when (distro.format) {
                RootfsCatalog.Format.TAR_GZ -> RootfsImage.extractTarGz(archive, staging, isCancelled)
            }
            val finalDir = RootfsCatalog.rootDir(context, id)
            finalDir.parentFile?.mkdirs()
            if (!staging.renameTo(finalDir)) throw IOException("cannot move the unpacked tree into place")
            stateFile(id).writeText("{\"id\":\"$id\",\"sha256\":\"$sha256\"}")
            Logger.i(tag, "installed $id")
            return RootfsCatalog.rootfsDir(context, id)
        } catch (failure: Throwable) {
            discardStaging(id)
            throw failure
        }
    }

    /** Downloads [url] into staging, verifying as it goes nowhere: the archive is hashed after it lands. */
    fun downloadTo(url: String, target: File, expectedBytes: Long, onProgress: (Int) -> Unit = {}): File {
        target.parentFile?.mkdirs()
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = true
            connection.connectTimeout = 30_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("User-Agent", "VSCodroid")
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code from $url")
            val length = connection.contentLengthLong.takeIf { it > 0 } ?: expectedBytes
            var copied = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (length > 0) onProgress((copied * 100 / length).toInt().coerceIn(0, 100))
                    }
                }
            }
            if (length > 0 && copied != length) throw IOException("short read from $url: $copied of $length bytes")
            return target
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Removes a distro, its rootfs and everything inside it.
     *
     * Anchored at the app's files directory: `deleteRecursive` refuses a path whose
     * ancestor resolves outside the root it was given, so an id that has been
     * tampered with cannot widen this into a delete somewhere else.
     */
    fun uninstall(id: String): Long {
        val removed = StorageManager.deleteRecursive(RootfsCatalog.rootDir(context, id), context.filesDir)
        discardStaging(id)
        Logger.i(tag, "removed $id, $removed entries")
        return removed
    }

    fun discardStaging(id: String) {
        StorageManager.deleteRecursive(stagingDir(id), context.filesDir)
    }

    /** Scratch for an archive on its way in, kept apart from the unpacked tree's own staging. */
    fun archiveTarget(id: String): File =
        File(context.filesDir, "home/.vscodroid/distros-staging/$id.tar.gz")
}
