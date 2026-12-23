package com.deep.dive.screen

import java.util.Collections
import java.util.IdentityHashMap

data class CompressedScreen(
    val text: String,
    val elements: Map<Int, UiNode>,
    /** index -> label shown in that element's line (after truncation). */
    val labels: Map<Int, String>,
    val packageName: String?,
    /** index -> normalized label without truncation; the risk gate classifies these. */
    val fullLabels: Map<Int, String>,
    val displayWidth: Int,
    val displayHeight: Int,
    /** px per dp of the display (ScreenSnapshot.density). */
    val density: Float = ScreenSnapshot.DEFAULT_DENSITY,
    /** A shown vertical list can still scroll down: there is content the model has not seen. */
    val listContinues: Boolean = false,
    /** This observation was redacted after capture failed. Screen actions need a fresh visible observation. */
    val captureBlocked: Boolean = false,
    /** Computed on the unmarked frame. Null for text-only observations. */
    val visualHash: Long? = null,
    /** The same frame, coarsely, to compare one spot of it; null when it was not kept. */
    val picture: PictureTiles? = null,
    val loading: Boolean = false,
) {
    val coordinates = ScreenCoordinates(displayWidth, displayHeight)
    /** Where to touch element [index]: the centre of its bounds clipped to the display. */
    fun tapPoint(index: Int): Pair<Int, Int> {
        val n = elements.getValue(index)
        val b = (n.uncovered ?: n.bounds).clippedTo(displayWidth, displayHeight)
        return b.centerX to b.centerY
    }
}

object TreeCompressor {
    private const val MAX_LABEL = 80
    private const val DEFAULT_MAX_ELEMENTS = 300
    /** Minimum area overlap (%) for a visible actionable descendant to supersede an empty clickable wrapper. */
    private const val WRAPPER_OVERLAP_PCT = 85L
    /** In the header when a list goes on below what is shown. */
    const val LIST_CONTINUES = "list continues below (more-below): scroll to see the rest"

    private class Entry(val node: UiNode, val fullLabel: String) {
        val label = truncate(fullLabel)
    }

    fun compress(s: ScreenSnapshot, maxElements: Int = DEFAULT_MAX_ELEMENTS): CompressedScreen {
        if (maxElements == DEFAULT_MAX_ELEMENTS) {
            s.cachedCompressed?.let { return it }
        }
        val result = compressUncached(s, maxElements)
        if (maxElements == DEFAULT_MAX_ELEMENTS) {
            s.cachedCompressed = result
        }
        return result
    }

    private fun compressUncached(s: ScreenSnapshot, maxElements: Int): CompressedScreen {
        val entries = ArrayList<Entry>()
        val absorbed: MutableSet<UiNode> = Collections.newSetFromMap(IdentityHashMap())
        val actionableDescMemo = IdentityHashMap<UiNode, Boolean>()
        for (root in s.roots) collect(root, s, entries, absorbed, actionableDescMemo)

        // Keep a focused editor addressable even on very large pages (use firstOrNull if multiple windows report focus).
        var focusedIndex = -1
        for (idx in entries.indices) {
            val node = entries[idx].node
            if (node.editable && node.focused) {
                focusedIndex = idx
                break
            }
        }
        val shown = if (focusedIndex >= maxElements && maxElements > 0) {
            entries.take(maxElements - 1) + entries[focusedIndex]
        } else entries.take(maxElements)
        val elements = LinkedHashMap<Int, UiNode>(shown.size * 2)
        val labels = LinkedHashMap<Int, String>(shown.size * 2)
        val fullLabels = LinkedHashMap<Int, String>(shown.size * 2)
        val sb = StringBuilder(64 + shown.size * 48)
        val coordinates = ScreenCoordinates(s.displayWidth, s.displayHeight)
        sb.append("app: ").append(s.packageName).append(" | screen 0..1000 x 0..1000")
        if (s.loading) sb.append(" | still loading")
        if (s.truncated) sb.append(" | partial tree")
        if (s.keyboardVisible) sb.append(" | keyboard open")
        val continues = shown.any { it.node.scrollable && it.node.moreAfter && !it.node.horizontal }
        if (continues) sb.append(" | $LIST_CONTINUES")
        shown.forEachIndexed { idx, e ->
            val i = idx + 1
            elements[i] = e.node
            labels[i] = e.label
            fullLabels[i] = e.fullLabel
            sb.append('\n')
            appendLine(sb, i, e, s, coordinates)
        }
        val omitted = entries.size - shown.size
        if (omitted > 0) sb.append("\n... (").append(omitted).append(" more elements omitted)")
        return CompressedScreen(
            sb.toString(), elements, labels, s.packageName, fullLabels, s.displayWidth, s.displayHeight, s.density,
            continues, loading = s.loading,
        )
    }

