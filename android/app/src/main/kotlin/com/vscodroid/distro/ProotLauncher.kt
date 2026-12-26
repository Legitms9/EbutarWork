package com.vscodroid.distro

import java.io.File

/**
 * How a distro is started: one argv, one environment, and a script the terminal
 * profile points at.
 *
 * Three constraints decide everything in here, and each one was measured rather
 * than assumed.
 *
 * 1. **The proot binary has to live in `nativeLibraryDir`.** SELinux denies
 *    `execute_no_trans` on `app_data_file` for a `targetSdk` of 29 or higher, so a
 *    proot downloaded into `filesDir` cannot be started at all. It is packaged as
 *    `libproot.so` in `jniLibs`, the same trick the app already uses for bash, node
 *    and the exec trampoline, because that directory is the only one the package
 *    manager extracts with the execute bit.
 * 2. **`libtalloc.so.2` cannot be packaged beside it.** The package manager only
 *    extracts names ending in `.so`, and proot's DT_NEEDED names the versioned
 *    file. It is therefore unpacked into a data directory and found through
 *    `LD_LIBRARY_PATH`: `dlopen` out of `filesDir` is permitted where `execve` is
 *    not, and that asymmetry is the whole reason the library can be there.
 * 3. **The proot build this app uses was linked against `libtermux-exec.so`.**
 *    That is the library the app already ships for its own terminal, and naming it
 *    in `LD_PRELOAD` is not optional: without it the loader refuses to start the
 *    binary, with a message about the loader not being found rather than a missing
 *    library.
 *
 * Nothing here reads Android state, so the argv and the environment are held by a
 * JVM test. Whether the kernel then allows the sequence is the instrumented
 * suite's question, and no JVM test can answer it.
 */
object ProotLauncher {

    /** The packaged name of the proot executable, as extracted by the package manager. */
    const val PROOT_LIBRARY = "libproot.so"

    /** The guest's shell, and what the terminal profile starts. */
    private const val GUEST_SHELL = "/bin/sh"

    data class Invocation(val executable: String, val argv: List<String>, val env: Map<String, String>)

    /**
     * The binds every guest gets.
     *
     * `/dev`, `/proc` and `/sys` are what a shell needs before it can run anything
     * that matters: without `/dev/pts` no terminal is interactive, and without
     * `/proc` most tools misbehave in ways that read as distribution bugs. `/proc`
     * carries a second purpose worth naming: it is mounted by the host for its own
     * process, and proot's ptrace work needs a consistent view of it.
     */
    private val BINDS = listOf("/dev", "/proc", "/sys")

    fun executable(nativeLibraryDir: File): File = File(nativeLibraryDir, PROOT_LIBRARY)

    /**
     * The invocation that enters [rootfs] as a login shell, or runs [command].
     *
     * `-0` presents the guest a fake root, which is what makes `apt` and `apk`
     * work without any privilege on the device; it is not privilege escalation and
     * grants nothing outside the rootfs. `--link2symlink` is required rather than
     * preferred: Android refuses `link(2)` on a rootfs, and a distribution's
     * package manager creates hard links on its first upgrade.
     */
    fun invocation(
        proot: File,
        rootfs: File,
        libDir: File,
        tmpDir: File,
        linkDir: File,
        workDir: String = "/root",
        command: List<String> = listOf(GUEST_SHELL, "-l"),
        execPreload: File? = null,
    ): Invocation {
        val argv = mutableListOf(
            "--kill-on-exit",
            "--link2symlink",
            "-0",
            "-r", rootfs.absolutePath,
            "-w", workDir,
        )
        for (bind in BINDS) {
            argv += listOf("-b", bind)
        }
        argv += command

        // A guest that inherits the host's PATH finds the host's binaries by bare
        // name, and the ones it finds first are the ones Android refuses to run.
        // The guest is given a distribution's PATH and nothing else.
        val guestPath = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

        val env = mutableMapOf(
            "PROOT_TMP_DIR" to tmpDir.absolutePath,
            "PROOT_L2S_DIR" to linkDir.absolutePath,
            // proot reports a seccomp failure as an unexplained crash on kernels
            // where the filter cannot be installed after Android has its own.
            // Setting this is the documented workaround, and it costs a syscall
            // filter that this workload never relied on.
            "PROOT_NO_SECCOMP" to "1",
            "HOME" to "/root",
            "PATH" to guestPath,
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
        )
        val libraryPath = mutableListOf(libDir.absolutePath)
        execPreload?.parentFile?.let { libraryPath += it.absolutePath }
        env["LD_LIBRARY_PATH"] = libraryPath.joinToString(":")
        // Named, not inherited: the host terminal's own LD_PRELOAD names a library
        // under filesDir by absolute path, and passing that through to a guest
        // process makes the guest loader try to map a host library as its own.
        if (execPreload != null) env["LD_PRELOAD"] = execPreload.absolutePath

        return Invocation(proot.absolutePath, argv, env)
    }

    /**
     * A script the terminal profile can name.
     *
     * The editor's terminal profiles take a program and arguments, and the
     * arguments a guest needs include values that change with the install
     * directory. Writing one script per distro keeps that knowledge in one place
     * and keeps the settings file from holding an argument list that has to be
     * rewritten whenever a path moves.
     */
    fun launchScript(invocation: Invocation): String = buildString {
        appendLine("#!/bin/sh")
        appendLine("# Generated by VSCodroid for one installed distribution. Edits are overwritten.")
        for ((key, value) in invocation.env.toSortedMap()) {
            appendLine("export $key=${shellQuote(value)}")
        }
        append("exec ${shellQuote(invocation.executable)}")
        for (argument in invocation.argv) {
            append(' ')
            append(shellQuote(argument))
        }
        appendLine()
        appendLine("exit 127")
    }

    /**
     * Single quotes, with the one sequence a single-quoted string cannot hold.
     *
     * A path can contain a quote, a space, `$` or a newline, and a guest argument
     * list assembled by concatenation is how a workspace directory becomes a
     * command. Nothing here is sanitised or rejected; the quote makes it inert and
     * the value arrives at the program unchanged.
     */
    fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
