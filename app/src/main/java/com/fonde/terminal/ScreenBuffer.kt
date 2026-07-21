package com.fonde.terminal

/** Style flag bits stored per cell. */
object TextStyle {
    const val BOLD = 1
    const val UNDERLINE = 2
    const val INVERSE = 4
    const val ITALIC = 8
    const val STRIKETHROUGH = 16
    const val DIM = 32
}

/** One row of terminal cells. */
class TermRow(cols: Int, fillFg: Int, fillBg: Int) {
    var text = CharArray(cols)
    var fg = IntArray(cols)
    var bg = IntArray(cols)
    var flags = IntArray(cols)

    init {
        clear(0, cols, fillFg, fillBg)
    }

    val cols: Int get() = text.size

    fun clear(start: Int, end: Int, clearFg: Int, clearBg: Int) {
        for (i in start until end) {
            text[i] = ' '
            fg[i] = clearFg
            bg[i] = clearBg
            flags[i] = 0
        }
    }

    fun set(col: Int, ch: Char, cellFg: Int, cellBg: Int, cellFlags: Int) {
        text[col] = ch
        fg[col] = cellFg
        bg[col] = cellBg
        flags[col] = cellFlags
    }

    /** Returns a copy resized to [newCols], padding with the given colors. */
    fun resized(newCols: Int, fillFg: Int, fillBg: Int): TermRow {
        val row = TermRow(newCols, fillFg, fillBg)
        val n = minOf(cols, newCols)
        System.arraycopy(text, 0, row.text, 0, n)
        System.arraycopy(fg, 0, row.fg, 0, n)
        System.arraycopy(bg, 0, row.bg, 0, n)
        System.arraycopy(flags, 0, row.flags, 0, n)
        return row
    }
}

/**
 * The visible screen grid plus scrollback history.
 */
class ScreenBuffer(
    var rows: Int,
    var cols: Int,
    private val maxScrollback: Int,
) {
    val lines = ArrayList<TermRow>(rows)
    val scrollback = ArrayDeque<TermRow>()

    fun init(fillFg: Int, fillBg: Int) {
        lines.clear()
        repeat(rows) { lines.add(TermRow(cols, fillFg, fillBg)) }
    }

    fun row(y: Int): TermRow = lines[y]

    /**
     * Scrolls region [top, bottom] (inclusive) up by one line. The removed top
     * line goes to scrollback when [keepHistory] is set and the region starts
     * at the actual top of the screen.
     */
    fun scrollUp(top: Int, bottom: Int, fillFg: Int, fillBg: Int, keepHistory: Boolean) {
        val removed = lines.removeAt(top)
        if (keepHistory && top == 0) {
            scrollback.addLast(removed)
            while (scrollback.size > maxScrollback) scrollback.removeFirst()
        }
        lines.add(bottom, TermRow(cols, fillFg, fillBg))
    }

    /** Scrolls region [top, bottom] (inclusive) down by one line. */
    fun scrollDown(top: Int, bottom: Int, fillFg: Int, fillBg: Int) {
        lines.removeAt(bottom)
        lines.add(top, TermRow(cols, fillFg, fillBg))
    }

    fun clearScrollback() {
        scrollback.clear()
    }

    /**
     * Resizes the grid. Returns how many rows the cursor should shift up
     * (rows pushed into scrollback when shrinking).
     */
    fun resize(newRows: Int, newCols: Int, cursorY: Int, fillFg: Int, fillBg: Int): Int {
        if (newCols != cols) {
            for (i in lines.indices) lines[i] = lines[i].resized(newCols, fillFg, fillBg)
            val sbCopy = scrollback.toList()
            scrollback.clear()
            for (r in sbCopy) scrollback.addLast(r.resized(newCols, fillFg, fillBg))
            cols = newCols
        }
        var cursorShift = 0
        if (newRows < rows) {
            // Prefer trimming blank lines below the cursor; push the rest to history.
            var toRemove = rows - newRows
            while (toRemove > 0 && lines.size - 1 > cursorY && isBlank(lines[lines.size - 1])) {
                lines.removeAt(lines.size - 1)
                toRemove--
            }
            while (toRemove > 0) {
                scrollback.addLast(lines.removeAt(0))
                while (scrollback.size > maxScrollback) scrollback.removeFirst()
                cursorShift++
                toRemove--
            }
        } else if (newRows > rows) {
            var toAdd = newRows - rows
            // Pull lines back out of scrollback first.
            while (toAdd > 0 && scrollback.isNotEmpty()) {
                lines.add(0, scrollback.removeLast())
                cursorShift--
                toAdd--
            }
            repeat(toAdd) { lines.add(TermRow(newCols, fillFg, fillBg)) }
        }
        rows = newRows
        return cursorShift
    }

    private fun isBlank(row: TermRow): Boolean {
        for (c in row.text) if (c != ' ') return false
        return true
    }
}
