package com.fonde.terminal

import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue

/**
 * Owns one shell subprocess attached to a pty, pumping its output into a
 * [TerminalEmulator] and forwarding user input back to it.
 */
class TerminalSession(
    private val shellPath: String,
    private val args: Array<String>,
    private val env: Array<String>,
    private val cwd: String,
    initialRows: Int,
    initialCols: Int,
    private val callback: Callback,
) {
    interface Callback {
        /** Called on the main thread whenever the screen contents changed. */
        fun onScreenUpdated()

        /** Called on the main thread when the shell process exits. */
        fun onSessionFinished(exitCode: Int)
    }

    val emulator = TerminalEmulator(initialRows, initialCols) { bytes -> write(bytes) }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val writeQueue = LinkedBlockingQueue<ByteArray>()

    private var ptmFd = -1
    private var pid = -1
    private var pfd: ParcelFileDescriptor? = null

    @Volatile
    var isRunning = false
        private set

    fun start() {
        val pidArray = IntArray(1)
        ptmFd = TermPty.createSubprocess(
            shellPath, args, env, cwd,
            emulator.rows, emulator.cols, pidArray,
        )
        if (ptmFd < 0) {
            synchronized(emulator) {
                emulator.appendLocalMessage("\r\n[Không thể tạo pty]\r\n")
            }
            notifyUpdate()
            return
        }
        pid = pidArray[0]
        isRunning = true

        val fileDescriptor = ParcelFileDescriptor.adoptFd(ptmFd)
        pfd = fileDescriptor

        Thread({ readLoop(fileDescriptor) }, "TermReader").start()
        Thread({ writeLoop(fileDescriptor) }, "TermWriter").start()
        Thread({
            val exit = TermPty.waitFor(pid)
            isRunning = false
            mainHandler.post { callback.onSessionFinished(exit) }
        }, "TermWaiter").start()
    }

    private fun readLoop(fileDescriptor: ParcelFileDescriptor) {
        val input = FileInputStream(fileDescriptor.fileDescriptor)
        val buffer = ByteArray(8192)
        try {
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                synchronized(emulator) { emulator.append(buffer, n) }
                notifyUpdate()
            }
        } catch (_: IOException) {
            // pty closed – process exited
        }
    }

    private fun writeLoop(fileDescriptor: ParcelFileDescriptor) {
        val outStream = FileOutputStream(fileDescriptor.fileDescriptor)
        try {
            while (true) {
                val data = writeQueue.take()
                if (data.isEmpty()) break // shutdown sentinel
                outStream.write(data)
                outStream.flush()
            }
        } catch (_: Exception) {
            // interrupted or pty closed
        }
    }

    private var updatePending = false

    private fun notifyUpdate() {
        // Coalesce redraw notifications so fast output doesn't flood the UI thread.
        synchronized(this) {
            if (updatePending) return
            updatePending = true
        }
        mainHandler.post {
            synchronized(this) { updatePending = false }
            callback.onScreenUpdated()
        }
    }

    fun write(data: ByteArray) {
        if (isRunning) writeQueue.offer(data)
    }

    fun write(text: String) = write(text.toByteArray(Charsets.UTF_8))

    /** Writes pasted text, honoring bracketed paste mode. */
    fun paste(text: String) {
        val bracketed = synchronized(emulator) { emulator.bracketedPaste }
        if (bracketed) {
            write("\u001b[200~")
            write(text)
            write("\u001b[201~")
        } else {
            write(text)
        }
    }

    fun resize(rows: Int, cols: Int) {
        synchronized(emulator) { emulator.resize(rows, cols) }
        if (isRunning && ptmFd >= 0) TermPty.setPtyWindowSize(ptmFd, rows, cols)
    }

    fun finish() {
        if (pid > 0) TermPty.sendSignal(pid, 9)
        writeQueue.offer(ByteArray(0))
        try {
            pfd?.close()
        } catch (_: IOException) {
        }
    }
}
