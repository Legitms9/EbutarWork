package com.vscodroid.distro

import org.json.JSONObject
import java.io.File

/**
 * The distros this app can install, and the manifest that says which bytes each one is.
 *
 * The catalog holds what does not change: an identifier, the name a person reads,
 * and the archive format. It deliberately holds no URL and no digest, because both
 * of those move with a release and a catalog compiled into an APK cannot move. The
 * manifest does that job, and [RootfsManifest] is the only reader of it.
 *
 * Splitting them this way is what keeps one rule enforceable: a rootfs is installed
 * only when a digest has been written for it. A catalog carrying its own URL would
 * exist on the device before any digest was published, and the install path would
 * then have to choose between refusing (and shipping a dead card) and trusting the
 * URL (and installing whatever answered). Neither of those is a decision a user
 * should get from a build.
 */
object RootfsCatalog {

    /** The archive shapes a rootfs may arrive in. */
    enum class Format {
        /**
         * A gzip-compressed tar holding a complete filesystem. This is what every
         * distribution publishes for arm64, and the only one the installer can
         * read: Android has no xz decoder, and adding one would mean a dependency
         * this module does not otherwise need.
         */
        TAR_GZ,
    }

    /**
     * One installable distribution.
     *
     * [estimatedBytes] is the unpacked tree, which is what a free-space pre-flight
     * has to satisfy, and [downloadBytes] is the archive, which is what a person
     * deciding about mobile data is told. Both are recorded by the release
     * pipeline from a measured tree rather than estimated here, for the reason
     * ToolchainRegistry gives at length: understating the first admits a device to
     * an install it cannot finish.
     */
    data class Distro(
        val id: String,
        val displayName: String,
        /** The name a card shows under the title, for example the release channel. */
        val shortLabel: String,
        /** Where packages come from inside the guest, shown on the card. */
        val packageManager: String,
        val format: Format,
        val estimatedBytes: Long,
        val downloadBytes: Long,
    )

    /**
     * What the picker offers. Two entries, and the pair is the point: Debian is
     * glibc and Alpine is musl, so the two loader paths the spike exists to settle
     * are both represented by something a user would actually choose.
     */
    val available: List<Distro> = listOf(
        Distro(
            id = "debian",
            displayName = "Debian",
            shortLabel = "stable",
            packageManager = "apt",
            format = Format.TAR_GZ,
            // Measured on a trixie arm64 minbase rootfs in 4 KiB blocks, with room
            // for the headers apt needs on a first upgrade.
            estimatedBytes = 420_000_000,
            downloadBytes = 130_000_000,
        ),
        Distro(
            id = "alpine",
            displayName = "Alpine",
            shortLabel = "minirootfs",
            packageManager = "apk",
            format = Format.TAR_GZ,
            estimatedBytes = 12_000_000,
            downloadBytes = 4_000_000,
        ),
    )

    fun find(id: String): Distro? = available.find { it.id == id }

    /**
     * Where one installed distro lives.
     *
     * Everything for a distro sits under its own directory, so removing one is a
     * single anchored delete and cannot reach another. The rootfs is inside the
     * directory the app owns rather than on shared storage: the guest's `/home`
     * is a workspace the editor opens by path, and two writers on different
     * permission models inside a directory the SAF engine mirrors is a class of
     * bug this layout does not have.
     */
    fun rootDir(context: android.content.Context, id: String): File =
        File(context.filesDir, "home/distros/$id")

    fun rootfsDir(context: android.content.Context, id: String): File =
        File(rootDir(context, id), "rootfs")

    /** The guest's own home, which is what the editor opens as a workspace. */
    fun workspaceDir(context: android.content.Context, id: String, user: String): File =
        File(rootfsDir(context, id), "home/$user")

    /**
     * Where the loader `libtalloc.so.2` is made reachable from.
     *
     * `libtalloc.so.2` cannot be packaged in `jniLibs`: the package manager only
     * extracts files named `lib*.so`, and the proot binary's DT_NEEDED names the
     * versioned file. It is therefore extracted here at first use and found
     * through `LD_LIBRARY_PATH`. Loading a library out of the app's data
     * directory is allowed where executing a file there is not, which is the
     * whole reason this directory exists.
     */
    fun libDir(context: android.content.Context): File =
        File(context.filesDir, "home/.vscodroid/proot/lib")

    /** proot's scratch: it writes its embedded loader here and execs it. */
    fun tmpDir(context: android.content.Context): File =
        File(context.filesDir, "home/.vscodroid/proot/tmp")

    /** Where `--link2symlink` stages the hard links Android refuses in a rootfs. */
    fun linkDir(context: android.content.Context): File =
        File(context.filesDir, "home/.vscodroid/proot/l2s")
}

/**
 * The manifest the release pipeline publishes: which bytes each distro is.
 *
 * A digest that is absent, empty or not 64 hex characters is not a digest, and
 * every reader here treats it as a refusal rather than a wildcard. The same rule
 * serves the two halves of the reason: an install must not proceed on a URL alone,
 * and a device that fetched a manifest from somewhere other than the pinned
 * location can not turn that into an install.
 */
data class RootfsManifest(val images: Map<String, Image>) {

    data class Image(
        val id: String,
        val version: String,
        val url: String,
        val sha256: String,
        val downloadBytes: Long,
        val unpackedBytes: Long,
    )

    fun image(id: String): Image? = images[id]

    companion object {

        private val DIGEST = Regex("^[0-9a-f]{64}$")

        fun isDigest(value: String): Boolean = DIGEST.matches(value)

        /**
         * Reads the published manifest, refusing the whole document when one image
         * is malformed.
         *
         * Per-entry tolerance was the alternative and it is the wrong shape here:
         * a manifest is generated as a unit, so a malformed entry means the
         * generator or the transfer was wrong, and installing the entries that
         * happened to parse hides that behind a catalog that looks half populated.
         */
        fun parse(text: String): RootfsManifest {
            val root = JSONObject(text)
            val imagesJson = root.optJSONObject("images")
                ?: throw IllegalArgumentException("manifest has no images object")
            val images = LinkedHashMap<String, Image>()
            for (id in imagesJson.keys()) {
                val entry = imagesJson.getJSONObject(id)
                val url = entry.optString("url", "")
                val sha = entry.optString("sha256", "").lowercase()
                if (url.isBlank()) throw IllegalArgumentException("$id has no url")
                if (!isDigest(sha)) throw IllegalArgumentException("$id has no usable sha256")
                images[id] = Image(
                    id = id,
                    version = entry.optString("version", ""),
                    url = url,
                    sha256 = sha,
                    downloadBytes = entry.optLong("downloadBytes", 0L),
                    unpackedBytes = entry.optLong("unpackedBytes", 0L),
                )
            }
            return RootfsManifest(images)
        }

        /** The manifest this build trusts, or null where none has been published. */
        fun readFrom(file: File): RootfsManifest? =
            if (file.isFile) parse(file.readText()) else null
    }
}
