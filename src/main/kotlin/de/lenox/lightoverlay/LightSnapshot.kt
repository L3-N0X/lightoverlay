package de.lenox.lightoverlay

/**
 * A copy of the blocks in a box that matter for lighting: how much each cell dampens light, which cells are floors
 * (open cells on a sturdy top face, where mobs spawn and torches can be placed) with their block light, and where
 * torches stand. Taken on the client thread, so [TorchPlanner] can work on it in the background.
 *
 * Cells are addressed by an index; [index] and [xOf]/[yOf]/[zOf] convert between it and block coordinates.
 *
 * This class doesn't touch Minecraft itself (so the planner can be tested without it), [take] fills it from a level.
 */
class LightSnapshot private constructor(
    val minX: Int, val minY: Int, val minZ: Int,
    val sizeX: Int, val sizeY: Int, val sizeZ: Int
) {
    private val strideX = sizeY * sizeZ
    val cellCount = sizeX * strideX

    /** Light dampening per cell: 0 for air, 15 for opaque blocks. */
    private val dampening = ByteArray(cellCount)

    /**
     * Block light of floor cells (bits 0..3), with [PLACEABLE_FLAG] set if a torch can actually be placed there
     * (air or replaceable block). -1 for every non-floor cell.
     */
    private val floorLight = ByteArray(cellCount).also { it.fill(-1) }

    /** Positions (`BlockPos.asLong`) of all torches in the box. */
    var torches: LongArray = LongArray(0)
        private set

    val maxX get() = minX + sizeX - 1
    val maxY get() = minY + sizeY - 1
    val maxZ get() = minZ + sizeZ - 1

    fun contains(x: Int, y: Int, z: Int): Boolean =
        x in minX..maxX && y in minY..maxY && z in minZ..maxZ

    fun index(x: Int, y: Int, z: Int): Int = (x - minX) * strideX + (z - minZ) * sizeY + (y - minY)

    fun xOf(cell: Int): Int = minX + cell / strideX
    fun zOf(cell: Int): Int = minZ + cell % strideX / sizeY
    fun yOf(cell: Int): Int = minY + cell % sizeY

    fun isFloor(cell: Int): Boolean = floorLight[cell] >= 0

    /** Whether [cell] is a floor cell where a torch can be placed (air or replaceable, not e.g. a rail or button). */
    fun canPlaceTorch(cell: Int): Boolean = floorLight[cell] >= PLACEABLE_FLAG

    /** Block light of a floor cell. */
    fun blockLight(cell: Int): Int = floorLight[cell].toInt() and LIGHT_MASK

    /** Light dampening of a cell (0 for air, 15 for opaque). */
    fun dampening(cell: Int): Int = dampening[cell].toInt()

    /** Whether [cell] blocks light completely. */
    fun isOpaque(cell: Int): Boolean = dampening[cell] >= OPAQUE

    /** Whether [other] covers the same box with the same blocks and light. */
    fun sameAs(other: LightSnapshot?): Boolean =
        other != null && minX == other.minX && minY == other.minY && minZ == other.minZ &&
            sizeX == other.sizeX && sizeY == other.sizeY && sizeZ == other.sizeZ &&
            dampening.contentEquals(other.dampening) && floorLight.contentEquals(other.floorLight)

    /** The floor cell in column ([x], [z]) between [fromY] and [toY] closest to [y], preferring lower ones; -1 if none. */
    fun floorNear(x: Int, z: Int, y: Int, fromY: Int, toY: Int): Int {
        if (x !in minX..maxX || z !in minZ..maxZ) return -1
        val low = maxOf(fromY, minY)
        val high = minOf(toY, maxY)
        for (d in 0..maxOf(y - low, high - y)) {
            if (y - d in low..high && isFloor(index(x, y - d, z))) return index(x, y - d, z)
            if (d > 0 && y + d in low..high && isFloor(index(x, y + d, z))) return index(x, y + d, z)
        }
        return -1
    }

    /**
     * Steps from [start] to every cell, moving only through cells that let light through (so not through walls),
     * found with a breadth-first search. [UNREACHABLE] for cells that can't be reached inside the box.
     */
    fun distancesFrom(start: Int): IntArray {
        val distance = IntArray(cellCount) { UNREACHABLE }
        val queue = IntArray(cellCount)
        var head = 0
        var tail = 0
        distance[start] = 0
        queue[tail++] = start
        while (head < tail) {
            val cell = queue[head++]
            val next = distance[cell] + 1
            fun visit(neighbour: Int) {
                if (distance[neighbour] == UNREACHABLE && dampening[neighbour] < OPAQUE) {
                    distance[neighbour] = next
                    queue[tail++] = neighbour
                }
            }
            val y = cell % sizeY
            val z = cell % strideX / sizeY
            val x = cell / strideX
            if (x > 0) visit(cell - strideX)
            if (x < sizeX - 1) visit(cell + strideX)
            if (z > 0) visit(cell - sizeY)
            if (z < sizeZ - 1) visit(cell + sizeY)
            if (y > 0) visit(cell - 1)
            if (y < sizeY - 1) visit(cell + 1)
        }
        return distance
    }

    /**
     * Spreads light from cells, the way the vanilla light engine does: every step loses
     * `max(1, dampening)` levels, so opaque blocks stop it. One spreader per thread, it reuses its buffers.
     */
    inner class Spreader {
        private val level = ByteArray(cellCount)
        private var touched = IntArray(1024)
        private var touchedCount = 0
        private val buckets = Array(16) { IntArray(256) }
        private val bucketSizes = IntArray(16)

        /**
         * Spreads [emission] from [start] and calls [visit] once for every cell that ends up with at least
         * [minLight], with its light level.
         */
        fun spread(start: Int, emission: Int, minLight: Int, visit: (cell: Int, light: Int) -> Unit) {
            for (i in 0 until touchedCount) level[touched[i]] = 0
            touchedCount = 0

            val stopLight = maxOf(minLight, 1)
            if (emission < stopLight) return
            set(start, emission)
            for (light in emission downTo stopLight) {
                val bucket = buckets[light]
                val count = bucketSizes[light]
                // Neighbours only ever go into lower buckets, so this one doesn't grow while it is walked.
                for (k in 0 until count) {
                    val cell = bucket[k]
                    if (level[cell].toInt() != light) continue
                    visit(cell, light)
                    // Cells at the minimum light level cannot illuminate any neighbour further.
                    if (light == stopLight) continue

                    val y = cell % sizeY
                    val z = cell % strideX / sizeY
                    val x = cell / strideX
                    if (x > 0) relax(cell - strideX, light, stopLight)
                    if (x < sizeX - 1) relax(cell + strideX, light, stopLight)
                    if (z > 0) relax(cell - sizeY, light, stopLight)
                    if (z < sizeZ - 1) relax(cell + sizeY, light, stopLight)
                    if (y > 0) relax(cell - 1, light, stopLight)
                    if (y < sizeY - 1) relax(cell + 1, light, stopLight)
                }
                bucketSizes[light] = 0
            }
        }

        private fun relax(cell: Int, from: Int, minLight: Int) {
            val light = from - maxOf(1, dampening[cell].toInt())
            if (light < minLight || light <= level[cell]) return
            set(cell, light)
        }

        private fun set(cell: Int, light: Int) {
            if (level[cell].toInt() == 0) {
                if (touchedCount == touched.size) touched = touched.copyOf(touched.size * 2)
                touched[touchedCount++] = cell
            }
            level[cell] = light.toByte()
            val size = bucketSizes[light]
            if (size == buckets[light].size) buckets[light] = buckets[light].copyOf(size * 2)
            buckets[light][size] = cell
            bucketSizes[light] = size + 1
        }
    }

    /** Sets the light dampening of [cell] (0 for air, 15 for opaque). For [take] and tests. */
    internal fun setDampening(cell: Int, value: Int) {
        dampening[cell] = value.toByte()
    }

    /** Makes [cell] a floor with block light [light]; [placeable] if a torch can go there. For [take] and tests. */
    internal fun setFloor(cell: Int, light: Int, placeable: Boolean) {
        floorLight[cell] = ((light and LIGHT_MASK) or (if (placeable) PLACEABLE_FLAG.toInt() else 0)).toByte()
    }

    /** Sets the positions (`BlockPos.asLong` layout) of the torches in the box. For [take] and tests. */
    internal fun setTorches(positions: LongArray) {
        torches = positions
    }

    companion object {
        const val UNREACHABLE = Int.MAX_VALUE
        private const val OPAQUE: Byte = 15
        private const val PLACEABLE_FLAG: Byte = 32
        private const val LIGHT_MASK = 0x0F

        /** An empty box (all air, no floors) from [minX], [minY], [minZ] with the given size. */
        internal fun empty(minX: Int, minY: Int, minZ: Int, sizeX: Int, sizeY: Int, sizeZ: Int) =
            LightSnapshot(minX, minY, minZ, sizeX, sizeY, sizeZ)
    }
}