    /** [compress] without the status and navigation bar, unless the shade is open or there is no app to list. */
    fun compressApps(s: ScreenSnapshot): CompressedScreen {
        if (s.activeIsSystem || s.systemWindowIds.isEmpty() || s.appRoots.isEmpty()) return compress(s)
        s.cachedCompressedApps?.let { return it }
        val result = compressUncached(s.copy(roots = s.appRoots), DEFAULT_MAX_ELEMENTS)
        s.cachedCompressedApps = result
        return result
    }

    private fun appendSimpleClass(sb: StringBuilder, className: String?) {
        if (className.isNullOrEmpty()) {
            sb.append("View")
            return
        }
        val start = className.lastIndexOf('.') + 1
        if (start >= className.length) {
            sb.append("View")
        } else {
            sb.append(className, start, className.length)
        }
    }

    private fun appendLine(sb: StringBuilder, i: Int, e: Entry, s: ScreenSnapshot, coordinates: ScreenCoordinates) {
        val n = e.node
        sb.append('[').append(i).append("] ")
        appendSimpleClass(sb, n.className)
        sb.append(" \"").append(e.label).append('"')
        if (n.clickable) sb.append(" clickable")
        if (n.editable) sb.append(" editable")
        if (n.scrollable) {
            sb.append(" scrollable")
            if (n.moreBefore) sb.append(if (n.horizontal) " more-left" else " more-above")
            if (n.moreAfter) sb.append(if (n.horizontal) " more-right" else " more-below")
        }
        if (n.checkable) sb.append(if (n.checked) " checked" else " unchecked")
        if (!n.enabled) sb.append(" disabled")
        if (n.focused) sb.append(" focused")
        if (n.selected) sb.append(" selected")
        if (n.password) sb.append(" password")
        val c = (n.uncovered ?: n.bounds).clippedTo(s.displayWidth, s.displayHeight)
        if (n.enabled && isSeekControl(n)) {
            if (c.right - c.left >= c.bottom - c.top) {
                sb.append(" x=").append(coordinates.modelX(c.left)).append("..").append(coordinates.modelX(c.right))
            } else {
                sb.append(" y=").append(coordinates.modelY(c.top)).append("..").append(coordinates.modelY(c.bottom))
            }
        }
        sb.append(" (").append(coordinates.modelX(c.centerX)).append(',').append(coordinates.modelY(c.centerY)).append(')')
    }



    private fun ownText(n: UiNode): String? =
        n.text?.takeIf { it.isNotBlank() } ?: n.contentDescription?.takeIf { it.isNotBlank() }

    /** On screen = not under a window above, bounds non-empty and intersecting (0,0,displayWidth,displayHeight). */
    private fun visible(n: UiNode, s: ScreenSnapshot): Boolean {
        if (!n.visibleToUser || n.covered) return false
        val b = n.bounds
        if (b.isEmpty) return false
        return b.left < s.displayWidth && b.right > 0 && b.top < s.displayHeight && b.bottom > 0
    }

    private fun collect(
        n: UiNode,
        s: ScreenSnapshot,
        out: MutableList<Entry>,
        absorbed: MutableSet<UiNode>,
        actionableDescMemo: IdentityHashMap<UiNode, Boolean>,
    ) {
        if (visible(n, s) && n !in absorbed) {
            val own = ownText(n)
            if (n.isActionable) {
                var label = own ?: n.hint?.takeIf { it.isNotBlank() }
                if (label == null) {
                    if (n.scrollable) {
                        // Never absorb descendant text into an unlabeled ScrollView/RecyclerView container.
                        out.add(Entry(n, ""))
                    } else {
                        val parts = ArrayList<String>()
                        for (c in n.children) gather(c, s, parts, absorbed)
                        val normalized = normalize(parts.joinToString(" "))
                        // Skip empty clickable/longClickable wrapper containers that are superseded by an overlapping
                        // visible actionable descendant, while preserving leaf unlabeled icon buttons and clickable cards.
                        val redundantWrapper = normalized.isEmpty() && !n.editable && !n.checkable &&
                            n.children.isNotEmpty() && hasOverlappingActionableDescendant(n, s)
                        if (!redundantWrapper) {
                            out.add(Entry(n, normalized))
                        }
                    }
                } else {
                    val normalized = normalize(label)
                    val entry = Entry(n, normalized)
                    // Deduplicate non-actionable child labels only inside leaf actionable controls (e.g. Button "Home"
                    // or composite "Home, Tab 1 of 4" + child TextView "Home"). Never absorb inside scrollable
                    // containers or clickable cards/dialogs that contain nested actionable buttons, so dialog risk
                    // context stays intact for ToolExecutor.classify().
                    if (!n.scrollable && normalized.isNotEmpty() && !hasActionableDescendant(n, actionableDescMemo)) {
                        val visibleParent = if (normalized.length > MAX_LABEL) entry.label.removeSuffix("...") else normalized
                        for (c in n.children) absorbDuplicateText(c, s, normalized, visibleParent, absorbed)
                    }
                    out.add(entry)
                }
            } else if (own != null) {
                out.add(Entry(n, normalize(own)))
            }
        }
        for (c in n.children) collect(c, s, out, absorbed, actionableDescMemo)
    }

