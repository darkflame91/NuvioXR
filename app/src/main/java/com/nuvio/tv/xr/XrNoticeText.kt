package com.nuvio.tv.xr

/**
 * Cuts the NuvioXR notice file (`xr-licenses/NOTICE-NUVIOXR.md`, packed into the xr assets) into headings and blocks of
 * text for [XrLicences]. A D-pad scrolls from one focusable item to the next, so no block may be taller than the list.
 *
 * Only the little Markdown the file uses: `#` headings, paragraphs, `- ` lines and HTML comments (not shown).
 */
internal object XrNoticeText {
    /** [level] 0 is a block of text, else the heading level. */
    data class Block(val level: Int, val text: String)

    /** Estimated lines of one text block, at [LINE_CHARS] characters a line. */
    const val MAX_LINES = 16
    const val LINE_CHARS = 70

    fun blocks(markdown: String): List<Block> {
        val blocks = mutableListOf<Block>()
        val pending = StringBuilder()
        var lines = 0
        val item = StringBuilder()

        fun flush() {
            if (pending.isNotEmpty()) blocks.add(Block(0, pending.toString()))
            pending.clear()
            lines = 0
        }

        var afterBlank = false
        fun endItem() {
            var rest = item.toString()
            item.clear()
            while (rest.isNotEmpty()) {
                var part = rest
                if (lineCount(part) > MAX_LINES) {
                    val limit = (MAX_LINES - 1) * LINE_CHARS
                    val space = rest.lastIndexOf(' ', limit)
                    part = rest.substring(0, if (space > 0) space else limit)
                }
                rest = rest.substring(part.length).trimStart()
                // List lines stay together; anything else is set off by an empty line.
                val gap = pending.isNotEmpty() && (afterBlank || !part.startsWith("- "))
                val added = lineCount(part) + if (gap) 1 else 0
                if (lines + added > MAX_LINES) flush()
                if (pending.isNotEmpty()) pending.append(if (gap) "\n\n" else "\n")
                pending.append(part)
                lines += if (lines == 0) lineCount(part) else added
                afterBlank = false
            }
        }

        for (raw in markdown.replace(Regex("(?s)<!--.*?-->"), "").lines()) {
            val line = raw.trim()
            val level = line.takeWhile { it == '#' }.length
            when {
                line.isEmpty() -> {
                    endItem()
                    afterBlank = true
                }
                level > 0 -> {
                    endItem()
                    flush()
                    blocks.add(Block(level, line.drop(level).trim()))
                }
                else -> {
                    if (line.startsWith("- ")) endItem()
                    if (item.isNotEmpty()) item.append(' ')
                    item.append(line)
                }
            }
        }
        endItem()
        flush()
        return blocks
    }

    /** The first web address in [text], without the punctuation that may follow it. */
    fun firstUrl(text: String): String? =
        Regex("https?://[^\\s)]+").find(text)?.value?.trimEnd('.', ',', ';', ':')

    fun lineCount(text: String): Int = (text.length + LINE_CHARS - 1) / LINE_CHARS
}
