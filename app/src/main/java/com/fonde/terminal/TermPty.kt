package com.fonde.terminal

/** JNI bridge to the native PTY helper library. */
object TermPty {
    init {
        System.loadLibrary("termpty")
    }

    /**
     * Forks a subprocess attached to a new pseudo-terminal.
     *
     * @return the pty master file descriptor; [pidOut] receives the child pid.
     */
    @JvmStatic
    external fun createSubprocess(
        cmd: String,
        args: Array<String>,
        env: Array<String>,
        cwd: String,
        rows: Int,
        cols: Int,
        pidOut: IntArray,
    ): Int

    @JvmStatic
    external fun setPtyWindowSize(fd: Int, rows: Int, cols: Int)

    /** Blocks until the process exits; returns exit code (negative = killed by signal). */
    @JvmStatic
    external fun waitFor(pid: Int): Int

    @JvmStatic
    external fun sendSignal(pid: Int, sig: Int)
}