    private fun hasActionableDescendant(n: UiNode, memo: IdentityHashMap<UiNode, Boolean>): Boolean {
        memo[n]?.let { return it }
        var found = false
        for (c in n.children) {
            if (c.isActionable || hasActionableDescendant(c, memo)) {
                found = true
                break
            }
        }
        memo[n] = found
        return found
    }

    private fun hasOverlappingActionableDescendant(wrapper: UiNode, s: ScreenSnapshot): Boolean {
        val wb = (wrapper.uncovered ?: wrapper.bounds).clippedTo(s.displayWidth, s.displayHeight)
        val wArea = (wb.right - wb.left).toLong() * (wb.bottom - wb.top).toLong()
        if (wArea <= 0L) return false
        fun search(node: UiNode): Boolean {
            for (c in node.children) {
                if (c.isActionable && visible(c, s)) {
                    val cb = (c.uncovered ?: c.bounds).clippedTo(s.displayWidth, s.displayHeight)
                    val iw = (minOf(wb.right, cb.right) - maxOf(wb.left, cb.left)).coerceAtLeast(0).toLong()
                    val ih = (minOf(wb.bottom, cb.bottom) - maxOf(wb.top, cb.top)).coerceAtLeast(0).toLong()
                    if (iw * ih * 100L >= wArea * WRAPPER_OVERLAP_PCT) return true
                }
                if (search(c)) return true
            }
            return false
        }
        return search(wrapper)
    }

    /** Marks non-actionable descendants whose normalized text repeats (or is contained at a boundary in) their actionable parent's label. */
    private fun absorbDuplicateText(
        n: UiNode,
        s: ScreenSnapshot,
        fullParentLabel: String,
        visibleParentLabel: String,
        absorbed: MutableSet<UiNode>,
    ) {
        if (n.isActionable) return
        if (visible(n, s)) {
            ownText(n)?.let {
                val child = normalize(it)
                if (child == fullParentLabel || containsAtBoundary(visibleParentLabel, child)) {
                    absorbed.add(n)
                }
            }
        }
        for (c in n.children) absorbDuplicateText(c, s, fullParentLabel, visibleParentLabel, absorbed)
    }

    private fun containsAtBoundary(parent: String, child: String): Boolean {
        if (child.length < 2 || child.length > parent.length) return false
        var pos = parent.indexOf(child)
        while (pos >= 0) {
            val end = pos + child.length
            val leftOk = pos == 0 || !parent[pos - 1].isLetterOrDigit()
            val rightOk = end == parent.length || !parent[end].isLetterOrDigit()
            if (leftOk && rightOk) return true
            pos = parent.indexOf(child, pos + 1)
        }
        return false
    }

    /** Collects text of non-actionable descendants (not crossing actionable ones) and marks them absorbed. */
    private fun gather(
        n: UiNode,
        s: ScreenSnapshot,
        parts: MutableList<String>,
        absorbed: MutableSet<UiNode>,
    ) {
        if (n.isActionable) return
        if (visible(n, s)) {
            ownText(n)?.let {
                parts.add(it)
                absorbed.add(n)
            }
        }
        for (c in n.children) gather(c, s, parts, absorbed)
    }

