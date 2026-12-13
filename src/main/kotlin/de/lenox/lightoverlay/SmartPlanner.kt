package de.lenox.lightoverlay

import kotlin.math.abs

/**
 * Smart mode's torch plan, kept between updates so that it stays put while the player moves (see [TorchPlanner]).
 *
 * Every update gets a [LightSnapshot] of a core area (the floor that has to be lit) plus a halo around it, and:
 * 1. drops planned torches that were placed (a torch now stands on or right next to them), that can't be placed any
 *    more, that are far away, or whose floor was suddenly lit by something else (a torch placed off the plan);
 * 2. keeps the rest as they are, and lets [TorchOptimizer] add torches for the dark floor they don't light yet,
 *    removing or merging planned ones only where that saves a torch.
 *
 * So a planned torch only moves when the world around it changed, or when moving it saves a torch, never because
 * the player walked a few blocks. This class doesn't touch Minecraft, so it can be tested on its own.
 */
class SmartPlanner {
    /** A box of blocks, bounds inclusive. */
    class Area(val minX: Int, val maxX: Int, val minY: Int, val maxY: Int, val minZ: Int, val maxZ: Int) {
        fun contains(x: Int, y: Int, z: Int) = x in minX..maxX && y in minY..maxY && z in minZ..maxZ
        val centerX get() = (minX + maxX) / 2
        val centerZ get() = (minZ + maxZ) / 2
    }

    /**
     * @param core the floor in here has to be lit
     * @param needsLight whether a dark floor block needs light at all (e.g. inside the farm lock's spawn shell)
     * @param context the plan starts over when this changes (e.g. the light source or the farm lock)
     */
    class Params(
        val core: Area,
        val emission: Int,
        val minLight: Int,
        val needsLight: ((x: Int, y: Int, z: Int) -> Boolean)?,
        val context: Any?
    ) {
        val reach get() = maxOf(1, emission - minLight)
    }

    /** A planned torch in the snapshot, with the snapshot cells of the dark floor it lights. */
    class Torch(val x: Int, val y: Int, val z: Int, val cell: Int, val lit: IntArray)

    private class Planned(val x: Int, val y: Int, val z: Int) {
        /** Dark floor only this planned torch lit at the last update, or -1 if unknown. */
        var unique = -1
    }

    private val planned = LinkedHashMap<Long, Planned>()
    private var context: Any? = UNSET
    private var previousTorches: HashSet<Long>? = null
    private var previousBounds: Area? = null

    /** Number of torches in the plan, including the ones outside the last snapshot. */
    val size get() = planned.size

    /** Positions of all planned torches, for tests. */
    internal fun plannedPositions(): List<Long> = planned.keys.toList()

    fun reset() {
        planned.clear()
        context = UNSET
        previousTorches = null
        previousBounds = null
    }

