package com.vscodroid.distro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The argv and the environment a guest is started with.
 *
 * These are worth pinning because every one of them is a value that a wrong edit
 * makes silently plausible. A missing `--link2symlink` fails on the guest's first
 * hard link, which is `apt` upgrading itself, not the install. A `PROOT_TMP_DIR`
 * that points outside app storage fails on a device with a read-only `/tmp`, and
 * only there. A guest that inherits the host's `PATH` runs the host's binaries,
 * which is the one thing the app may not do.
 *
 * Nothing here says the kernel allows any of it, which is the instrumented suite's
 * question.
 */
class ProotLauncherTest {

    private val proot = File("/data/app/lib/arm64/libproot.so")
    private val rootfs = File("/data/data/com.vscodroid/files/home/distros/debian/rootfs")
    private val libs = File("/data/data/com.vscodroid/files/home/.vscodroid/proot/lib")
    private val tmp = File("/data/data/com.vscodroid/files/home/.vscodroid/proot/tmp")
    private val links = File("/data/data/com.vscodroid/files/home/.vscodroid/proot/l2s")
    private val preload = File("/data/data/com.vscodroid/files/home/.vscodroid/libtermux-exec.so")

    private fun invocation() = ProotLauncher.invocation(proot, rootfs, libs, tmp, links, execPreload = preload)

    @Test
    fun the_root_is_the_installed_tree_and_the_guest_gets_a_fake_root() {
        val argv = invocation().argv

        assertEquals("-0", argv[argv.indexOf("-r") - 1])
        assertEquals(rootfs.absolutePath, argv[argv.indexOf("-r") + 1])
        assertTrue(argv.contains("--link2symlink"), "hard links are refused by Android; the flag is required")
        assertTrue(argv.contains("--kill-on-exit"), "a guest left running holds the terminal's process slot")
    }

    @Test
    fun dev_proc_and_sys_are_bound_so_a_pty_is_interactive() {
        val argv = invocation().argv

        for (path in listOf("/dev", "/proc", "/sys")) {
            val at = argv.indexOf(path)
            assertTrue(at > 0, "$path is not bound")
            assertEquals("-b", argv[at - 1], "$path is not introduced by -b")
        }
    }

    @Test
    fun the_guest_path_does_not_contain_a_host_binary_directory() {
        val env = invocation().env

        assertEquals("/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin", env["PATH"])
        assertFalse(env["PATH"]!!.contains("files/usr/bin") || env["PATH"]!!.contains("nativeLibraryDir"))
    }

    @Test
    fun proot_is_told_where_its_scratch_and_its_links_live() {
        val env = invocation().env

        assertEquals(tmp.absolutePath, env["PROOT_TMP_DIR"])
        assertEquals(links.absolutePath, env["PROOT_L2S_DIR"])
        assertEquals("1", env["PROOT_NO_SECCOMP"])
    }

    @Test
    fun the_library_search_path_names_the_directory_holding_libtalloc() {
        val parsed = invocation()

        val libraryPath = parsed.env["LD_LIBRARY_PATH"]!!.split(":")
        assertTrue(libraryPath.contains(libs.absolutePath), "libtalloc.so.2 is not reachable: $libraryPath")
        assertEquals(preload.absolutePath, parsed.env["LD_PRELOAD"])
        assertTrue(libraryPath.contains(preload.parentFile!!.absolutePath), "the preloaded library is not reachable")
    }

    @Test
    fun the_executable_is_the_packaged_library_in_the_native_directory() {
        assertEquals(
            File("/data/app/lib/arm64/libproot.so").absolutePath,
            ProotLauncher.executable(File("/data/app/lib/arm64")).absolutePath,
        )
        assertEquals("libproot.so", ProotLauncher.PROOT_LIBRARY)
    }

    /**
     * The script the terminal profile names. A quote in a path is the case worth
     * holding: the value has to arrive at the program unchanged, and it has to not
     * become a command on the way.
     */
    @Test
    fun the_launch_script_quotes_every_value_it_carries() {
        val invocation = ProotLauncher.invocation(
            proot = File("/data/app/lib/arm64/libproot.so"),
            rootfs = File("/data/data/com.vscodroid/files/home/distros/o'brien/rootfs"),
            libDir = libs,
            tmpDir = tmp,
            linkDir = links,
            execPreload = null,
        )

        val script = ProotLauncher.launchScript(invocation)

        assertTrue(script.startsWith("#!/bin/sh"), "the profile needs an interpreter line")
        assertTrue(script.contains("'/data/data/com.vscodroid/files/home/distros/o'\\''brien/rootfs'"), script)
        assertTrue(script.contains("exec '/data/app/lib/arm64/libproot.so'"), script)
        assertFalse(script.contains("export LD_PRELOAD"), "no preload was given, so none may be set")
        assertTrue(script.trimEnd().endsWith("exit 127"), "the script ends with a status that is not a shell's")
    }

    @Test
    fun a_command_can_replace_the_login_shell() {
        val invocation = ProotLauncher.invocation(
            proot, rootfs, libs, tmp, links, command = listOf("/usr/bin/env", "sh", "-c", "echo ok"),
        )

        assertTrue(invocation.argv.takeLast(4).containsAll(listOf("/usr/bin/env", "sh", "-c", "echo ok")))
    }
}
