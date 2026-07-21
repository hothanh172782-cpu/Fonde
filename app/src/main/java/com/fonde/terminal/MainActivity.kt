package com.fonde.terminal

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.widget.Button
import java.io.File

class MainActivity : Activity(), TerminalSession.Callback {

    companion object {
        // Survives configuration changes and activity recreation while the
        // app process lives, so the shell keeps running.
        private var activeSession: TerminalSession? = null
    }

    private lateinit var terminalView: TerminalView
    private lateinit var ctrlButton: Button
    private lateinit var altButton: Button

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        terminalView = findViewById(R.id.terminal_view)
        ctrlButton = findViewById(R.id.key_ctrl)
        altButton = findViewById(R.id.key_alt)

        terminalView.onModifiersConsumed = { updateModifierButtons() }

        setupExtraKeys()

        val session = activeSession ?: createSession().also { activeSession = it }
        terminalView.session = session
        terminalView.requestFocus()
    }

    private fun createSession(): TerminalSession {
        val home = File(filesDir, "home").apply { mkdirs() }
        val env = arrayOf(
            "TERM=xterm-256color",
            "HOME=${home.absolutePath}",
            "TMPDIR=${cacheDir.absolutePath}",
            "PATH=/system/bin:/system/xbin:/product/bin:/vendor/bin",
            "ANDROID_DATA=/data",
            "ANDROID_ROOT=/system",
            "LANG=en_US.UTF-8",
        )
        val session = TerminalSession(
            shellPath = "/system/bin/sh",
            args = arrayOf("/system/bin/sh", "-i"),
            env = env,
            cwd = home.absolutePath,
            initialRows = 24,
            initialCols = 80,
            callback = this,
        )
        session.start()
        return session
    }

    private fun setupExtraKeys() {
        ctrlButton.setOnClickListener {
            terminalView.ctrlPending = !terminalView.ctrlPending
            updateModifierButtons()
        }
        altButton.setOnClickListener {
            terminalView.altPending = !terminalView.altPending
            updateModifierButtons()
        }
        findViewById<Button>(R.id.key_esc).setOnClickListener {
            terminalView.sendRawBytes(byteArrayOf(0x1B))
        }
        findViewById<Button>(R.id.key_tab).setOnClickListener {
            terminalView.sendRawBytes(byteArrayOf('\t'.code.toByte()))
        }
        findViewById<Button>(R.id.key_up).setOnClickListener { terminalView.sendCursorKey('A') }
        findViewById<Button>(R.id.key_down).setOnClickListener { terminalView.sendCursorKey('B') }
        findViewById<Button>(R.id.key_left).setOnClickListener { terminalView.sendCursorKey('D') }
        findViewById<Button>(R.id.key_right).setOnClickListener { terminalView.sendCursorKey('C') }
        findViewById<Button>(R.id.key_home).setOnClickListener { terminalView.sendEscapeSequence("[H") }
        findViewById<Button>(R.id.key_end).setOnClickListener { terminalView.sendEscapeSequence("[F") }
        findViewById<Button>(R.id.key_pipe).setOnClickListener { terminalView.sendTextToTerminal("|") }
        findViewById<Button>(R.id.key_minus).setOnClickListener { terminalView.sendTextToTerminal("-") }
        findViewById<Button>(R.id.key_slash).setOnClickListener { terminalView.sendTextToTerminal("/") }
        findViewById<Button>(R.id.key_paste).setOnClickListener { pasteFromClipboard() }
        findViewById<Button>(R.id.key_kbd).setOnClickListener { terminalView.toggleSoftKeyboard() }
    }

    private fun updateModifierButtons() {
        ctrlButton.isActivated = terminalView.ctrlPending
        ctrlButton.alpha = if (terminalView.ctrlPending) 1f else 0.6f
        altButton.isActivated = terminalView.altPending
        altButton.alpha = if (terminalView.altPending) 1f else 0.6f
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (!text.isNullOrEmpty()) {
            activeSession?.paste(text)
        }
    }

    override fun onScreenUpdated() {
        terminalView.invalidate()
    }

    override fun onSessionFinished(exitCode: Int) {
        val session = activeSession ?: return
        synchronized(session.emulator) {
            session.emulator.appendLocalMessage(
                "\r\n\u001b[33m[Tiến trình đã kết thúc (mã $exitCode) – nhấn phím bất kỳ để khởi động lại]\u001b[0m\r\n",
            )
        }
        terminalView.invalidate()
        restartOnNextKey = true
    }

    private var restartOnNextKey = false

    override fun onResume() {
        super.onResume()
        // Restart the shell if it died while we were away, or on user request.
        maybeRestartSession()
    }

    private fun maybeRestartSession() {
        val session = activeSession
        if (session != null && !session.isRunning && restartOnNextKey) {
            restartOnNextKey = false
            session.finish()
            activeSession = createSession()
            terminalView.session = activeSession
        }
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        maybeRestartSession()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            activeSession?.finish()
            activeSession = null
        }
    }
}