    fun update(snapshot: LightSnapshot, params: Params): List<Torch> {
        if (params.context != context) {
            reset()
            context = params.context
        }
        val bounds = Area(snapshot.minX, snapshot.maxX, snapshot.minY, snapshot.maxY, snapshot.minZ, snapshot.maxZ)
        val sameBounds = previousBounds?.let {
            it.minX == bounds.minX && it.maxX == bounds.maxX && it.minY == bounds.minY &&
                it.maxY == bounds.maxY && it.minZ == bounds.minZ && it.maxZ == bounds.maxZ
        } ?: false

        dropPlaced(snapshot, params.reach)
        forgetFarAway(params.core)

        val targets = Targets(snapshot, params)
        val spreader = snapshot.Spreader()
        val reach = params.reach

        // Planned torches in the snapshot: still placeable ones are kept, the others go.
        val keptKeys = ArrayList<Long>()
        val keptCandidates = ArrayList<TorchOptimizer.Candidate>()
        val iterator = planned.entries.iterator()
        while (iterator.hasNext()) {
            val (key, p) = iterator.next()
            if (!snapshot.contains(p.x, p.y, p.z)) continue
            val cell = snapshot.index(p.x, p.y, p.z)
            if (!snapshot.canPlaceTorch(cell)) {
                iterator.remove()
                continue
            }
            keptKeys.add(key)
            keptCandidates.add(candidate(snapshot, targets, spreader, cell, params))
        }

        // A planned torch whose dark floor was suddenly lit by something else (e.g. a torch placed off the plan)
        // is planned again, together with whatever is left of its floor.
        val keptCount = IntArray(targets.count)
        for (c in keptCandidates) for (t in c.covers) keptCount[t]++
        if (sameBounds) {
            for (i in keptCandidates.indices.reversed()) {
                val before = planned.getValue(keptKeys[i]).unique
                if (before < RELEASE_MIN_UNIQUE) continue
                val now = keptCandidates[i].covers.count { keptCount[it] == 1 }
                if (now * RELEASE_DIVISOR < before) {
                    planned.remove(keptKeys[i])
                    for (t in keptCandidates[i].covers) keptCount[t]--
                    keptKeys.removeAt(i)
                    keptCandidates.removeAt(i)
                }
            }
        }
        previousBounds = bounds

        if (targets.coreCount == 0 && keptCandidates.isEmpty()) return emptyList()

        // New torches only go near core floor the kept ones don't light: the rest of the core was planned before.
        val dark = IntArray(targets.coreCount).let { list ->
            var n = 0
            for (t in 0 until targets.coreCount) if (keptCount[t] == 0) list[n++] = t
            list.copyOf(n)
        }
        val candidates = ArrayList<TorchOptimizer.Candidate>(keptCandidates)
        if (dark.isNotEmpty()) {
            val keptCells = keptCandidates.mapTo(HashSet()) { it.cell }
            val required = BooleanArray(targets.count) { it < targets.coreCount || keptCount[it] > 0 }
            val near = nearColumns(snapshot, targets, dark, reach)
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE
            for (t in dark) {
                val y = snapshot.yOf(targets.cells[t])
                minY = minOf(minY, y - reach)
                maxY = maxOf(maxY, y + reach)
            }
            for (cell in 0 until snapshot.cellCount) {
                if (!snapshot.canPlaceTorch(cell) || !near[cell / snapshot.sizeY] || cell in keptCells) continue
                if (snapshot.yOf(cell) !in minY..maxY) continue
                val c = candidate(snapshot, targets, spreader, cell, params)
                if (c.covers.any { required[it] }) candidates.add(c)
            }
        }

        val problem = TorchOptimizer.Problem(
            candidates = candidates,
            targetCells = targets.cells,
            targetX = IntArray(targets.count) { snapshot.xOf(targets.cells[it]) },
            targetY = IntArray(targets.count) { snapshot.yOf(targets.cells[it]) },
            targetZ = IntArray(targets.count) { snapshot.zOf(targets.cells[it]) },
            coreCount = targets.coreCount,
            litAdjacent = targets.litAdjacent,
            neighborStart = targets.neighborStart,
            neighbors = targets.neighbors,
            minLight = params.minLight,
            reach = reach,
            anchors = snapshot.torches.flatMap { listOf(unpackX(it), unpackY(it), unpackZ(it)) }.toIntArray(),
            kept = IntArray(keptCandidates.size) { it },
            maxTorches = keptCandidates.size + MAX_NEW_TORCHES
        )
        val chosen = TorchOptimizer.solve(problem)

        // Kept torches the optimizer gave up go, new ones join the plan.
        val chosenSet = chosen.toHashSet()
        for (i in keptKeys.indices) if (i !in chosenSet) {
            planned.remove(keptKeys[i])
        }
        val counts = IntArray(targets.count)
        for (i in chosen) for (t in candidates[i].covers) counts[t]++
        val result = ArrayList<Torch>(chosen.size)
        for (i in chosen) {
            val c = candidates[i]
            val key = pack(c.x, c.y, c.z)
            val p = planned.getOrPut(key) { Planned(c.x, c.y, c.z) }
            p.unique = c.covers.count { counts[it] == 1 }
            result.add(Torch(c.x, c.y, c.z, c.cell, IntArray(c.covers.size) { targets.cells[c.covers[it]] }))
        }
        return result
    }

    /**
     * Planned torches that a torch was just placed on are done. A torch placed anywhere else (off the plan, or a
     * block or two off a planned spot) takes the place of the planned torches right next to it, and the planned
     * torches whose light would meet its light are planned again around it: keeping them would leave thin dark
     * strips between their light and the new torch's that only cramped extra torches could fill.
     */
    private fun dropPlaced(snapshot: LightSnapshot, reach: Int) {
        val before = previousTorches
        val bounds = previousBounds
        val now = snapshot.torches
        previousTorches = now.toHashSet()
        if (before == null || bounds == null) return
        val fresh = now.filter { it !in before && bounds.contains(unpackX(it), unpackY(it), unpackZ(it)) }
        if (fresh.isEmpty()) return
        val replan = reach + reach / 2
        for (torch in fresh) {
            if (planned.remove(torch) != null) continue
            val x = unpackX(torch)
            val y = unpackY(torch)
            val z = unpackZ(torch)
            planned.values.removeIf { p ->
                val horizontal = abs(x - p.x) + abs(z - p.z)
                val vertical = abs(y - p.y)
                horizontal + vertical <= PLACED_DISTANCE ||
                    (horizontal <= replan && vertical <= reach && snapshot.contains(p.x, p.y, p.z))
            }
        }
    }

