package com.nuvio.tv.xr.pointer

/**
 * P6.8c: whether a click is beside the open menu (then it closes it, as BACK does) or on it. A menu has no outline the tap
 * layer could ask for, so it is worked out from what the menu shows. Pure (JVM-tested); used only for a click that hit
 * nothing clickable.
 */
internal object XrMenuArea {
    /** Around the menu's texts and buttons; also the largest gap between two parts of the same menu, one above the other. */
    const val MARGIN_DP = 24f
    /** Side by side the gap may be this many times larger: a label on the left, its buttons at the right end of the row. */
    private const val ROW_GAP_MARGINS = 7
    private const val STYLE_PANEL_WIDTH_DP = 760f
    internal const val STYLE_PANEL_HEIGHT_DP = 330
    private const val PAGE_SHARE = 0.9f
    private const val FULL_HEIGHT_SHARE = 0.97f
    private const val PANEL_MAX_WIDTH_SHARE = 0.95f

    /** Upstream's `SubtitleStyleSidePanel`: at the top, in the middle; its cards are too far apart to be grouped. */
    fun stylePanel(width: Float, density: Float): XrBounds {
        val half = STYLE_PANEL_WIDTH_DP * density / 2
        return XrBounds(width / 2 - half, 0f, width / 2 + half, STYLE_PANEL_HEIGHT_DP * density)
    }

    /** A side panel: full height, not full width. All of it is the menu, also where it is empty. */
    fun isSidePanel(b: XrBounds, width: Float, height: Float): Boolean =
        b.bottom - b.top >= height * FULL_HEIGHT_SHARE && b.right - b.left < width * PANEL_MAX_WIDTH_SHARE && !empty(b)

    /**
     * [parts]: the bounds of what the menu shows, in a window of [width] x [height]. Parts closer than [marginPx] (in one
     * row: [ROW_GAP_MARGINS] times that) belong together, and so does everything in the box around them. Parts that fill the
     * window (a page's own container) say nothing and are left out.
     */
    fun inside(parts: List<XrBounds>, x: Float, y: Float, width: Float, height: Float, marginPx: Float): Boolean {
        val groups = ArrayList<XrBounds>()
        for (part in parts) {
            if (empty(part) || part.right - part.left >= width * PAGE_SHARE && part.bottom - part.top >= height * PAGE_SHARE) continue
            var group = part
            while (true) {
                val near = groups.indexOfFirst { touches(it, group, marginPx) }
                if (near < 0) break
                group = around(groups.removeAt(near), group)
            }
            groups += group
        }
        return groups.any {
            XrBounds(it.left - marginPx, it.top - marginPx, it.right + marginPx, it.bottom + marginPx).contains(x, y)
        }
    }

    private fun empty(b: XrBounds) = b.right <= b.left || b.bottom <= b.top

    private fun touches(a: XrBounds, b: XrBounds, gap: Float): Boolean {
        val sameRow = a.top < b.bottom && b.top < a.bottom
        val across = if (sameRow) gap * ROW_GAP_MARGINS else gap
        return a.left - across <= b.right && b.left - across <= a.right && a.top - gap <= b.bottom && b.top - gap <= a.bottom
    }

    private fun around(a: XrBounds, b: XrBounds) =
        XrBounds(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom))
}
