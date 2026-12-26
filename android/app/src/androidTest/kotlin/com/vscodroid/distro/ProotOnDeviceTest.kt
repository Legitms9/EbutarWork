package com.vscodroid.distro

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Whether a rootfs can be entered at all on this device, from this app's own
 * SELinux domain.
 *
 * This is the one question the whole distribution feature rests on and no JVM test
 * can ask. SELinux denies `execute_no_trans` on `app_data_file` for a `targetSdk`
 * of 29 or higher, so a file under `filesDir` cannot be `execve`d, whatever its
 * mode. Proot starts a guest by executing a path inside the rootfs, which is under
 * `filesDir`. Whether that works, and whether the system linker offers the way
 * through, is a kernel policy decision that only a process running as this app can
 * observe.
 *
 * Two controls are asserted before anything else, in the order that makes a pass
 * mean something:
 *
 *   * a copied payload under `filesDir` must FAIL to start, or the device is not
 *     enforcing the policy and every later case proves nothing;
 *   * the same payload started through `/system/bin/linker64` must succeed, which
 *     is the escape hatch the app already relies on for its own toolchains.
 *
 * The rootfs is supplied by the runner rather than downloaded, so this test needs
 * no network and no manifest:
 *
 *   ./gradlew connectedDebugAndroidTest \
 *     -Pandroid.testInstrumentationRunnerArguments.class=com.vscodroid.distro.ProotOnDeviceTest \
 *     -Pandroid.testInstrumentationRunnerArguments.distroRootfs=/data/local/tmp/alpine
 *
 * The directory has to be readable by the app. Without it every case that needs a
 * guest is skipped rather than failed, because a suite that fails on a device
 * nobody staged anything on is a suite that gets ignored.
 */
@RunWith(AndroidJUnit4::class)
class ProotOnDeviceTest {

    private lateinit var context: Context
    private lateinit var probeRoot: File
    private lateinit var libDir: File
    private lateinit var tmpDir: File
    private lateinit var linkDir: File
    private lateinit var rootfs: File

    private val nativeDir: File
        get() = File(context.applicationInfo.nativeLibraryDir)

    private val proot: File
        get() = File(nativeDir, ProotLauncher.PROOT_LIBRARY)

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        probeRoot = File(context.filesDir, "proot-probe").apply { deleteRecursively(); mkdirs() }
        libDir = File(probeRoot, "lib").apply { mkdirs() }
        tmpDir = File(probeRoot, "tmp").apply { mkdirs() }
        linkDir = File(probeRoot, "l2s").apply { mkdirs() }

