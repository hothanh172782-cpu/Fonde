package com.fonde.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Renders a [TerminalEmulator] screen and translates touch/key input into
 * terminal byte sequences.
 */
class TerminalView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var session: TerminalSession? = null
        set(value) {
            field = value
            scrollOffset = 0
            updateGrid()
            invalidate()
        }

    /** Sticky modifiers toggled from the extra-keys row. */
    var ctrlPending = false
    var altPending = false

    var onModifiersConsumed: (() -> Unit)? = null

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
    }
    private val bgPaint = Paint()

    private var fontSizePx = spToPx(14f)
    private var charWidth = 1f
    private var charHeight = 1
    private var charAscent = 0

    /** How many rows the user has scrolled up into history (0 = live bottom). */
    private var scrollOffset = 0
    private var scrollRemainder = 0f

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        updateFontMetrics()
    }

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)

    private fun updateFontMetrics() {
        textPaint.textSize = fontSizePx
        charWidth = textPaint.measureText("W")
        val fm = textPaint.fontMetricsInt
        charHeight = fm.descent - fm.ascent
        charAscent = -fm.ascent
    }

    fun increaseFontSize(scale: Float) {
        fontSizePx = (fontSizePx * scale).coerceIn(spToPx(7f), spToPx(36f))
        updateFontMetrics()
        updateGrid()
        invalidate()
    }

    private fun updateGrid() {
        if (width == 0 || height == 0) return
        val cols = max(4, (width / charWidth).toInt())
        val rows = max(4, height / charHeight)
        session?.resize(rows, cols)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGrid()
    }

    override fun onDraw(canvas: Canvas) {
        val session = session ?: return
        val emulator = session.emulator
        synchronized(emulator) {
            canvas.drawColor(TerminalEmulator.DEFAULT_BG)
            val rows = emulator.rows
            val cols = emulator.cols
            scrollOffset = scrollOffset.coerceIn(0, emulator.scrollbackSize)

            for (displayRow in 0 until rows) {
                val row = emulator.getDisplayRow(displayRow, scrollOffset)
                val yTop = displayRow * charHeight
                val baseline = (yTop + charAscent).toFloat()
                var x = 0
                while (x < cols && x < row.cols) {
                    // Batch adjacent cells with identical style into one draw call.
                    val fg = row.fg[x]
                    val bg = row.bg[x]
                    val fl = row.flags[x]
                    var end = x + 1
                    while (end < cols && end < row.cols &&
                        row.fg[end] == fg && row.bg[end] == bg && row.flags[end] == fl
                    ) end++

                    var drawFg = fg
                    var drawBg = bg
                    if (fl and TextStyle.INVERSE != 0) {
                        drawFg = bg; drawBg = fg
                    }
                    if (fl and TextStyle.DIM != 0) {
                        drawFg = (drawFg and 0x00FFFFFF) or 0x99000000.toInt()
                    }
                    if (drawBg != TerminalEmulator.DEFAULT_BG) {
                        bgPaint.color = drawBg
                        canvas.drawRect(
                            x * charWidth, yTop.toFloat(),
                            end * charWidth, (yTop + charHeight).toFloat(), bgPaint,
                        )
                    }
                    textPaint.color = drawFg
                    textPaint.isFakeBoldText = fl and TextStyle.BOLD != 0
                    textPaint.textSkewX = if (fl and TextStyle.ITALIC != 0) -0.25f else 0f
                    textPaint.isUnderlineText = fl and TextStyle.UNDERLINE != 0
                    textPaint.isStrikeThruText = fl and TextStyle.STRIKETHROUGH != 0
                    canvas.drawText(row.text, x, end - x, x * charWidth, baseline, textPaint)
                    x = end
                }
            }

            // Cursor (only when viewing the live screen).
            if (emulator.cursorVisible && scrollOffset == 0 && isFocused) {
                val cx = emulator.cursorX
                val cy = emulator.cursorY
                if (cy in 0 until rows) {
                    bgPaint.color = 0xFFAAAAAA.toInt()
                    canvas.drawRect(
                        cx * charWidth, (cy * charHeight).toFloat(),
                        (cx + 1) * charWidth, ((cy + 1) * charHeight).toFloat(), bgPaint,
                    )
                    val row = emulator.screen.row(cy)
                    if (cx < row.cols) {
                        textPaint.color = TerminalEmulator.DEFAULT_BG
                        textPaint.isFakeBoldText = false
                        textPaint.textSkewX = 0f
                        textPaint.isUnderlineText = false
                        textPaint.isStrikeThruText = false
                        canvas.drawText(row.text, cx, 1, cx * charWidth, (cy * charHeight + charAscent).toFloat(), textPaint)
                    }
                }
            }
        }
    }

    // ---- Touch handling: scroll, pinch-zoom, tap-for-keyboard ----

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            requestFocus()
            showSoftKeyboard()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollRemainder += dy
            val lines = (scrollRemainder / charHeight).toInt()
            if (lines != 0) {
                scrollRemainder -= lines * charHeight
                val emulator = session?.emulator ?: return true
                val maxOffset = synchronized(emulator) { emulator.scrollbackSize }
                scrollOffset = (scrollOffset - lines).coerceIn(0, maxOffset)
                invalidate()
            }
            return true
        }
    })

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (abs(detector.scaleFactor - 1f) > 0.01f) {
                increaseFontSize(detector.scaleFactor)
            }
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) gestureDetector.onTouchEvent(event)
        return true
    }

    fun showSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(this, 0)
    }

    fun toggleSoftKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.toggleSoftInput(0, 0)
    }

    // ---- Key input ----

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        // TYPE_NULL asks soft keyboards for raw key events where possible;
        // commitText() below covers IMEs that compose text instead.
        outAttrs.inputType = EditorInfo.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
                sendTextToTerminal(text.toString())
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(max(beforeLength, 1)) { sendRawBytes(byteArrayOf(0x7F)) }
                return true
            }
        }
    }

    fun sendTextToTerminal(text: String) {
        for (ch in text) {
            sendCodePoint(ch.code)
        }
    }

    private fun sendCodePoint(cp: Int) {
        var codePoint = cp
        if (ctrlPending) {
            codePoint = when {
                codePoint in 'a'.code..'z'.code -> codePoint - 'a'.code + 1
                codePoint in 'A'.code..'Z'.code -> codePoint - 'A'.code + 1
                codePoint == '@'.code || codePoint == ' '.code -> 0
                codePoint == '['.code -> 27
                codePoint == '\\'.code -> 28
                codePoint == ']'.code -> 29
                codePoint == '^'.code -> 30
                codePoint == '_'.code || codePoint == '?'.code -> 31
                else -> codePoint
            }
        }
        val bytes = if (altPending) {
            byteArrayOf(0x1B) + String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
        } else {
            String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8)
        }
        clearStickyModifiers()
        sendRawBytes(bytes)
    }

    private fun clearStickyModifiers() {
        if (ctrlPending || altPending) {
            ctrlPending = false
            altPending = false
            onModifiersConsumed?.invoke()
        }
    }

    fun sendRawBytes(bytes: ByteArray) {
        scrollOffset = 0
        session?.write(bytes)
        invalidate()
    }

    fun sendEscapeSequence(suffix: String) {
        clearStickyModifiers()
        sendRawBytes(("\u001b" + suffix).toByteArray(Charsets.UTF_8))
    }

    /** Sends an arrow/navigation key, honoring application cursor key mode. */
    fun sendCursorKey(ch: Char) {
        val app = session?.emulator?.let { synchronized(it) { it.applicationCursorKeys } } ?: false
        clearStickyModifiers()
        sendRawBytes((if (app) "\u001bO$ch" else "\u001b[$ch").toByteArray(Charsets.UTF_8))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val session = session ?: return super.onKeyDown(keyCode, event)
        when (keyCode) {
            KeyEvent.KEYCODE_ENTER -> { clearStickyModifiers(); sendRawBytes(byteArrayOf('\r'.code.toByte())); return true }
            KeyEvent.KEYCODE_DEL -> { clearStickyModifiers(); sendRawBytes(byteArrayOf(0x7F)); return true }
            KeyEvent.KEYCODE_FORWARD_DEL -> { sendEscapeSequence("[3~"); return true }
            KeyEvent.KEYCODE_TAB -> { clearStickyModifiers(); sendRawBytes(byteArrayOf('\t'.code.toByte())); return true }
            KeyEvent.KEYCODE_ESCAPE -> { clearStickyModifiers(); sendRawBytes(byteArrayOf(0x1B)); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { sendCursorKey('A'); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { sendCursorKey('B'); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { sendCursorKey('C'); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { sendCursorKey('D'); return true }
            KeyEvent.KEYCODE_MOVE_HOME -> { sendEscapeSequence("[H"); return true }
            KeyEvent.KEYCODE_MOVE_END -> { sendEscapeSequence("[F"); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { sendEscapeSequence("[5~"); return true }
            KeyEvent.KEYCODE_PAGE_DOWN -> { sendEscapeSequence("[6~"); return true }
        }
        // Strip Ctrl/Alt so getUnicodeChar still yields the base character,
        // then apply them as terminal modifiers ourselves.
        val effectiveMeta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
        val unicode = event.getUnicodeChar(effectiveMeta)
        if (unicode != 0 && unicode and KeyCharacterMap.COMBINING_ACCENT == 0) {
            if (event.isCtrlPressed) ctrlPending = true
            if (event.isAltPressed) altPending = true
            sendCodePoint(unicode)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
