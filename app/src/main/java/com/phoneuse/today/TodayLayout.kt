package com.phoneuse.today

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** These names are also the stable ids in the saved layout. */
enum class TodayKind { PARCELS, ALARM, NOTIFICATIONS, EVENTS, SPENDING }

val TodayTile.kind: TodayKind
    get() = when (this) {
        is TodayTile.Parcels -> TodayKind.PARCELS
        is TodayTile.Alarm -> TodayKind.ALARM
        is TodayTile.Notifications -> TodayKind.NOTIFICATIONS
        is TodayTile.Events -> TodayKind.EVENTS
        is TodayTile.Spending -> TodayKind.SPENDING
    }

enum class TodayCorner(val left: Boolean, val top: Boolean) {
    TOP_LEFT(true, true), TOP_RIGHT(false, true), BOTTOM_LEFT(true, false), BOTTOM_RIGHT(false, false)
}

/** A rectangle in grid cells. Row and column are zero-based. */
data class TodaySlot(val kind: TodayKind, val row: Int, val col: Int, val width: Int, val height: Int = 1) {
    internal fun fitsGrid() = width in TodayLayout.MIN_WIDTH..TodayLayout.COLUMNS && height in 1..TodayLayout.MAX_ROWS &&
        row in 0..(TodayLayout.MAX_ROWS - height) && col in 0..(TodayLayout.COLUMNS - width)

    internal fun overlaps(other: TodaySlot) =
        row < other.row + other.height && other.row < row + height && col < other.col + other.width && other.col < col + width

    /** Move the selected edges by whole cells, keeping the opposite corner fixed. */
    fun resized(corner: TodayCorner, deltaCols: Int, deltaRows: Int): TodaySlot {
        val dx = if (corner.left) deltaCols.coerceIn(-col, width - TodayLayout.MIN_WIDTH)
            else deltaCols.coerceIn(TodayLayout.MIN_WIDTH - width, TodayLayout.COLUMNS - col - width)
        val dy = if (corner.top) deltaRows.coerceIn(-row, height - 1)
            else deltaRows.coerceIn(1 - height, TodayLayout.MAX_ROWS - row - height)
        return copy(
            col = if (corner.left) col + dx else col,
            row = if (corner.top) row + dy else row,
            width = if (corner.left) width - dx else width + dx,
            height = if (corner.top) height - dy else height + dy,
        )
    }
}

data class TodayLayout(val slots: List<TodaySlot>) {
    init {
        require(slots.all { it.fitsGrid() })
        require(slots.map { it.kind }.distinct().size == slots.size)
        require(slots.indices.none { i -> (0 until i).any { j -> slots[i].overlaps(slots[j]) } })
    }

    fun canPlace(candidate: TodaySlot): Boolean =
        candidate.fitsGrid() && slots.none { it.kind != candidate.kind && it.overlaps(candidate) }

    fun canPlace(kind: TodayKind, row: Int, col: Int, width: Int) =
        canPlace(TodaySlot(kind, row, col, width, slots.find { it.kind == kind }?.height ?: 1))

    /** Recheck the preview against the current layout when the finger lifts. */
    fun place(original: TodaySlot, candidate: TodaySlot): TodayLayout {
        if (original == candidate || original.kind != candidate.kind || original !in slots || !canPlace(candidate)) return this
        return replace(candidate)
    }

    fun place(candidate: TodaySlot): TodayLayout {
        val original = slots.find { it.kind == candidate.kind } ?: return this
        return place(original, candidate)
    }

    /** Save the gesture and its displaced neighbors together, preserving independent changes since pickup. */
    internal fun applyPlacement(before: TodayLayout, after: TodayLayout): TodayLayout {
        val origins = before.slots - after.slots.toSet()
        val destinations = after.slots - before.slots.toSet()
        if (origins.isEmpty() || origins.map { it.kind }.toSet() != destinations.map { it.kind }.toSet()) return this
        if (!slots.containsAll(origins)) return this

        val others = slots - origins.toSet()
        if (others.any { other -> destinations.any { it.overlaps(other) } }) return this
        return ordered(others + destinations)
    }

    fun move(kind: TodayKind, row: Int, col: Int): TodayLayout {
        val old = slots.find { it.kind == kind } ?: return this
        return place(old, old.copy(row = row, col = col))
    }