    /**
     * A hash of what the screen shows, for deciding whether it changed: app windows only (not the status bar's
     * clock or speed meter), no coordinates (a marker or sheet that moves a few px is not a new screen), digits in
     * short labels as 0 ("0:12", "1.2 KB/s", "350 m" tick on their own), and nothing inside a map, video or other
     * surface view. Equal hashes = the same screen to act on, not byte-equal model text.
     */
    fun stabilityHash(s: ScreenSnapshot): Int {
        var h = 17
        h = 31 * h + s.displayWidth
        h = 31 * h + s.displayHeight
        h = 31 * h + (s.packageName?.hashCode() ?: 0)
        h = 31 * h + if (s.keyboardVisible) 1 else 0
        val roots = if (s.activeIsSystem) s.roots else s.appRoots
        for (root in roots) h = hashNode(root, s, h)
        return h
    }

    private fun hashNode(n: UiNode, s: ScreenSnapshot, seed: Int): Int {
        if (!visible(n, s) && n.children.isEmpty()) return seed
        var h = seed
        if (visible(n, s)) {
            val own = ownText(n) ?: n.hint
            if (own != null || n.isActionable) {
                h = 31 * h + simpleClassHash(n.className)
                h = 31 * h + (own?.let { if (n.editable) normalize(it).hashCode() else stableLabelHash(it) } ?: 0)
                var flags = 0
                if (n.clickable) flags = flags or 1
                if (n.editable) flags = flags or 2
                if (n.scrollable) flags = flags or 4
                if (n.checked) flags = flags or 8
                if (!n.enabled) flags = flags or 16
                if (n.focused) flags = flags or 32
                if (n.selected) flags = flags or 64
                if (n.moreAfter) flags = flags or 128
                if (n.moreBefore) flags = flags or 256
                h = 31 * h + flags
            }
        }
        if (isSurface(n.className)) return h
        for (c in n.children) h = hashNode(c, s, h)
        return h
    }

    private fun simpleClassHash(className: String?): Int {
        if (className == null) return 0
        val start = className.lastIndexOf('.') + 1
        var h = 0
        for (i in start until className.length) h = 31 * h + className[i].code
        return h
    }

    /** Short labels change on their own when they hold a clock, a counter or a speed; their digits do not count. */
    private fun stableLabelHash(raw: String): Int {
        val t = normalize(raw)
        if (t.length > VOLATILE_LABEL) return t.hashCode()
        var h = 0
        for (i in t.indices) {
            val c = t[i]
            h = 31 * h + (if (c in '0'..'9') '0' else c).code
        }
        return h
    }

    private const val VOLATILE_LABEL = 16

    /** A seek bar or slider whose track can be dragged horizontally or vertically. */
    fun isSeekControl(n: UiNode): Boolean {
        val c = n.className ?: return false
        val dot = c.lastIndexOf('.')
        val simple = if (dot >= 0) c.substring(dot + 1) else c
        return simple.endsWith("SeekBar") || simple.endsWith("Slider")
    }

    /** A view that draws continuously (a map, video or camera surface): what is inside it moves on its own. */
    fun isSurface(className: String?): Boolean {
        val c = className ?: return false
        val dot = c.lastIndexOf('.')
        val start = dot + 1
        return c.endsWith("SurfaceView") || c.endsWith("TextureView") || c.endsWith("VideoView") || c.endsWith("PlayerView") ||
            c.indexOf("MapView", startIndex = start) >= 0 || c.contains(".maps.")
    }

    /** Collapses whitespace, trims, and replaces '"' with '\'' without compiling a regex; zero-allocation on clean strings. */
    private fun normalize(raw: String): String {
        val len = raw.length
        if (len == 0) return raw
        var clean = true
        var prevSpace = true
        for (i in 0 until len) {
            val c = raw[i]
            if (c == '"') {
                clean = false
                break
            }
            if (c.isWhitespace()) {
                if (c != ' ' || prevSpace || i == len - 1) {
                    clean = false
                    break
                }
                prevSpace = true
            } else {
                prevSpace = false
            }
        }
        if (clean) return raw
        val sb = StringBuilder(len)
        var inSpace = true
        for (i in 0 until len) {
            val c = raw[i]
            if (c.isWhitespace()) {
                if (!inSpace) {
                    sb.append(' ')
                    inSpace = true
                }
            } else {
                sb.append(if (c == '"') '\'' else c)
                inSpace = false
            }
        }
        if (sb.isNotEmpty() && sb[sb.length - 1] == ' ') sb.setLength(sb.length - 1)
        return sb.toString()
    }

    /** Cuts to [MAX_LABEL] chars ending in "...", never splitting a surrogate pair. */
    private fun truncate(t: String): String {
        if (t.length <= MAX_LABEL) return t
        var cut = MAX_LABEL - 3
        if (t[cut - 1].isHighSurrogate()) cut--
        return t.take(cut) + "..."
    }
}
