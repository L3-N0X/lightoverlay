package de.lenox.lightoverlay

import net.minecraft.client.Minecraft
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.chat.Component
import net.minecraft.world.level.Level
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Works out where the next torches should go, see [TorchHelperMode].
 *
 * Every few ticks the client thread copies the blocks around the player into a [LightSnapshot], and a background
 * thread turns it into a [Plan]:
 * - **Smart mode** snaps the planning region to a world-aligned chunk/vertical grid (`16x8x16`) with a generous
 *   core area plus a full-light-reach halo, simulates exact 3D Minecraft block light on every valid torch spot,
 *   and runs [TorchOptimizer] purely from world geometry and lighting (independent of player position, heading, or
 *   history). While the player moves within the same snapped region and the world is unchanged, the solved torch
 *   positions are cached and only the `NEXT` indicator is re-ranked by walking distance around walls.
 * - **Grid mode** lays a [GridPattern] lattice (or [AdaptiveRows] for terrain-following staggered rows) over the floor.
 */
object TorchPlanner {
    enum class SpotKind {
        /** Where the next torch should go. */
        NEXT,

        /** Further suggested torch positions, or grid positions that still need a torch. */
        SUGGESTED,

        /** Grid positions that wouldn't light up anything new. */
        GRID_LIT,

        /** Grid positions that already have a light source on or next to them. */
        GRID_DONE
    }

    /** @param filler an extra grid torch for floor the rows miss, see [AdaptiveRows]; placing it doesn't move the grid */
    class Spot(val x: Int, val y: Int, val z: Int, val kind: SpotKind, val filler: Boolean = false)

    /** @param preview positions ([BlockPos.asLong]) of the dark floor the next torch would light up */
    class Plan(val spots: List<Spot>, val preview: LongArray) {
        val isEmpty get() = spots.isEmpty()

        companion object {
            val EMPTY = Plan(emptyList(), LongArray(0))
        }
    }

    /** Light level of a regular torch, used unless a different light source is held. */
    private const val TORCH_EMISSION = 14

    /** Grid mode horizontal/vertical snapshot caps. */
    private const val MAX_GRID_RADIUS = 24
    private const val MAX_GRID_VERTICAL = 12
    private const val MAX_VERTICAL_LOOK_AHEAD = 4

    /** World-grid quantization for Smart mode so the planning box doesn't shift with every step. */
    private const val SNAP_XZ = 16
    private const val SNAP_Y = 8

    /** Smart mode planning & snapshot caps (generous core + full-reach halo so torches see surrounding terrain). */
    private const val MAX_SMART_SCAN_RADIUS = 32
    private const val MAX_SMART_VERTICAL_RADIUS = 16
    private const val MAX_CORE_RADIUS = 36
    private const val MAX_CORE_VERTICAL = 16
    private const val MAX_SNAPSHOT_RADIUS = 46
    private const val MAX_SNAPSHOT_VERTICAL = 24

    /** Ticks between plans, independent of the overlay's update interval so the suggestions keep up with walking. */
    private const val PLAN_INTERVAL_TICKS = 5

    /** Upper bound on torches planned in one Smart region. */
    private const val MAX_SMART_SPOTS = 96

    /** The next-torch highlight only switches if another torch beats it by more than this rank margin. */
    private const val NEXT_HYSTERESIS = 4

    /** Cost of dark floor the player can't walk to inside the snapshot (behind a wall), on top of its distance. */
    private const val UNREACHABLE_COST = 100_000

    @Volatile
    var plan: Plan = Plan.EMPTY
        private set

    /** Grid origin set with the pin key, overrides [LightOverlayConfig.gridAnchor]. */
    private var pinned: BlockPos? = null
    private var newestTorch: BlockPos? = null
    private var knownTorches: Set<Long>? = null
    private var lastSnapshot: LightSnapshot? = null
    private var lastRequest: Request? = null
    private var lastLevel: Level? = null

    private var ticksUntilPlan = 0
    private var job: Future<*>? = null

    /** Bumped whenever the plan is cleared, so a job that is still running can't publish an outdated plan. */
    @Volatile
    private var generation = 0

    /**
     * World-space inputs that determine the Smart placement solution (excludes player coordinates within the snapped
     * cell so walking around inside a chunk reuses the solved placement without re-running [TorchOptimizer]).
     */
    private data class SmartKey(
        val snapX: Int, val snapY: Int, val snapZ: Int,
        val coreRadius: Int, val coreVertical: Int,
        val emission: Int, val minLight: Int,
        val sphere: FarmLock.Sphere?
    )

    private class SolvedSpot(val cell: Int, val x: Int, val y: Int, val z: Int, val coverCells: IntArray)

    private class SmartCache(
        val generation: Int,
        val key: SmartKey,
        val snapshot: LightSnapshot,
        val spots: List<SolvedSpot>
    )