    /** Choosing a preset width keeps this row. Only covered neighbors move, into the first space below. */
    fun resize(kind: TodayKind, width: Int): TodayLayout {
        val old = slots.find { it.kind == kind } ?: return this
        if (width !in MIN_WIDTH..COLUMNS || width == old.width) return this
        val resized = old.copy(col = minOf(old.col, COLUMNS - width), width = width)
        val others = slots.filter { it.kind != kind }
        val (covered, untouched) = others.partition { it.overlaps(resized) }
        val placed = (untouched + resized).toMutableList()
        for (neighbor in covered) {
            placed += firstSpace(neighbor.kind, neighbor.width, placed, old.row + old.height, neighbor.height) ?: return this
        }
        return ordered(placed)
    }

    fun remove(kind: TodayKind) = TodayLayout(slots.filter { it.kind != kind })

    fun put(kind: TodayKind, width: Int): TodayLayout {
        if (width !in MIN_WIDTH..COLUMNS) return this
        if (slots.any { it.kind == kind }) return resize(kind, width)
        val slot = firstSpace(kind, width, slots) ?: return this
        return ordered(slots + slot)
    }

    private fun replace(slot: TodaySlot) = ordered(slots.map { if (it.kind == slot.kind) slot else it })

    /** Save the known kinds too. An unplaced known kind stays hidden, while a new kind can appear after an upgrade. */
    internal fun encode(): String = json.encodeToString(
        SavedLayout.serializer(),
        SavedLayout(
            TodayKind.entries.map { it.name },
            slots.map { SavedSlot(it.kind.name, it.row, it.col, it.width, it.height) },
        ),
    )

    companion object {
        const val COLUMNS = 4
        const val MIN_WIDTH = 2
        // An older version with fewer tile kinds must still be able to read every saved row.
        const val MAX_ROWS = 7

        private val json = Json { ignoreUnknownKeys = true }
        private val order = compareBy<TodaySlot> { it.row }.thenBy { it.col }
        private fun ordered(slots: List<TodaySlot>) = TodayLayout(slots.sortedWith(order))

        private fun firstSpace(kind: TodayKind, width: Int, placed: List<TodaySlot>, startRow: Int = 0, height: Int = 1): TodaySlot? {
            for (offset in 0 until MAX_ROWS) {
                val row = (startRow + offset) % MAX_ROWS
                if (row + height > MAX_ROWS) continue
                for (col in 0..(COLUMNS - width)) {
                    val slot = TodaySlot(kind, row, col, width, height)
                    if (placed.none { it.overlaps(slot) }) return slot
                }
            }
            return null
        }

        fun default(wide: Boolean) = TodayLayout(
            listOf(
                TodaySlot(TodayKind.PARCELS, 0, 0, 4),
                TodaySlot(TodayKind.ALARM, 1, 0, 2),
                TodaySlot(TodayKind.NOTIFICATIONS, 1, 2, 2),
                TodaySlot(TodayKind.EVENTS, 2, 0, if (wide) 2 else 4),
                if (wide) TodaySlot(TodayKind.SPENDING, 2, 2, 2) else TodaySlot(TodayKind.SPENDING, 3, 0, 4),
            ),
        )

        internal fun decode(raw: String): TodayLayout {
            val saved = try {
                json.decodeFromString(SavedLayout.serializer(), raw)
            } catch (_: SerializationException) {
                // A damaged custom layout must not redisplay a private card on launch.
                return TodayLayout(emptyList())
            }
            val byName = TodayKind.entries.associateBy { it.name }
            val placed = mutableListOf<TodaySlot>()
            for (entry in saved.slots) {
                val kind = byName[entry.kind] ?: continue
                val slot = TodaySlot(kind, entry.row, entry.col, entry.width, entry.height)
                if (slot.fitsGrid() && placed.none { it.kind == kind || it.overlaps(slot) }) placed += slot
            }
            // An unreadable catalog cannot tell which absent widgets the user had hidden.
            if (saved.known.none { it in byName }) return ordered(placed)
            for (kind in TodayKind.entries) {
                if (kind.name in saved.known || placed.any { it.kind == kind }) continue
                val nextRow = placed.maxOfOrNull { it.row + it.height } ?: 0
                val slot = firstSpace(kind, COLUMNS, placed, nextRow) ?: continue
                placed += slot
            }
            return ordered(placed)
        }
    }
}

@Serializable
private data class SavedLayout(val known: List<String>, val slots: List<SavedSlot>)

@Serializable
private data class SavedSlot(val kind: String, val row: Int, val col: Int, val width: Int, val height: Int = 1)