    private fun forgetFarAway(core: Area) {
        val cx = core.centerX
        val cz = core.centerZ
        planned.values.removeIf { p ->
            val dx = (p.x - cx).toLong()
            val dz = (p.z - cz).toLong()
            dx * dx + dz * dz > MEMORY_RADIUS.toLong() * MEMORY_RADIUS
        }
        while (planned.size > MAX_PLANNED) planned.remove(planned.keys.first())
    }

    /** The dark floor that a torch on [cell] would light, sorted by target id. */
    private fun candidate(
        snapshot: LightSnapshot,
        targets: Targets,
        spreader: LightSnapshot.Spreader,
        cell: Int,
        params: Params
    ): TorchOptimizer.Candidate {
        val packed = LongArrayList()
        var truncated = false
        spreader.spread(cell, params.emission, params.minLight) { reached, light ->
            val id = targets.idOf[reached]
            if (id >= 0) packed.add(id.toLong() shl 8 or light.toLong())
            if (!truncated && light > params.minLight) {
                val rx = snapshot.xOf(reached)
                val ry = snapshot.yOf(reached)
                val rz = snapshot.zOf(reached)
                truncated = rx == snapshot.minX || rx == snapshot.maxX || rz == snapshot.minZ || rz == snapshot.maxZ ||
                    ry == snapshot.minY || ry == snapshot.maxY
            }
        }
        val sorted = packed.toSortedArray()
        val covers = IntArray(sorted.size) { (sorted[it] shr 8).toInt() }
        val lights = ByteArray(sorted.size) { (sorted[it] and 0xFF).toByte() }
        val x = snapshot.xOf(cell)
        val y = snapshot.yOf(cell)
        val z = snapshot.zOf(cell)
        return TorchOptimizer.Candidate(cell, x, y, z, covers, lights, openness(snapshot, cell, x, y, z), truncated)
    }

    /**
     * The dark floor of a snapshot, numbered: the core first (`0 until coreCount`), then the halo, each in cell
     * order. With which floor next to each is dark too, and whether any floor next to it is lit.
     */
    private class Targets(snapshot: LightSnapshot, params: Params) {
        val idOf = IntArray(snapshot.cellCount) { -1 }
        val cells: IntArray
        val coreCount: Int
        val count get() = cells.size
        val litAdjacent: BooleanArray
        val neighborStart: IntArray
        val neighbors: IntArray

        init {
            val core = ArrayList<Int>()
            val halo = ArrayList<Int>()
            for (cell in 0 until snapshot.cellCount) {
                if (!snapshot.isFloor(cell) || snapshot.blockLight(cell) >= params.minLight) continue
                val x = snapshot.xOf(cell)
                val y = snapshot.yOf(cell)
                val z = snapshot.zOf(cell)
                if (params.needsLight?.invoke(x, y, z) == false) continue
                if (params.core.contains(x, y, z)) {
                    core.add(cell)
                } else {
                    halo.add(cell)
                }
            }
            coreCount = core.size
            cells = (core + halo).toIntArray()
            for (i in cells.indices) idOf[cells[i]] = i

            // Floor a mob could walk to from each target: the same level, a step up or a step down.
            litAdjacent = BooleanArray(cells.size)
            neighborStart = IntArray(cells.size + 1)
            val list = ArrayList<Int>()
            for (t in cells.indices) {
                val cell = cells[t]
                val x = snapshot.xOf(cell)
                val y = snapshot.yOf(cell)
                val z = snapshot.zOf(cell)
                val canStepUp = y < snapshot.maxY && !snapshot.isOpaque(cell + 1)
                fun visit(other: Int) {
                    if (!snapshot.isFloor(other)) return
                    val id = idOf[other]
                    if (id >= 0) list.add(id) else litAdjacent[t] = true
                }
                for (d in SIDES) {
                    val nx = x + d[0]
                    val nz = z + d[1]
                    if (nx !in snapshot.minX..snapshot.maxX || nz !in snapshot.minZ..snapshot.maxZ) continue
                    val side = snapshot.index(nx, y, nz)
                    visit(side)
                    if (canStepUp && !snapshot.isOpaque(side)) visit(side + 1)
                    if (y > snapshot.minY && !snapshot.isOpaque(side)) visit(side - 1)
                }
                neighborStart[t + 1] = list.size
            }
            neighbors = list.toIntArray()
        }
    }