        // The staged rootfs comes from the runner, and is copied into app storage
        // so the guest's writes land somewhere this process owns.
        val staged = InstrumentationRegistry.getArguments().getString("distroRootfs")
        rootfs = File(probeRoot, "rootfs")
        if (staged != null && File(staged).isDirectory) {
            File(staged).copyRecursively(rootfs, overwrite = true)
        }
    }

    @After
    fun tearDown() {
        probeRoot.deleteRecursively()
    }

    /**
     * The control. A working binary, copied under `filesDir`, mode 0755, run by
     * absolute path. It must not start.
     */
    @Test
    fun a_payload_under_filesDir_cannot_be_executed_directly() {
        val payload = copyPayload()

        val result = run(listOf(payload.absolutePath, "--version"), emptyMap())

        assertNotEquals(
            "a binary under filesDir executed directly, so this device does not enforce the " +
                "restriction the rest of this suite is about. Output: ${result.output}",
            0, result.status,
        )
    }

    /**
     * The escape hatch: the same bytes, started by the system linker, which is the
     * one executable path SELinux permits.
     */
    @Test
    fun the_system_linker_starts_the_same_payload() {
        val payload = copyPayload()

        val result = run(listOf("/system/bin/linker64", payload.absolutePath, "--version"), emptyMap())

        assertEquals("the linker could not start the payload: ${result.output}", 0, result.status)
    }

    /** proot itself, started the only way this app can start it. */
    @Test
    fun proot_reports_its_version() {
        assertTrue(
            "libproot.so is not in nativeLibraryDir. The APK was built without " +
                "scripts/download-proot.sh having run: $proot",
            proot.isFile,
        )

        val env = environment(File("/"), listOf("/bin/true"))
        val result = run(listOf(proot.absolutePath, "--version"), env)

        assertEquals("proot did not start: ${result.output}", 0, result.status)
        assertTrue("proot printed no version: ${result.output}", result.output.contains("PRoot"))
    }

    /**
     * The question. A guest shell, entered through the rootfs, running a command
     * that cannot be confused for anything else.
     */
    @Test
    fun the_guest_shell_runs_inside_the_rootfs() {
        assumeRootfs()

        val invocation = ProotLauncher.invocation(
            proot = proot,
            rootfs = rootfs,
            libDir = libDir,
            tmpDir = tmpDir,
            linkDir = linkDir,
            command = listOf("/bin/sh", "-c", "echo vscodroid-guest-ok"),
            execPreload = File(context.filesDir, "home/.vscodroid/libtermux-exec.so").takeIf { it.isFile },
        )
        val result = run(listOf(invocation.executable) + invocation.argv, invocation.env)

        assertEquals("the guest did not start: ${result.output}", 0, result.status)
        assertTrue("the guest did not run the command: ${result.output}", result.output.contains("vscodroid-guest-ok"))
    }

    /**
     * The binds, which is what makes the terminal usable rather than merely open:
     * without `/dev` and `/proc` a shell runs and every tool inside it misbehaves.
     */
    @Test
    fun the_guest_sees_dev_and_proc() {
        assumeRootfs()

        val result = runGuest("/bin/sh", "-c", "test -e /dev/null && test -d /proc/self && echo binds-ok")

        assertEquals("the guest has no /dev or /proc: ${result.output}", 0, result.status)
        assertTrue(result.output.contains("binds-ok"), result.output)
    }

    /**
     * The workspace: a file the host writes into the distro's home has to be
     * readable from inside, or the editor and the guest are two programs looking at
     * two different directories with the same name.
     */
    @Test
    fun a_file_written_by_the_host_is_readable_in_the_guest() {
        assumeRootfs()
        val userHome = File(rootfs, "home/user")
        if (!userHome.isDirectory && !userHome.mkdirs()) {
            assumeTrue("the staged rootfs has no writable /home/user", false)
        }
        File(userHome, "from-host.txt").writeText("written-by-the-app")

        val result = runGuest("/bin/sh", "-c", "cat /home/user/from-host.txt")

        assertEquals("the guest could not read the workspace: ${result.output}", 0, result.status)
        assertTrue(result.output.contains("written-by-the-app"), result.output)
    }

    private fun assumeRootfs() {
        assumeTrue(
            "no rootfs was staged: pass -Pandroid.testInstrumentationRunnerArguments.distroRootfs=<dir>",
            rootfs.isDirectory && rootfs.list()?.isNotEmpty() == true,
        )
    }

    private fun copyPayload(): File {
        val source = File(nativeDir, "libmake.so")
        assertTrue("libmake.so is not in nativeLibraryDir", source.isFile)
        val payload = File(probeRoot, "make")
        source.copyTo(payload, overwrite = true)
        assertTrue(payload.setExecutable(true, true))
        return payload
    }

    private fun environment(root: File, command: List<String>): Map<String, String> {
        val invocation = ProotLauncher.invocation(
            proot = proot,
            rootfs = root,
            libDir = libDir,
            tmpDir = tmpDir,
            linkDir = linkDir,
            command = command,
            execPreload = File(context.filesDir, "home/.vscodroid/libtermux-exec.so").takeIf { it.isFile },
        )
        // Version reporting runs before any guest exists, so the scratch
        // directories have to be made here: proot writes its embedded loader into
        // one and fails on a missing path rather than creating it.
        libDir.mkdirs()
        tmpDir.mkdirs()
        linkDir.mkdirs()
        File(libDir, "libtalloc.so.2").let { target ->
            val packaged = File(nativeDir, "libtalloc.so.2")
            if (!target.exists() && packaged.isFile) packaged.copyTo(target, overwrite = true)
        }
        return invocation.env
    }

    private fun runGuest(vararg command: String): Result {
        val invocation = ProotLauncher.invocation(
            proot = proot,
            rootfs = rootfs,
            libDir = libDir,
            tmpDir = tmpDir,
            linkDir = linkDir,
            command = command.toList(),
            execPreload = File(context.filesDir, "home/.vscodroid/libtermux-exec.so").takeIf { it.isFile },
        )
        return run(listOf(invocation.executable) + invocation.argv, invocation.env)
    }

    private data class Result(val status: Int, val output: String)

    private fun run(command: List<String>, env: Map<String, String>): Result {
        val builder = ProcessBuilder(command)
        builder.environment().clear()
        builder.environment().putAll(env)
        builder.directory(context.filesDir)
        builder.redirectErrorStream(true)
        val process = builder.start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return Result(-1, "$output\n[timed out]")
        }
        return Result(process.exitValue(), output)
    }
}
