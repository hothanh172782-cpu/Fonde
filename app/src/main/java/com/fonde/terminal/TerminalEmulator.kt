package com.fonde.terminal

import java.text.Normalizer

/**
 * A VT100/xterm-style terminal emulator: consumes the byte stream produced by
 * the shell and maintains the screen state that [TerminalView] renders.
 *
 * All public methods must be called while synchronized on this object.
 */
class TerminalEmulator(
    rows: Int,
    cols: Int,
    private val output: (ByteArray) -> Unit,
) {
    companion object {
        const val DEFAULT_FG = 0xFFE0E0E0.toInt()
        const val DEFAULT_BG = 0xFF0E1014.toInt()
        const val MAX_SCROLLBACK = 2000

        /** Standard 256-color xterm palette. */
        val PALETTE = IntArray(256).also { p ->
            val base = intArrayOf(
                0xFF000000.toInt(), 0xFFCD3131.toInt(), 0xFF0DBC79.toInt(), 0xFFE5E510.toInt(),
                0xFF2472C8.toInt(), 0xFFBC3FBC.toInt(), 0xFF11A8CD.toInt(), 0xFFE5E5E5.toInt(),
                0xFF666666.toInt(), 0xFFF14C4C.toInt(), 0xFF23D18B.toInt(), 0xFFF5F543.toInt(),
                0xFF3B8EEA.toInt(), 0xFFD670D6.toInt(), 0xFF29B8DB.toInt(), 0xFFFFFFFF.toInt(),
            )
            System.arraycopy(base, 0, p, 0, 16)
            val steps = intArrayOf(0, 95, 135, 175, 215, 255)
            var i = 16
            for (r in 0..5) for (g in 0..5) for (b in 0..5) {
                p[i++] = 0xFF000000.toInt() or (steps[r] shl 16) or (steps[g] shl 8) or steps[b]
            }
            for (gray in 0..23) {
                val v = 8 + gray * 10
                p[i++] = 0xFF000000.toInt() or (v shl 16) or (v shl 8) or v
            }
        }
    }

    var rows = rows; private set
    var cols = cols; private set

    private val mainBuffer = ScreenBuffer(rows, cols, MAX_SCROLLBACK)
    private val altBuffer = ScreenBuffer(rows, cols, 0)
    var screen = mainBuffer; private set
    private var isAltScreen = false

    var cursorX = 0; private set
    var cursorY = 0; private set
    var cursorVisible = true; private set

    val scrollbackSize: Int get() = if (isAltScreen) 0 else mainBuffer.scrollback.size

    // Current text attributes.
    private var curFg = DEFAULT_FG
    private var curBg = DEFAULT_BG
    private var curFlags = 0

    // Modes.
    private var autoWrap = true
    private var originMode = false
    var applicationCursorKeys = false; private set
    var bracketedPaste = false; private set

    // Scrolling region (inclusive).
    private var scrollTop = 0
    private var scrollBottom = rows - 1

    private var wrapPending = false

    private class SavedCursor(var x: Int = 0, var y: Int = 0, var fg: Int = DEFAULT_FG, var bg: Int = DEFAULT_BG, var flags: Int = 0)

    private val savedCursorMain = SavedCursor()
    private val savedCursorAlt = SavedCursor()

    /** Incremented on every visible change; the view uses it to know when to redraw. */
    var changeCount = 0; private set

    // ---- Escape sequence parser state ----
    private enum class State { NORMAL, ESC, CSI, OSC, CHARSET, ESC_POUND }

    private var state = State.NORMAL
    private val csiParams = ArrayList<Int>(8)
    private var csiCurrent = -1
    private var csiPrivate = 0.toChar()
    private val oscBuffer = StringBuilder()
    private var oscEscPending = false

    // ---- Incremental UTF-8 decoding ----
    private var utfPending = 0
    private var utfCodePoint = 0

    var title: String? = null; private set

    init {
        mainBuffer.init(DEFAULT_FG, DEFAULT_BG)
        altBuffer.init(DEFAULT_FG, DEFAULT_BG)
    }

    /** Retrieves a visible row, where [displayRow] 0 is the top of the screen and
     * [scrollOffset] is how many history rows the user has scrolled up. */
    fun getDisplayRow(displayRow: Int, scrollOffset: Int): TermRow {
        if (isAltScreen || scrollOffset <= 0) return screen.row(displayRow.coerceIn(0, rows - 1))
        val sb = mainBuffer.scrollback
        val fromSb = scrollOffset - 1 - displayRow
        return if (fromSb >= 0 && fromSb < sb.size) {
            sb[sb.size - 1 - fromSb]
        } else {
            screen.row((displayRow - scrollOffset).coerceIn(0, rows - 1))
        }
    }

    fun append(buffer: ByteArray, length: Int) {
        for (i in 0 until length) {
            processByte(buffer[i].toInt() and 0xFF)
        }
        changeCount++
    }

    private fun processByte(b: Int) {
        // UTF-8 decoding happens below escape processing only for printable data;
        // escape sequences are pure ASCII, so decode first, then dispatch.
        if (utfPending > 0) {
            if (b in 0x80..0xBF) {
                utfCodePoint = (utfCodePoint shl 6) or (b and 0x3F)
                utfPending--
                if (utfPending == 0) processCodePoint(utfCodePoint)
            } else {
                utfPending = 0
                processCodePoint(0xFFFD)
                processByte(b)
            }
            return
        }
        when {
            b < 0x80 -> processCodePoint(b)
            b in 0xC2..0xDF -> { utfPending = 1; utfCodePoint = b and 0x1F }
            b in 0xE0..0xEF -> { utfPending = 2; utfCodePoint = b and 0x0F }
            b in 0xF0..0xF4 -> { utfPending = 3; utfCodePoint = b and 0x07 }
            else -> processCodePoint(0xFFFD)
        }
    }

    private fun processCodePoint(cp: Int) {
        when (state) {
            State.NORMAL -> when (cp) {
                7 -> {} // BEL
                8 -> { if (cursorX > 0) cursorX--; wrapPending = false }
                9 -> { cursorX = minOf(cols - 1, (cursorX / 8 + 1) * 8); wrapPending = false }
                10, 11, 12 -> lineFeed()
                13 -> { cursorX = 0; wrapPending = false }
                14, 15 -> {} // SO/SI charset switching – ignored
                27 -> state = State.ESC
                in 0..31, 127 -> {} // other control chars ignored
                else -> emitCodePoint(cp)
            }
            State.ESC -> handleEsc(cp)
            State.CSI -> handleCsi(cp)
            State.OSC -> handleOsc(cp)
            State.CHARSET -> state = State.NORMAL // skip charset designator
            State.ESC_POUND -> { // ESC # 8 = DECALN screen alignment test
                if (cp == '8'.code) {
                    for (y in 0 until rows) screen.row(y).also { row ->
                        for (x in 0 until cols) row.set(x, 'E', curFg, curBg, 0)
                    }
                }
                state = State.NORMAL
            }
        }
    }

    private fun handleEsc(cp: Int) {
        state = State.NORMAL
        when (cp.toChar()) {
            '[' -> {
                state = State.CSI
                csiParams.clear()
                csiCurrent = -1
                csiPrivate = 0.toChar()
            }
            ']' -> {
                state = State.OSC
                oscBuffer.setLength(0)
                oscEscPending = false
            }
            '7' -> saveCursor()
            '8' -> restoreCursor()
            'D' -> lineFeed()
            'E' -> { cursorX = 0; lineFeed() }
            'M' -> reverseLineFeed()
            'c' -> reset()
            '(', ')', '*', '+' -> state = State.CHARSET
            '#' -> state = State.ESC_POUND
            '=', '>' -> {} // keypad modes – ignored
            else -> {}
        }
    }

    private fun handleCsi(cp: Int) {
        val c = cp.toChar()
        when {
            c in '0'..'9' -> {
                csiCurrent = (if (csiCurrent < 0) 0 else csiCurrent) * 10 + (c - '0')
                if (csiCurrent > 99999) csiCurrent = 99999
            }
            c == ';' -> { csiParams.add(if (csiCurrent < 0) 0 else csiCurrent); csiCurrent = -1 }
            c == '?' || c == '>' || c == '!' || c == '<' || c == '=' -> csiPrivate = c
            c in ' '..'/' -> {} // intermediate bytes – ignored
            else -> {
                if (csiCurrent >= 0 || csiParams.isNotEmpty()) {
                    csiParams.add(if (csiCurrent < 0) 0 else csiCurrent)
                }
                state = State.NORMAL
                executeCsi(c)
            }
        }
    }

    private fun csiParam(index: Int, default: Int): Int {
        val v = csiParams.getOrNull(index) ?: return default
        return if (v == 0) default else v
    }

    private fun executeCsi(cmd: Char) {
        when (cmd) {
            'A' -> { cursorY = maxOf(topMargin(), cursorY - csiParam(0, 1)); wrapPending = false }
            'B' -> { cursorY = minOf(bottomMargin(), cursorY + csiParam(0, 1)); wrapPending = false }
            'C' -> { cursorX = minOf(cols - 1, cursorX + csiParam(0, 1)); wrapPending = false }
            'D' -> { cursorX = maxOf(0, cursorX - csiParam(0, 1)); wrapPending = false }
            'E' -> { cursorX = 0; cursorY = minOf(bottomMargin(), cursorY + csiParam(0, 1)) }
            'F' -> { cursorX = 0; cursorY = maxOf(topMargin(), cursorY - csiParam(0, 1)) }
            'G', '`' -> { cursorX = (csiParam(0, 1) - 1).coerceIn(0, cols - 1); wrapPending = false }
            'H', 'f' -> setCursorPosition(csiParam(1, 1) - 1, csiParam(0, 1) - 1)
            'J' -> eraseDisplay(csiParams.getOrNull(0) ?: 0)
            'K' -> eraseLine(csiParams.getOrNull(0) ?: 0)
            'L' -> insertLines(csiParam(0, 1))
            'M' -> deleteLines(csiParam(0, 1))
            'P' -> deleteChars(csiParam(0, 1))
            '@' -> insertChars(csiParam(0, 1))
            'X' -> eraseChars(csiParam(0, 1))
            'S' -> repeat(csiParam(0, 1)) { screen.scrollUp(scrollTop, scrollBottom, curFg, curBg, keepHistory = false) }
            'T' -> repeat(csiParam(0, 1)) { screen.scrollDown(scrollTop, scrollBottom, curFg, curBg) }
            'd' -> { cursorY = (csiParam(0, 1) - 1).coerceIn(0, rows - 1); wrapPending = false }
            'r' -> {
                if (csiPrivate == 0.toChar()) {
                    scrollTop = (csiParam(0, 1) - 1).coerceIn(0, rows - 2)
                    scrollBottom = (csiParam(1, rows) - 1).coerceIn(scrollTop + 1, rows - 1)
                    setCursorPosition(0, 0)
                }
            }
            'h' -> setMode(true)
            'l' -> setMode(false)
            'm' -> selectGraphicRendition()
            'n' -> when (csiParams.getOrNull(0)) {
                5 -> output("\u001b[0n".toByteArray())
                6 -> output("\u001b[${cursorY + 1};${cursorX + 1}R".toByteArray())
            }
            'c' -> if (csiPrivate == 0.toChar()) output("\u001b[?6c".toByteArray())
            's' -> saveCursor()
            'u' -> restoreCursor()
            else -> {}
        }
    }

    private fun setMode(set: Boolean) {
        if (csiPrivate == '?') {
            for (p in csiParams) when (p) {
                1 -> applicationCursorKeys = set
                6 -> { originMode = set; setCursorPosition(0, 0) }
                7 -> autoWrap = set
                25 -> cursorVisible = set
                47, 1047 -> switchAltScreen(set, saveCursorToo = false)
                1048 -> if (set) saveCursor() else restoreCursor()
                1049 -> switchAltScreen(set, saveCursorToo = true)
                2004 -> bracketedPaste = set
                else -> {}
            }
        }
        // Non-private modes (IRM etc.) are ignored.
    }

    private fun switchAltScreen(toAlt: Boolean, saveCursorToo: Boolean) {
        if (toAlt == isAltScreen) return
        if (toAlt) {
            if (saveCursorToo) saveCursor()
            isAltScreen = true
            screen = altBuffer
            altBuffer.init(curFg, curBg)
            setCursorPosition(0, 0)
        } else {
            isAltScreen = false
            screen = mainBuffer
            if (saveCursorToo) restoreCursor()
        }
        scrollTop = 0
        scrollBottom = rows - 1
    }

    private fun selectGraphicRendition() {
        if (csiParams.isEmpty()) csiParams.add(0)
        var i = 0
        while (i < csiParams.size) {
            when (val p = csiParams[i]) {
                0 -> { curFg = DEFAULT_FG; curBg = DEFAULT_BG; curFlags = 0 }
                1 -> curFlags = curFlags or TextStyle.BOLD
                2 -> curFlags = curFlags or TextStyle.DIM
                3 -> curFlags = curFlags or TextStyle.ITALIC
                4 -> curFlags = curFlags or TextStyle.UNDERLINE
                7 -> curFlags = curFlags or TextStyle.INVERSE
                9 -> curFlags = curFlags or TextStyle.STRIKETHROUGH
                22 -> curFlags = curFlags and (TextStyle.BOLD or TextStyle.DIM).inv()
                23 -> curFlags = curFlags and TextStyle.ITALIC.inv()
                24 -> curFlags = curFlags and TextStyle.UNDERLINE.inv()
                27 -> curFlags = curFlags and TextStyle.INVERSE.inv()
                29 -> curFlags = curFlags and TextStyle.STRIKETHROUGH.inv()
                in 30..37 -> curFg = PALETTE[p - 30]
                38 -> { i = parseExtendedColor(i) { curFg = it }; continue }
                39 -> curFg = DEFAULT_FG
                in 40..47 -> curBg = PALETTE[p - 40]
                48 -> { i = parseExtendedColor(i) { curBg = it }; continue }
                49 -> curBg = DEFAULT_BG
                in 90..97 -> curFg = PALETTE[p - 90 + 8]
                in 100..107 -> curBg = PALETTE[p - 100 + 8]
                else -> {}
            }
            i++
        }
    }

    /** Parses 38/48;5;n and 38/48;2;r;g;b. Returns the next index to process. */
    private fun parseExtendedColor(index: Int, apply: (Int) -> Unit): Int {
        val mode = csiParams.getOrNull(index + 1)
        return when (mode) {
            5 -> {
                val n = csiParams.getOrNull(index + 2) ?: 0
                if (n in 0..255) apply(PALETTE[n])
                index + 3
            }
            2 -> {
                val r = (csiParams.getOrNull(index + 2) ?: 0).coerceIn(0, 255)
                val g = (csiParams.getOrNull(index + 3) ?: 0).coerceIn(0, 255)
                val b = (csiParams.getOrNull(index + 4) ?: 0).coerceIn(0, 255)
                apply(0xFF000000.toInt() or (r shl 16) or (g shl 8) or b)
                index + 5
            }
            else -> index + 2
        }
    }

    private fun handleOsc(cp: Int) {
        if (oscEscPending) {
            oscEscPending = false
            if (cp == '\\'.code) { finishOsc(); return }
            // Stray ESC inside OSC: terminate the sequence and reprocess.
            finishOsc()
            processCodePoint(27)
            processCodePoint(cp)
            return
        }
        when (cp) {
            7 -> finishOsc()
            27 -> oscEscPending = true
            else -> if (oscBuffer.length < 8192) oscBuffer.appendCodePoint(cp)
        }
    }

    private fun finishOsc() {
        state = State.NORMAL
        val s = oscBuffer.toString()
        val sep = s.indexOf(';')
        if (sep > 0) {
            val kind = s.substring(0, sep).toIntOrNull()
            if (kind == 0 || kind == 2) title = s.substring(sep + 1)
        }
    }

    // ---- Cursor & editing operations ----

    private fun topMargin() = if (originMode) scrollTop else 0
    private fun bottomMargin() = if (originMode) scrollBottom else rows - 1

    private fun setCursorPosition(x: Int, y: Int) {
        val minY = topMargin()
        val maxY = bottomMargin()
        cursorX = x.coerceIn(0, cols - 1)
        cursorY = (y + minY).coerceIn(minY, maxY)
        wrapPending = false
    }

    private fun lineFeed() {
        wrapPending = false
        if (cursorY == scrollBottom) {
            screen.scrollUp(scrollTop, scrollBottom, curFg, curBg, keepHistory = !isAltScreen)
        } else if (cursorY < rows - 1) {
            cursorY++
        }
    }

    private fun reverseLineFeed() {
        wrapPending = false
        if (cursorY == scrollTop) {
            screen.scrollDown(scrollTop, scrollBottom, curFg, curBg)
        } else if (cursorY > 0) {
            cursorY--
        }
    }

    private fun saveCursor() {
        val sc = if (isAltScreen) savedCursorAlt else savedCursorMain
        sc.x = cursorX; sc.y = cursorY; sc.fg = curFg; sc.bg = curBg; sc.flags = curFlags
    }

    private fun restoreCursor() {
        val sc = if (isAltScreen) savedCursorAlt else savedCursorMain
        cursorX = sc.x.coerceIn(0, cols - 1)
        cursorY = sc.y.coerceIn(0, rows - 1)
        curFg = sc.fg; curBg = sc.bg; curFlags = sc.flags
        wrapPending = false
    }

    private fun eraseDisplay(mode: Int) {
        when (mode) {
            0 -> {
                eraseLine(0)
                for (y in cursorY + 1 until rows) screen.row(y).clear(0, cols, curFg, curBg)
            }
            1 -> {
                eraseLine(1)
                for (y in 0 until cursorY) screen.row(y).clear(0, cols, curFg, curBg)
            }
            2 -> for (y in 0 until rows) screen.row(y).clear(0, cols, curFg, curBg)
            3 -> {
                for (y in 0 until rows) screen.row(y).clear(0, cols, curFg, curBg)
                screen.clearScrollback()
            }
        }
    }

    private fun eraseLine(mode: Int) {
        val row = screen.row(cursorY)
        when (mode) {
            0 -> row.clear(cursorX, cols, curFg, curBg)
            1 -> row.clear(0, minOf(cursorX + 1, cols), curFg, curBg)
            2 -> row.clear(0, cols, curFg, curBg)
        }
        wrapPending = false
    }

    private fun insertLines(n: Int) {
        if (cursorY < scrollTop || cursorY > scrollBottom) return
        repeat(minOf(n, scrollBottom - cursorY + 1)) {
            screen.scrollDown(cursorY, scrollBottom, curFg, curBg)
        }
        cursorX = 0
    }

    private fun deleteLines(n: Int) {
        if (cursorY < scrollTop || cursorY > scrollBottom) return
        repeat(minOf(n, scrollBottom - cursorY + 1)) {
            screen.scrollUp(cursorY, scrollBottom, curFg, curBg, keepHistory = false)
        }
        cursorX = 0
    }

    private fun deleteChars(n: Int) {
        val row = screen.row(cursorY)
        val count = minOf(n, cols - cursorX)
        val remaining = cols - cursorX - count
        System.arraycopy(row.text, cursorX + count, row.text, cursorX, remaining)
        System.arraycopy(row.fg, cursorX + count, row.fg, cursorX, remaining)
        System.arraycopy(row.bg, cursorX + count, row.bg, cursorX, remaining)
        System.arraycopy(row.flags, cursorX + count, row.flags, cursorX, remaining)
        row.clear(cols - count, cols, curFg, curBg)
    }

    private fun insertChars(n: Int) {
        val row = screen.row(cursorY)
        val count = minOf(n, cols - cursorX)
        val toMove = cols - cursorX - count
        System.arraycopy(row.text, cursorX, row.text, cursorX + count, toMove)
        System.arraycopy(row.fg, cursorX, row.fg, cursorX + count, toMove)
        System.arraycopy(row.bg, cursorX, row.bg, cursorX + count, toMove)
        System.arraycopy(row.flags, cursorX, row.flags, cursorX + count, toMove)
        row.clear(cursorX, cursorX + count, curFg, curBg)
    }

    private fun eraseChars(n: Int) {
        screen.row(cursorY).clear(cursorX, minOf(cursorX + n, cols), curFg, curBg)
    }

    private fun emitCodePoint(cp: Int) {
        var ch: Char
        if (cp > 0xFFFF) {
            ch = '�' // no non-BMP rendering in the single-char grid
        } else {
            ch = cp.toChar()
            // Combining marks (e.g. typed Vietnamese diacritics in NFD form):
            // merge with the previous cell when the result is one precomposed char.
            if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) {
                val px = if (cursorX > 0) cursorX - 1 else 0
                val row = screen.row(cursorY)
                val combined = Normalizer.normalize(String(charArrayOf(row.text[px], ch)), Normalizer.Form.NFC)
                if (combined.length == 1) row.text[px] = combined[0]
                return
            }
        }
        if (wrapPending && autoWrap) {
            cursorX = 0
            lineFeed()
        }
        wrapPending = false
        screen.row(cursorY).set(cursorX, ch, curFg, curBg, curFlags)
        if (cursorX < cols - 1) {
            cursorX++
        } else if (autoWrap) {
            wrapPending = true
        }
    }

    fun reset() {
        curFg = DEFAULT_FG
        curBg = DEFAULT_BG
        curFlags = 0
        autoWrap = true
        originMode = false
        applicationCursorKeys = false
        bracketedPaste = false
        cursorVisible = true
        scrollTop = 0
        scrollBottom = rows - 1
        cursorX = 0
        cursorY = 0
        wrapPending = false
        state = State.NORMAL
        utfPending = 0
        isAltScreen = false
        screen = mainBuffer
        mainBuffer.init(DEFAULT_FG, DEFAULT_BG)
        altBuffer.init(DEFAULT_FG, DEFAULT_BG)
        changeCount++
    }

    fun resize(newRows: Int, newCols: Int) {
        if (newRows == rows && newCols == cols) return
        if (newRows < 2 || newCols < 2) return
        val shiftMain = mainBuffer.resize(newRows, newCols, cursorY, DEFAULT_FG, DEFAULT_BG)
        altBuffer.resize(newRows, newCols, cursorY, DEFAULT_FG, DEFAULT_BG)
        rows = newRows
        cols = newCols
        scrollTop = 0
        scrollBottom = rows - 1
        if (!isAltScreen) cursorY -= shiftMain
        cursorX = cursorX.coerceIn(0, cols - 1)
        cursorY = cursorY.coerceIn(0, rows - 1)
        wrapPending = false
        changeCount++
    }

    /** Appends a message from the app itself (not the shell), e.g. exit notices. */
    fun appendLocalMessage(msg: String) {
        append(msg.toByteArray(), msg.toByteArray().size)
    }
}