    /**
     * Per column (x, z) of the snapshot, whether one of the targets [ids] is within [reach] blocks horizontally
     * (taxicab, like light). Torches anywhere else can't light any of them.
     */
    private fun nearColumns(snapshot: LightSnapshot, targets: Targets, ids: IntArray, reach: Int): BooleanArray {
        val sizeZ = snapshot.sizeZ
        val columns = snapshot.sizeX * sizeZ
        val distance = IntArray(columns) { Int.MAX_VALUE }
        val queue = IntArray(columns)
        var head = 0
        var tail = 0
        for (i in ids) {
            val column = targets.cells[i] / snapshot.sizeY
            if (distance[column] != 0) {
                distance[column] = 0
                queue[tail++] = column
            }
        }
        while (head < tail) {
            val column = queue[head++]
            val next = distance[column] + 1
            if (next > reach) continue
            val x = column / sizeZ
            val z = column % sizeZ
            fun visit(neighbour: Int) {
                if (distance[neighbour] > next) {
                    distance[neighbour] = next
                    queue[tail++] = neighbour
                }
            }
            if (x > 0) visit(column - sizeZ)
            if (x < snapshot.sizeX - 1) visit(column + sizeZ)
            if (z > 0) visit(column - 1)
            if (z < sizeZ - 1) visit(column + 1)
        }
        return BooleanArray(columns) { distance[it] <= reach }
    }

    /**
     * How open the floor around a torch spot is, in `[0, 1]`: 0.2 for headroom and 0.2 per side with walkable floor,
     * so torches go on open ground rather than against walls, in corners, crawlspaces or on 1-block pillars.
     */
    private fun openness(snapshot: LightSnapshot, cell: Int, x: Int, y: Int, z: Int): Float {
        var score = 0f
        if (y >= snapshot.maxY || !snapshot.isOpaque(cell + 1)) score += 0.2f
        for (d in SIDES) {
            val nx = x + d[0]
            val nz = z + d[1]
            if (nx !in snapshot.minX..snapshot.maxX || nz !in snapshot.minZ..snapshot.maxZ) continue
            val side = snapshot.index(nx, y, nz)
            if (snapshot.isOpaque(side)) continue
            val walkable = snapshot.isFloor(side) ||
                (y > snapshot.minY && snapshot.isFloor(side - 1)) ||
                (y < snapshot.maxY && snapshot.isFloor(side + 1))
            if (walkable) score += 0.2f
        }
        return score
    }

    private class LongArrayList {
        private var data = LongArray(256)
        private var size = 0

        fun add(value: Long) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = value
        }

        fun toSortedArray(): LongArray = data.copyOf(size).apply { sort() }
    }

    companion object {
        /** New torches one update may add. */
        private const val MAX_NEW_TORCHES = 96

        /** Planned torches further than this (horizontally) from the core are forgotten. */
        private const val MEMORY_RADIUS = 192
        private const val MAX_PLANNED = 1024

        /** A torch placed this close (taxicab) to a planned one counts as placing it, e.g. on the wall next to it. */
        private const val PLACED_DISTANCE = 2

        /**
         * A planned torch that suddenly lights less than 1/[RELEASE_DIVISOR] of the dark floor it lit alone before
         * (and lit at least [RELEASE_MIN_UNIQUE]) is planned again.
         */
        private const val RELEASE_DIVISOR = 2
        private const val RELEASE_MIN_UNIQUE = 8

        private val UNSET = Any()
        private val SIDES = arrayOf(intArrayOf(-1, 0), intArrayOf(1, 0), intArrayOf(0, -1), intArrayOf(0, 1))

        // Positions packed like Minecraft's BlockPos.asLong: x 26 bits, z 26 bits, y 12 bits.
        fun pack(x: Int, y: Int, z: Int): Long =
            (x.toLong() and 0x3FFFFFF shl 38) or (z.toLong() and 0x3FFFFFF shl 12) or (y.toLong() and 0xFFF)

        fun unpackX(packed: Long): Int = (packed shr 38).toInt()
        fun unpackY(packed: Long): Int = (packed shl 52 shr 52).toInt()
        fun unpackZ(packed: Long): Int = (packed shl 26 shr 38).toInt()
    }
}