    /** Cached world-canonical Smart solution and last `NEXT` highlight; only touched on the planner thread. */
    private var smartCache: SmartCache? = null
    private var lastNextGeneration = -1
    private var lastNextPos: Long? = null

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "Light Overlay torch planner").apply { isDaemon = true }
    }

    fun tick(mc: Minecraft) {
        val level = mc.level
        val player = mc.player
        if (level !== lastLevel) {
            lastLevel = level
            pinned = null
            generation++
            forgetTorches()
        }
        val mode = LightOverlayConfig.torchHelperMode
        if (!LightOverlayMod.active || mode == TorchHelperMode.OFF || level == null || player == null) {
            clear()
            return
        }

        if (--ticksUntilPlan > 0 || job?.isDone == false) return
        ticksUntilPlan = PLAN_INTERVAL_TICKS

        val center = player.blockPosition()
        val emission = LightOverlayMod.heldLightEmission(player) ?: TORCH_EMISSION
        val minLight = minOf(LightOverlayConfig.minLightLevel, emission)
        val lightReach = maxOf(1, emission - minLight)
        val lookAhead = LightOverlayConfig.lookAhead

        val snapshot: LightSnapshot
        val request: Request
        if (mode == TorchHelperMode.SMART) {
            val snapX = Math.floorDiv(center.x, SNAP_XZ) * SNAP_XZ + SNAP_XZ / 2
            val snapY = Math.floorDiv(center.y, SNAP_Y) * SNAP_Y + SNAP_Y / 2
            val snapZ = Math.floorDiv(center.z, SNAP_XZ) * SNAP_XZ + SNAP_XZ / 2
            val scanRadius = LightOverlayConfig.horizontalRadius.coerceIn(8, MAX_SMART_SCAN_RADIUS)
            val scanVertical = LightOverlayConfig.verticalRadius.coerceIn(4, MAX_SMART_VERTICAL_RADIUS)
            val coreRadius = minOf(maxOf(scanRadius, 16) + SNAP_XZ / 2, MAX_CORE_RADIUS)
            val coreVertical = minOf(maxOf(scanVertical, 8) + SNAP_Y / 2, MAX_CORE_VERTICAL)
            val haloXZ = lightReach + lookAhead / 2
            val haloY = minOf(lightReach, 8 + lookAhead / 2)
            val snapRadius = minOf(coreRadius + haloXZ, MAX_SNAPSHOT_RADIUS)
            val snapVertical = minOf(coreVertical + haloY, MAX_SNAPSHOT_VERTICAL)

            snapshot = LightSnapshot.take(
                level,
                snapX - snapRadius, snapY - snapVertical, snapZ - snapRadius,
                snapX + snapRadius, snapY + snapVertical, snapZ + snapRadius
            )
            request = Request(
                mode = mode,
                centerX = center.x, centerY = center.y, centerZ = center.z,
                snapX = snapX, snapY = snapY, snapZ = snapZ,
                radius = coreRadius, vertical = coreVertical,
                playerX = player.x, playerY = player.y, playerZ = player.z,
                emission = emission,
                minLight = minLight,
                count = LightOverlayConfig.suggestionCount,
                pattern = LightOverlayConfig.gridPattern,
                reach = maxOf(1, emission - LightOverlayConfig.minLightLevel - LightOverlayConfig.gridMargin),
                adaptive = false,
                anchor = 0 to 0,
                sphere = FarmLock.sphere
            )
        } else {
            val radius = minOf(LightOverlayConfig.horizontalRadius, MAX_GRID_RADIUS)
            val vertical = minOf(LightOverlayConfig.verticalRadius, MAX_GRID_VERTICAL)
            val verticalLookAhead = minOf(lookAhead, MAX_VERTICAL_LOOK_AHEAD)
            snapshot = LightSnapshot.take(
                level,
                center.x - radius - lookAhead,
                center.y - vertical - verticalLookAhead,
                center.z - radius - lookAhead,
                center.x + radius + lookAhead,
                center.y + vertical + verticalLookAhead,
                center.z + radius + lookAhead
            )
            request = Request(
                mode = mode,
                centerX = center.x, centerY = center.y, centerZ = center.z,
                snapX = center.x, snapY = center.y, snapZ = center.z,
                radius = radius, vertical = vertical,
                playerX = player.x, playerY = player.y, playerZ = player.z,
                emission = emission,
                minLight = minLight,
                count = LightOverlayConfig.suggestionCount,
                pattern = LightOverlayConfig.gridPattern,
                reach = maxOf(1, emission - LightOverlayConfig.minLightLevel - LightOverlayConfig.gridMargin),
                adaptive = LightOverlayConfig.gridPattern == GridPattern.STAGGERED && LightOverlayConfig.gridAdaptiveSpacing,
                anchor = gridAnchor(snapshot, player.x, player.z),
                sphere = FarmLock.sphere
            )
        }

        val previousSnapshot = lastSnapshot
        trackTorches(snapshot, player.x, player.z)

        // Nothing changed since the last plan (e.g. standing still), it would come out the same.
        val key = request.copy(playerX = 0.0, playerY = 0.0, playerZ = 0.0)
        if (key == lastRequest && snapshot.sameAs(previousSnapshot)) return
        lastRequest = key
        val jobGeneration = generation
        job = executor.submit {
            try {
                val result = compute(snapshot, request, jobGeneration)
                if (generation == jobGeneration) plan = result
            } catch (e: Exception) {
                LightOverlayMod.LOGGER.error("Torch planning failed", e)
            }
        }
    }

    private fun clear() {
        if (plan !== Plan.EMPTY) plan = Plan.EMPTY
        generation++
        lastRequest = null
        ticksUntilPlan = 0
        forgetTorches()
    }

    private fun forgetTorches() {
        newestTorch = null
        knownTorches = null
        lastSnapshot = null
    }

    /**
     * Pins the grid to the block column the player looks at, or unpins it when it is already pinned there.
     * Switches the helper to grid mode, as that's the only one with a grid.
     */
    fun togglePin(mc: Minecraft): Component {
        val player = mc.player ?: return Component.empty()
        val hit = mc.hitResult
        val target = if (hit is BlockHitResult && hit.type == HitResult.Type.BLOCK) {
            // The column in front of a wall, or the one of the floor or ceiling looked at.
            if (hit.direction.axis == Direction.Axis.Y) hit.blockPos else hit.blockPos.relative(hit.direction)
        } else {
            player.blockPosition()
        }

        val current = pinned
        if (current != null && current.x == target.x && current.z == target.z) {
            pinned = null
            ticksUntilPlan = 0
            return Component.translatable("lightoverlay.message.grid_unpinned")
        }
        pinned = target
        ticksUntilPlan = 0
        if (LightOverlayConfig.torchHelperMode != TorchHelperMode.GRID) {
            LightOverlayConfig.torchHelperMode = TorchHelperMode.GRID
            LightOverlayConfig.save()
        }
        return Component.translatable("lightoverlay.message.grid_pinned", target.x, target.z)
    }

    /** Switches to the next [TorchHelperMode]. */
    fun cycleMode(): Component {
        val modes = TorchHelperMode.entries
        val mode = modes[(LightOverlayConfig.torchHelperMode.ordinal + 1) % modes.size]
        LightOverlayConfig.torchHelperMode = mode
        LightOverlayConfig.save()
        ticksUntilPlan = 0
        return Component.translatable(
            "lightoverlay.message.torch_helper",
            Component.translatable("lightoverlay.config.torch_helper_mode.${mode.name.lowercase()}")
        )
    }

    /**
     * Remembers the torches in [snapshot]. A torch that wasn't there in the previous snapshot, although its position
     * was inside it, has just been placed (or lit up by a neighbour) and becomes the [newestTorch]. Torches placed on
     * [Spot.filler] spots don't, they only fill a gap and the grid stays where it is.
     */
    private fun trackTorches(snapshot: LightSnapshot, playerX: Double, playerZ: Double) {
        val previous = knownTorches
        val bounds = lastSnapshot
        if (previous != null && bounds != null) {
            val fillers = plan.spots.filter { it.filler }.mapTo(HashSet()) { BlockPos.asLong(it.x, it.y, it.z) }
            snapshot.torches
                .filter { it !in previous && it !in fillers && bounds.contains(BlockPos.getX(it), BlockPos.getY(it), BlockPos.getZ(it)) }
                .minByOrNull { horizontalDistanceSq(it, playerX, playerZ) }
                ?.let { newestTorch = BlockPos.of(it) }
        }
        knownTorches = snapshot.torches.toHashSet()
        lastSnapshot = snapshot
    }

    /** The (x, z) column the grid lines up with. */
    private fun gridAnchor(snapshot: LightSnapshot, playerX: Double, playerZ: Double): Pair<Int, Int> {
        val nearest = { snapshot.torches.minByOrNull { horizontalDistanceSq(it, playerX, playerZ) }?.let(BlockPos::of) }
        val anchor = pinned ?: when (LightOverlayConfig.gridAnchor) {
            GridAnchor.WORLD -> null
            GridAnchor.NEAREST_TORCH -> nearest()
            GridAnchor.NEWEST_TORCH -> newestTorch ?: nearest()
        }
        return if (anchor == null) 0 to 0 else anchor.x to anchor.z
    }

    private fun horizontalDistanceSq(pos: Long, x: Double, z: Double): Double {
        val dx = BlockPos.getX(pos) + 0.5 - x
        val dz = BlockPos.getZ(pos) + 0.5 - z
        return dx * dx + dz * dz
    }

    /** Everything the background job needs, so it never reads the config or the world. */
    private data class Request(
        val mode: TorchHelperMode,
        /** Player block position, used for Grid display bounds and Smart `NEXT` ranking only. */
        val centerX: Int, val centerY: Int, val centerZ: Int,
        /** World-snapped centre for Smart mode planning (equals centre in Grid mode). */
        val snapX: Int, val snapY: Int, val snapZ: Int,
        /** Core planning radius around [snapX]/[snapZ] (Smart) or scan radius around [centerX]/[centerZ] (Grid). */
        val radius: Int, val vertical: Int,
        val playerX: Double, val playerY: Double, val playerZ: Double,
        val emission: Int,
        val minLight: Int,
        val count: Int,
        val pattern: GridPattern,
        /** Blocks a torch's light reaches on flat ground, the grid spacing follows from it. */
        val reach: Int,
        /** Lay the rows out with [AdaptiveRows] instead of the regular lattice. */
        val adaptive: Boolean,
        val anchor: Pair<Int, Int>,
        /** While locked, only dark floor inside the [FarmLock] spawn shell needs light. */
        val sphere: FarmLock.Sphere?
    ) {
        /** Blocks a torch lights up in every direction, ignoring walls. */
        val lightReach get() = emission - minLight

        fun inCoreArea(x: Int, y: Int, z: Int): Boolean =
            abs(x - snapX) <= radius && abs(z - snapZ) <= radius && abs(y - snapY) <= vertical

        fun smartKey() = SmartKey(snapX, snapY, snapZ, radius, vertical, emission, minLight, sphere)

        fun distanceTo(x: Int, y: Int, z: Int): Double {
            val dx = x + 0.5 - playerX
            val dy = y - playerY
            val dz = z + 0.5 - playerZ
            return sqrt(dx * dx + dy * dy + dz * dz)
        }
    }

    /** Dark floor cells of a snapshot, numbered as targets (used by Grid mode). */
    private class Targets(private val snapshot: LightSnapshot, private val request: Request) {
        /** Target id per cell, -1 for cells that don't need light. */
        val idOf = IntArray(snapshot.cellCount) { -1 }

        /** Cell per target id. */
        val cells: IntArray

        init {
            val cellList = IntArrayList()
            for (cell in 0 until snapshot.cellCount) {
                if (!snapshot.isFloor(cell) || snapshot.blockLight(cell) >= request.minLight) continue
                if (request.sphere?.contains(snapshot.xOf(cell), snapshot.yOf(cell), snapshot.zOf(cell)) == false) continue
                idOf[cell] = cellList.size
                cellList.add(cell)
            }
            cells = cellList.toArray()
        }

        /** Ids of the targets a torch on [cell] would light up. */
        fun coveredBy(spreader: LightSnapshot.Spreader, cell: Int): IntArray {
            val covers = IntArrayList()
            spreader.spread(cell, request.emission, request.minLight) { reached, _ ->
                val id = idOf[reached]
                if (id >= 0) covers.add(id)
            }
            return covers.toArray()
        }
    }

    /**
     * Dark floor targets for Smart mode, partitioned into required core targets (`0 until coreCount`) and
     * surrounding halo context targets (`coreCount until cells.size`), together with their 3D floor adjacency.
     */
    private class SmartTargets(private val snapshot: LightSnapshot, private val request: Request) {
        val idOf = IntArray(snapshot.cellCount) { -1 }
        val cells: IntArray
        val coreCount: Int
        var minCoreY = Int.MAX_VALUE
            private set
        var maxCoreY = Int.MIN_VALUE
            private set

        init {
            val core = IntArrayList()
            val halo = IntArrayList()
            for (cell in 0 until snapshot.cellCount) {
                if (!snapshot.isFloor(cell) || snapshot.blockLight(cell) >= request.minLight) continue
                val x = snapshot.xOf(cell)
                val y = snapshot.yOf(cell)
                val z = snapshot.zOf(cell)
                if (request.sphere?.contains(x, y, z) == false) continue
                if (request.inCoreArea(x, y, z)) {
                    core.add(cell)
                    if (y < minCoreY) minCoreY = y
                    if (y > maxCoreY) maxCoreY = y
                } else {
                    halo.add(cell)
                }
            }
            coreCount = core.size
            val total = coreCount + halo.size
            cells = IntArray(total)
            for (i in 0 until coreCount) {
                val cell = core.get(i)
                cells[i] = cell
                idOf[cell] = i
            }
            for (i in 0 until halo.size) {
                val cell = halo.get(i)
                val id = coreCount + i
                cells[id] = cell
                idOf[cell] = id
            }
        }
    }

    private fun compute(snapshot: LightSnapshot, request: Request, generation: Int): Plan {
        return when (request.mode) {
            TorchHelperMode.SMART -> planSmart(snapshot, request, generation)
            TorchHelperMode.GRID -> planGrid(snapshot, request, Targets(snapshot, request), snapshot.Spreader())
            TorchHelperMode.OFF -> Plan.EMPTY
        }
    }

    private fun planSmart(snapshot: LightSnapshot, request: Request, generation: Int): Plan {
        val cacheKey = request.smartKey()
        val cached = smartCache
        val solved = if (cached != null && cached.generation == generation && cached.key == cacheKey && snapshot.sameAs(cached.snapshot)) {
            cached.spots
        } else {
            val fresh = solveSmart(snapshot, request)
            smartCache = SmartCache(generation, cacheKey, snapshot, fresh)
            fresh
        }

        if (solved.isEmpty()) {
            if (lastNextGeneration != generation) {
                lastNextGeneration = generation
                lastNextPos = null
            }
            return Plan.EMPTY
        }

        // Rank the world-canonical spots by walking distance around walls from the player's current position.
        val playerX = request.centerX.coerceIn(snapshot.minX, snapshot.maxX)
        val playerY = request.centerY.coerceIn(snapshot.minY, snapshot.maxY)
        val playerZ = request.centerZ.coerceIn(snapshot.minZ, snapshot.maxZ)
        val steps = snapshot.distancesFrom(snapshot.index(playerX, playerY, playerZ))
        fun cost(cell: Int): Int {
            if (steps[cell] != LightSnapshot.UNREACHABLE) return steps[cell]
            return UNREACHABLE_COST + abs(snapshot.xOf(cell) - playerX) +
                abs(snapshot.yOf(cell) - playerY) + abs(snapshot.zOf(cell) - playerZ)
        }

        class Ranked(val spot: SolvedSpot, val pos: Long, val rankCost: Int, val darkCost: Int, val spotCost: Int)
        val ranked = solved.map { s ->
            val spotCost = cost(s.cell)
            val darkCost = s.coverCells.minOfOrNull { cost(it) } ?: spotCost
            Ranked(s, BlockPos.asLong(s.x, s.y, s.z), darkCost + spotCost, darkCost, spotCost)
        }.sortedWith(
            compareBy<Ranked> { it.rankCost }
                .thenBy { it.darkCost }
                .thenBy { it.spotCost }
                .thenBy { it.pos }
        )

        var next = ranked.first()
        val prevNext = if (lastNextGeneration == generation) ranked.find { it.pos == lastNextPos } else null
        if (prevNext != null && prevNext.rankCost <= next.rankCost + NEXT_HYSTERESIS) {
            next = prevNext
        }
        lastNextGeneration = generation
        lastNextPos = next.pos

        val suggested = ranked.asSequence().filter { it !== next }.take(request.count - 1)
        val planSpots = listOf(Spot(next.spot.x, next.spot.y, next.spot.z, SpotKind.NEXT)) +
            suggested.map { Spot(it.spot.x, it.spot.y, it.spot.z, SpotKind.SUGGESTED) }
        val preview = LongArray(next.spot.coverCells.size) { i ->
            val cell = next.spot.coverCells[i]
            BlockPos.asLong(snapshot.xOf(cell), snapshot.yOf(cell), snapshot.zOf(cell))
        }
        return Plan(planSpots, preview)
    }

    /** Computes the world-canonical set of smart torches for [snapshot], independent of player position. */
    private fun solveSmart(snapshot: LightSnapshot, request: Request): List<SolvedSpot> {
        val targets = SmartTargets(snapshot, request)
        if (targets.coreCount == 0) return emptyList()

        val lightReach = request.lightReach
        val spreader = snapshot.Spreader()

        // Build 3D floor-adjacency graph for frontier propagation and existing world-light frontier detection.
        val totalTargets = targets.cells.size
        val worldLitAdjacent = BooleanArray(totalTargets)
        val neighborStart = IntArray(totalTargets + 1)
        val neighborBuf = IntArrayList(totalTargets * 4)
        for (t in 0 until totalTargets) {
            val cell = targets.cells[t]
            val x = snapshot.xOf(cell)
            val y = snapshot.yOf(cell)
            val z = snapshot.zOf(cell)
            val canStepUp = y < snapshot.maxY && !snapshot.isOpaque(cell + 1)
            for (dir in CARDINAL_DIRS) {
                val nx = x + dir[0]
                val nz = z + dir[1]
                if (nx !in snapshot.minX..snapshot.maxX || nz !in snapshot.minZ..snapshot.maxZ) continue
                val sideCell = snapshot.index(nx, y, nz)
                checkAdjacentFloor(snapshot, targets, request.minLight, sideCell, t, worldLitAdjacent, neighborBuf)
                if (canStepUp) {
                    val upCell = sideCell + 1
                    checkAdjacentFloor(snapshot, targets, request.minLight, upCell, t, worldLitAdjacent, neighborBuf)
                }
                if (y > snapshot.minY && !snapshot.isOpaque(sideCell)) {
                    val downCell = sideCell - 1
                    checkAdjacentFloor(snapshot, targets, request.minLight, downCell, t, worldLitAdjacent, neighborBuf)
                }
            }
            neighborStart[t + 1] = neighborBuf.size
        }
        val neighbors = neighborBuf.toArray()

        // Only evaluate placeable floor cells within horizontal and vertical light reach of at least one core target.
        val nearCore = nearCoreColumns(snapshot, targets, lightReach)
        val minCandY = maxOf(snapshot.minY, targets.minCoreY - lightReach)
        val maxCandY = minOf(snapshot.maxY, targets.maxCoreY + lightReach)

        val candidates = ArrayList<TorchOptimizer.Candidate>()
        val coversBuf = IntArrayList(512)
        val lightsBuf = ByteArrayList(512)
        val latticeCache = FloatArray(snapshot.sizeX * snapshot.sizeZ) { -1f }
        val sizeY = snapshot.sizeY

        for (cell in 0 until snapshot.cellCount) {
            if (!snapshot.canPlaceTorch(cell)) continue
            val column = cell / sizeY
            if (!nearCore[column]) continue
            val y = snapshot.yOf(cell)
            if (y !in minCandY..maxCandY) continue

            coversBuf.clear()
            lightsBuf.clear()
            var coreHits = 0
            var truncated = false
            spreader.spread(cell, request.emission, request.minLight) { reached, light ->
                val id = targets.idOf[reached]
                if (id >= 0) {
                    coversBuf.add(id)
                    lightsBuf.add(light.toByte())
                    if (id < targets.coreCount) coreHits++
                }
                if (light > request.minLight && !truncated) {
                    val rx = snapshot.xOf(reached)
                    val rz = snapshot.zOf(reached)
                    truncated = rx == snapshot.minX || rx == snapshot.maxX || rz == snapshot.minZ || rz == snapshot.maxZ
                }
            }
            if (coreHits == 0) continue

            val x = snapshot.xOf(cell)
            val z = snapshot.zOf(cell)
            var lattice = latticeCache[column]
            if (lattice < 0f) {
                lattice = TorchOptimizer.leeLatticeScore(x, z, lightReach)
                latticeCache[column] = lattice
            }
            val openness = floorOpenness(snapshot, cell, x, y, z)
            candidates.add(
                TorchOptimizer.Candidate(
                    cell = cell,
                    x = x, y = y, z = z,
                    covers = coversBuf.toArray(),
                    lights = lightsBuf.toArray(),
                    coreCount = coreHits,
                    openness = openness,
                    latticeScore = lattice,
                    truncated = truncated
                )
            )
        }

        val chosen = TorchOptimizer.solve(
            candidates = candidates,
            coreTargetCount = targets.coreCount,
            totalTargetCount = totalTargets,
            worldLitAdjacent = worldLitAdjacent,
            neighborStart = neighborStart,
            neighbors = neighbors,
            reach = lightReach,
            maxPicks = MAX_SMART_SPOTS
        )
        return chosen.map { c ->
            val coverCells = IntArray(c.covers.size) { targets.cells[c.covers[it]] }
            SolvedSpot(c.cell, c.x, c.y, c.z, coverCells)
        }
    }

    private fun checkAdjacentFloor(
        snapshot: LightSnapshot,
        targets: SmartTargets,
        minLight: Int,
        nbCell: Int,
        targetId: Int,
        worldLitAdjacent: BooleanArray,
        neighborBuf: IntArrayList
    ) {
        if (!snapshot.isFloor(nbCell)) return
        if (snapshot.blockLight(nbCell) >= minLight) {
            worldLitAdjacent[targetId] = true
        } else {
            val nbId = targets.idOf[nbCell]
            if (nbId >= 0) neighborBuf.add(nbId)
        }
    }

    /**
     * Openness in `[0f, 1f]` of a candidate floor cell: rewards flat walkable neighbours (0.2 each) and open
     * headroom above (0.2), so torches prefer open floors over wall edges, corners, crawlspaces, and 1-block pillars.
     */
    private fun floorOpenness(snapshot: LightSnapshot, cell: Int, x: Int, y: Int, z: Int): Float {
        var score = 0f
        if (y >= snapshot.maxY || !snapshot.isOpaque(cell + 1)) score += 0.2f
        for (dir in CARDINAL_DIRS) {
            val nx = x + dir[0]
            val nz = z + dir[1]
            if (nx !in snapshot.minX..snapshot.maxX || nz !in snapshot.minZ..snapshot.maxZ) continue
            val side = snapshot.index(nx, y, nz)
            if (snapshot.isOpaque(side)) continue
            val hasWalkableFloor = snapshot.isFloor(side) ||
                (y > snapshot.minY && snapshot.isFloor(side - 1)) ||
                (y < snapshot.maxY && snapshot.isFloor(side + 1))
            if (hasWalkableFloor) score += 0.2f
        }
        return score
    }

    /**
     * Per column (x, z) of the snapshot, whether a core dark floor is within [reach] blocks horizontally (taxicab,
     * like light), found with a breadth-first search from core dark columns. Torches elsewhere cannot cover any core floor.
     */
    private fun nearCoreColumns(snapshot: LightSnapshot, targets: SmartTargets, reach: Int): BooleanArray {
        val sizeZ = snapshot.sizeZ
        val columns = snapshot.sizeX * sizeZ
        val distance = IntArray(columns) { Int.MAX_VALUE }
        val queue = IntArray(columns)
        var head = 0
        var tail = 0
        for (i in 0 until targets.coreCount) {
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

    private val CARDINAL_DIRS = arrayOf(
        intArrayOf(-1, 0),
        intArrayOf(1, 0),
        intArrayOf(0, -1),
        intArrayOf(0, 1)
    )

    private fun planGrid(snapshot: LightSnapshot, request: Request, targets: Targets, spreader: LightSnapshot.Spreader): Plan {
        val playerY = floor(request.playerY).toInt()
        var fillers = emptySet<Int>()
        val cells = if (request.adaptive) {
            val rows = AdaptiveRows(snapshot, request, spreader, playerY)
            rows.cells().also { fillers = rows.fillers }
        } else {
            latticeCells(snapshot, request, playerY)
        }

        class GridSpot(val cell: Int, val kind: SpotKind, val covers: IntArray, val distance: Double)
        val gridSpots = ArrayList<GridSpot>()
        for (cell in cells) {
            val distance = request.distanceTo(snapshot.xOf(cell), snapshot.yOf(cell), snapshot.zOf(cell))
            // A light source of about the same strength is already on or next to this spot.
            if (snapshot.blockLight(cell) >= request.emission - 1) {
                gridSpots.add(GridSpot(cell, SpotKind.GRID_DONE, IntArray(0), distance))
                continue
            }
            val covers = targets.coveredBy(spreader, cell)
            val kind = if (covers.isEmpty()) SpotKind.GRID_LIT else SpotKind.SUGGESTED
            gridSpots.add(GridSpot(cell, kind, covers, distance))
        }

        val next = gridSpots.filter { it.kind == SpotKind.SUGGESTED }.minByOrNull { it.distance }
        val spots = gridSpots.map {
            spot(snapshot, it.cell, if (it === next) SpotKind.NEXT else it.kind, it.cell in fillers)
        }
        return Plan(spots, if (next == null) LongArray(0) else preview(snapshot, targets, next.covers))
    }

    /** The floor cells of the [GridPattern] lattice points in the scan area. */
    private fun latticeCells(snapshot: LightSnapshot, request: Request, playerY: Int): List<Int> {
        val (ax, az, bx, bz) = gridBasis(request.pattern, request.reach)
        val (anchorX, anchorZ) = request.anchor
        val minX = request.centerX - request.radius
        val maxX = request.centerX + request.radius
        val minZ = request.centerZ - request.radius
        val maxZ = request.centerZ + request.radius

        // Lattice coordinates (i, j) of the scan area's corners bound the lattice points to try.
        val det = (ax * bz - az * bx).toDouble()
        var minI = Double.MAX_VALUE
        var maxI = -Double.MAX_VALUE
        var minJ = Double.MAX_VALUE
        var maxJ = -Double.MAX_VALUE
        for (cx in intArrayOf(minX, maxX)) for (cz in intArrayOf(minZ, maxZ)) {
            val dx = (cx - anchorX).toDouble()
            val dz = (cz - anchorZ).toDouble()
            val i = (dx * bz - dz * bx) / det
            val j = (ax * dz - az * dx) / det
            minI = minOf(minI, i); maxI = maxOf(maxI, i)
            minJ = minOf(minJ, j); maxJ = maxOf(maxJ, j)
        }

        val cells = ArrayList<Int>()
        for (i in floor(minI).toInt()..ceil(maxI).toInt()) {
            for (j in floor(minJ).toInt()..ceil(maxJ).toInt()) {
                val x = anchorX + i * ax + j * bx
                val z = anchorZ + i * az + j * bz
                if (x !in minX..maxX || z !in minZ..maxZ) continue
                val cell = snapshot.floorNear(x, z, playerY, request.centerY - request.vertical, request.centerY + request.vertical)
                if (cell >= 0) cells.add(cell)
            }
        }
        return cells
    }

    /**
     * [GridPattern.STAGGERED] with the gaps along each row fitted to the terrain. The rows stay where the lattice
     * has them, [Request.reach] apart. Along a row, each torch goes as far from the previous one as the regular gap
     * (twice the reach) allows while the floor in between, and between this row and the one laid out before it, still
     * gets light; on uneven ground light loses levels climbing up and down, so the gap shrinks there. Rows are laid
     * out from the anchor's row outwards, each against the one before, starting halfway between two torches of that
     * row, so flat ground comes out as the regular lattice.
     *
     * The layout works with the world as it is: floor that is already lit doesn't need light, and torches already
     * standing on a row line are where the row goes on from, so placing the suggested torches doesn't move the rest.
     * Dark floor the rows still miss (behind a ledge, in a hole) gets extra torches, on a row line where one can
     * light it, otherwise anywhere ([fillers]).
     *
     * The floor is a heightmap: per column the floor closest to the player's height, the same one the spots stand on.
     * The light of torches in the snapshot is simulated, torches beyond it are taken to stand on flat ground.
     */
    private class AdaptiveRows(
        private val snapshot: LightSnapshot,
        private val request: Request,
        private val spreader: LightSnapshot.Spreader,
        playerY: Int
    ) {
        private val reach = request.reach
        private val sizeZ = snapshot.sizeZ
        private val anchorX = request.anchor.first
        private val anchorZ = request.anchor.second
        private val scanX = request.centerX - request.radius..request.centerX + request.radius
        private val scanZ = request.centerZ - request.radius..request.centerZ + request.radius

        /** Floor cell per column, -1 if there is none. Columns are numbered like the snapshot's (x * sizeZ + z). */
        private val heightmap = IntArray(snapshot.sizeX * sizeZ) { column ->
            snapshot.floorNear(
                snapshot.minX + column / sizeZ, snapshot.minZ + column % sizeZ,
                playerY, request.centerY - request.vertical, request.centerY + request.vertical
            )
        }

        /** Light the rows bring the floor to, including the [LightOverlayConfig.gridMargin]. */
        private val rowLight = request.emission - reach

        /** Columns whose floor is below [rowLight] and, while locked, inside the spawn shell. The rows light these. */
        private val needsLight = needing(rowLight)

        /** Columns whose floor is dark (below [Request.minLight]). The ones the rows miss get extra torches. */
        private val dark = needing(request.minLight)

        /** The z of the torches already standing in each column x, sorted. */
        private val torchesByX: Map<Int, IntArray> = snapshot.torches
            .filter { abs(BlockPos.getY(it) - request.centerY) <= request.vertical }
            .groupBy({ BlockPos.getX(it) }, { BlockPos.getZ(it) })
            .mapValues { (_, zs) -> zs.toIntArray().apply { sort() } }

        /** Columns whose floor a torch at (x, z) lights up to [rowLight] / [Request.minLight], keyed by [key]. */
        private val rowLitCache = HashMap<Long, IntArray>()
        private val safeCache = HashMap<Long, IntArray>()

        /** Columns lit by the torches placed so far in the current row and the one before it. */
        private val lit = BooleanArray(heightmap.size)

        /** Marks columns some candidate of the current step lights ([coverableStamp]) or the one checked ([candidateStamp]). */
        private val coverable = IntArray(heightmap.size)
        private val candidate = IntArray(heightmap.size)
        private var coverableStamp = 0
        private var candidateStamp = 0

        /** The cells of the extra torches for floor the rows miss, filled by [cells]. */
        val fillers = HashSet<Int>()

        /** The floor cells of the torches in the scan area. */
        fun cells(): List<Int> {
            val rows = HashMap<Int, IntArray>()
            val first = startIndex(anchorX, snapshot.minX, snapshot.maxX, 0, 1)
            rows[first] = layRow(first, null)
            var p = first
            while (rowX(p) <= snapshot.maxX) {
                rows[p + 1] = layRow(p + 1, p to rows.getValue(p))
                p++
            }
            p = first
            while (rowX(p) >= snapshot.minX) {
                rows[p - 1] = layRow(p - 1, p to rows.getValue(p))
                p--
            }

            val positions = ArrayList<Long>()
            for ((row, zs) in rows) for (z in zs) positions.add(key(rowX(row), z))
            val extra = fill(positions)

            val cells = ArrayList<Int>()
            for (pos in positions + extra) {
                val x = xOf(pos)
                val z = zOf(pos)
                if (x !in scanX || z !in scanZ) continue
                val cell = heightmap[column(x, z)]
                if (cell < 0) continue
                cells.add(cell)
                if (pos in extra) fillers.add(cell)
            }
            return cells
        }

        private fun rowX(row: Int) = anchorX + row * reach

        /**
         * The torch positions (z) of row [row], walking both ways from its [start][rowStart]. Without a [previous]
         * row only the row's own line needs light, otherwise the band between the two rows does.
         */
        private fun layRow(row: Int, previous: Pair<Int, IntArray>?): IntArray {
            val x = rowX(row)
            lit.fill(false)
            val band = if (previous == null) {
                x..x
            } else {
                val previousX = rowX(previous.first)
                for (z in previous.second) light(x = previousX, z = z)
                if (previousX < x) previousX + 1..x else x..previousX - 1
            }

            val torches = torchesByX[x] ?: IntArray(0)
            val start = rowStart(row, torches, previous?.second)
            val zs = IntArrayList()
            zs.add(start)
            light(x, start)
            var z = start
            while (z <= snapshot.maxZ) {
                z = next(x, z, 1, band, torches)
                zs.add(z)
                light(x, z)
            }
            z = start
            while (z >= snapshot.minZ) {
                z = next(x, z, -1, band, torches)
                zs.add(z)
                light(x, z)
            }
            return zs.toArray()
        }

        /**
         * Where row [row] starts: on the torch already standing on it closest to the anchor, otherwise halfway
         * between the two torches of the [previous] row around the anchor, so the rows stay staggered, otherwise
         * (the first row) on the lattice point next to the anchor.
         */
        private fun rowStart(row: Int, torches: IntArray, previous: IntArray?): Int {
            val anchor = anchorZ.coerceIn(snapshot.minZ, snapshot.maxZ)
            torches.minByOrNull { abs(it - anchor) }?.let { return it }
            if (previous != null) {
                val sorted = previous.sortedArray()
                for (i in 0 until sorted.size - 1) {
                    if (anchor in sorted[i]..<sorted[i + 1]) return Math.floorDiv(sorted[i] + sorted[i + 1], 2)
                }
            }
            // Lattice points in a row are twice the reach apart, every other row is shifted by the reach.
            return anchorZ + startIndex(anchorZ, snapshot.minZ, snapshot.maxZ, Math.floorMod(row, 2), 2) * reach
        }

        /** The torch after the one at ([x], [from]) in [direction]: a torch already standing in the gap, or [step]. */
        private fun next(x: Int, from: Int, direction: Int, band: IntRange, torches: IntArray): Int {
            val s = step(x, from, direction, band)
            val standing = torches.filter { direction * (it - from) in 1..s }.minByOrNull { abs(it - from) }
            return standing ?: from + direction * s
        }

        /**
         * How far (in [direction]) the torch after the one at ([x], [from]) goes: the largest gap up to twice the reach
         * that leaves no floor in [band] between the two dark, or the one leaving the least dark floor between them if
         * every gap does.
         */
        private fun step(x: Int, from: Int, direction: Int, band: IntRange): Int {
            val maxStep = 2 * reach
            coverableStamp++
            for (s in 1..maxStep) {
                for (column in litColumns(x, from + direction * s)) coverable[column] = coverableStamp
            }
            var best = maxStep
            var bestDark = Int.MAX_VALUE
            // Ties go to the larger gap.
            for (s in maxStep downTo 1) {
                val dark = darkColumns(x, from, from + direction * s, band)
                if (dark == 0) return s
                if (dark < bestDark) {
                    best = s
                    bestDark = dark
                }
            }
            return best
        }

        /**
         * Floor columns in [band] from [from] to [next] that need light and stay dark with a torch at ([x], [next]),
         * not counting the ones no candidate of this step could light.
         */
        private fun darkColumns(x: Int, from: Int, next: Int, band: IntRange): Int {
            candidateStamp++
            for (column in litColumns(x, next)) candidate[column] = candidateStamp
            var dark = 0
            for (bx in band) {
                if (bx !in snapshot.minX..snapshot.maxX) continue
                for (bz in minOf(from, next)..maxOf(from, next)) {
                    if (bz !in snapshot.minZ..snapshot.maxZ) continue
                    val column = column(bx, bz)
                    if (!needsLight[column] || lit[column] || candidate[column] == candidateStamp) continue
                    if (coverable[column] == coverableStamp) dark++
                }
            }
            return dark
        }

        private fun light(x: Int, z: Int) {
            for (column in litColumns(x, z)) lit[column] = true
        }

        /**
         * Extra torches for the dark floor in the scan area that none of the row [positions] lights, each where it
         * lights the most of it: on a row line if one there reaches it, otherwise anywhere.
         */
        private fun fill(positions: List<Long>): Set<Long> {
            val safe = BooleanArray(heightmap.size)
            for (pos in positions) for (column in safeColumns(xOf(pos), zOf(pos))) safe[column] = true
            val added = LinkedHashSet<Long>()
            for (x in scanX) {
                for (z in scanZ) {
                    val column = column(x, z)
                    if (!dark[column] || safe[column]) continue
                    val filler = bestFiller(x, z, safe, onRows = true) ?: bestFiller(x, z, safe, onRows = false) ?: continue
                    added.add(filler)
                    for (covered in safeColumns(xOf(filler), zOf(filler))) safe[covered] = true
                }
            }
            return added
        }

        /** The position in the scan area whose torch lights the floor at ([x], [z]) and the most other dark floor. */
        private fun bestFiller(x: Int, z: Int, safe: BooleanArray, onRows: Boolean): Long? {
            val target = column(x, z)
            val lightReach = request.lightReach
            var best: Long? = null
            var bestCount = 0
            for (cx in maxOf(x - lightReach, scanX.first)..minOf(x + lightReach, scanX.last)) {
                if (onRows && Math.floorMod(cx - anchorX, reach) != 0) continue
                val rest = lightReach - abs(cx - x)
                for (cz in maxOf(z - rest, scanZ.first)..minOf(z + rest, scanZ.last)) {
                    if (heightmap[column(cx, cz)] < 0) continue
                    val columns = safeColumns(cx, cz)
                    if (target !in columns) continue
                    val count = columns.count { dark[it] && !safe[it] }
                    if (count > bestCount) {
                        best = key(cx, cz)
                        bestCount = count
                    }
                }
            }
            return best
        }

        private fun needing(light: Int) = BooleanArray(heightmap.size) { column ->
            val cell = heightmap[column]
            cell >= 0 && snapshot.blockLight(cell) < light &&
                request.sphere?.contains(snapshot.xOf(cell), snapshot.yOf(cell), snapshot.zOf(cell)) != false
        }

        private fun litColumns(x: Int, z: Int) = litColumns(x, z, rowLight, rowLitCache)

        private fun safeColumns(x: Int, z: Int) = litColumns(x, z, request.minLight, safeCache)

        /** Columns whose floor a torch at ([x], [z]) lights up to [minLight]. */
        private fun litColumns(x: Int, z: Int, minLight: Int, cache: HashMap<Long, IntArray>): IntArray =
            cache.getOrPut(key(x, z)) {
                val columns = IntArrayList()
                if (x in snapshot.minX..snapshot.maxX && z in snapshot.minZ..snapshot.maxZ) {
                    val cell = heightmap[column(x, z)]
                    if (cell >= 0) {
                        spreader.spread(cell, request.emission, minLight) { reached, _ ->
                            val column = reached / snapshot.sizeY
                            if (heightmap[column] == reached) columns.add(column)
                        }
                    }
                } else {
                    // Beyond the snapshot: as on flat ground.
                    val lightReach = request.emission - minLight
                    for (dx in -lightReach..lightReach) {
                        val rest = lightReach - abs(dx)
                        for (dz in -rest..rest) {
                            val cx = x + dx
                            val cz = z + dz
                            if (cx in snapshot.minX..snapshot.maxX && cz in snapshot.minZ..snapshot.maxZ) columns.add(column(cx, cz))
                        }
                    }
                }
                columns.toArray()
            }

        private fun column(x: Int, z: Int) = (x - snapshot.minX) * sizeZ + (z - snapshot.minZ)

        private fun key(x: Int, z: Int) = x.toLong() shl 32 or (z.toLong() and 0xFFFFFFFFL)
        private fun xOf(key: Long) = (key shr 32).toInt()
        private fun zOf(key: Long) = key.toInt()

        /**
         * The index k of the lattice line `anchor + k * reach` (with k ≡ [parity] mod [modulus]) to start from: next
         * to the anchor if it lies in [low]..[high], otherwise the last one before that range on the anchor's side,
         * as everything beyond the snapshot is laid out regularly anyway.
         */
        private fun startIndex(anchor: Int, low: Int, high: Int, parity: Int, modulus: Int): Int {
            val k = when {
                anchor < low -> Math.floorDiv(low - 1 - anchor, reach)
                anchor > high -> -Math.floorDiv(anchor - high - 1, reach)
                else -> 0
            }
            if (Math.floorMod(k - parity, modulus) == 0) return k
            return if (anchor > high) k + 1 else if (anchor < low) k - 1 else k + 1
        }
    }

    /**
     * Two lattice vectors (ax, az, bx, bz) for [pattern], so that every block on flat ground is within [reach]
     * blocks (taxicab) of a lattice point.
     */
    private fun gridBasis(pattern: GridPattern, reach: Int): IntArray = when (pattern) {
        // The light diamonds of radius r tile the plane with this lattice (a perfect Lee code): 2r² + 2r + 1 blocks per torch.
        GridPattern.DIAMOND -> intArrayOf(reach, reach + 1, reach + 1, -reach)
        // Rows r apart, torches 2r apart in a row, shifted by r every other row: 2r² blocks per torch.
        GridPattern.STAGGERED -> intArrayOf(reach, reach, reach, -reach)
        // The middle of a square of side s is 2 * floor(s / 2) away from its corners.
        GridPattern.SQUARE -> {
            val side = reach - reach % 2 + 1
            intArrayOf(side, 0, 0, side)
        }
    }

    private fun spot(snapshot: LightSnapshot, cell: Int, kind: SpotKind, filler: Boolean = false) =
        Spot(snapshot.xOf(cell), snapshot.yOf(cell), snapshot.zOf(cell), kind, filler)

    private fun preview(snapshot: LightSnapshot, targets: Targets, covers: IntArray): LongArray {
        return LongArray(covers.size) {
            val cell = targets.cells[covers[it]]
            BlockPos.asLong(snapshot.xOf(cell), snapshot.yOf(cell), snapshot.zOf(cell))
        }
    }

    private class IntArrayList(initialCapacity: Int = 64) {
        private var data = IntArray(maxOf(initialCapacity, 8))
        var size = 0
            private set

        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = value
        }

        fun get(index: Int): Int = data[index]
        fun clear() {
            size = 0
        }

        fun isEmpty() = size == 0
        fun toArray(): IntArray = data.copyOf(size)
    }

    private class ByteArrayList(initialCapacity: Int = 64) {
        private var data = ByteArray(maxOf(initialCapacity, 8))
        var size = 0
            private set

        fun add(value: Byte) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = value
        }

        fun clear() {
            size = 0
        }

        fun toArray(): ByteArray = data.copyOf(size)
    }
}
