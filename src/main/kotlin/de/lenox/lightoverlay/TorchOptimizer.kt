package de.lenox.lightoverlay

import kotlin.math.abs

/**
 * Picks torch positions that light up all required dark floor (a set cover over simulated light), with as few
 * torches as possible, spread evenly, and keeping the torches of the previous plan where they still make sense.
 *
 * Targets are dark floor blocks. The *required* ones have to end up lit: the core area of the plan, and everything a
 * kept torch lights (so a kept torch never loses the floor it was planned for). The others (the halo around the core)
 * don't have to be lit, but lighting them is worth something, as they are next to be planned: that pushes torches at
 * the edge of the core outwards instead of hugging it.
 *
 * 1. **Kept torches** (the previous plan) are placed first and stay where they are.
 * 2. **Construction**: repeatedly takes the dark floor that is hardest to light well, the target whose best torch
 *    lights the least new floor (a nook, a gap between lit areas, the dead end of a tunnel), among those bordering
 *    lit floor if there are any, so the light grows out from what is already lit without leaving gaps behind. It gets
 *    the torch that lights it and the most other dark floor, packed flush against the light that is already there.
 * 3. **Reduction**: groups of 2 or 3 neighbouring torches are replaced by 1 or 2 where that still lights everything
 *    required, and torches that light nothing on their own are removed. Kept torches take part too, as saving a torch
 *    is always worth moving one.
 * 4. **Relaxation** (new torches only): every torch moves to the spot that best lights the floor it is the brightest
 *    light for (maximising the darkest of those floor blocks, then their average), as long as all of them stay lit.
 *    That spreads the torches evenly, centres them in rooms and tunnels, and leaves slack, so a torch placed a block
 *    off doesn't open a gap.
 */
object TorchOptimizer {
    /**
     * A floor block where a torch can be placed.
     *
     * @param covers ids of the dark targets a torch here would light up to at least the minimum light level, sorted
     * @param lights the light level it brings each of [covers] to
     * @param openness how open the floor around it is, in `[0, 1]`: prefers open ground over wall edges and crawlspaces
     * @param truncated whether its light reaches the edge of the snapshot, so it may light more than [covers] shows
     */
    class Candidate(
        val cell: Int,
        val x: Int,
        val y: Int,
        val z: Int,
        val covers: IntArray,
        val lights: ByteArray,
        val openness: Float,
        val truncated: Boolean
    )

    /**
     * @param candidates every position a torch could go, including the [kept] ones
     * @param targetCells the snapshot cell of every target (cell order is world order: x, then z, then y)
     * @param targetX the world x of every target, [targetY] and [targetZ] alike
     * @param coreCount targets `0 until coreCount` are the core: they have to be lit
     * @param litAdjacent per target, whether it borders floor that is already lit
     * @param neighborStart CSR offsets into [neighbors] (size `targetCount + 1`)
     * @param neighbors per target, the targets on floor next to it (where a mob could walk to)
     * @param reach how far a torch's light reaches on flat ground
     * @param anchors positions (x, y, z triples) of the light sources already standing, new torches line up with them
     * @param kept candidate indices of the torches of the previous plan
     * @param maxTorches upper bound on the torches to plan, kept ones included
     */
    class Problem(
        val candidates: List<Candidate>,
        val targetCells: IntArray,
        val targetX: IntArray,
        val targetY: IntArray,
        val targetZ: IntArray,
        val coreCount: Int,
        val litAdjacent: BooleanArray,
        val neighborStart: IntArray,
        val neighbors: IntArray,
        val minLight: Int,
        val reach: Int,
        val anchors: IntArray,
        val kept: IntArray,
        val maxTorches: Int
    ) {
        val targetCount get() = targetCells.size
    }

    /** Value of lighting a required target, and of lighting a halo target, in construction. */
    private const val REQUIRED_WEIGHT = 10
    private const val HALO_WEIGHT = 10

    /**
     * Construction score: [SCORE_SCALE] per weight unit of new floor lit, so 100 per required block. Tie-breakers:
     * per dark block lit that borders lit floor (packs torches flush), and for open floor.
     */
    private const val SCORE_SCALE = 10
    private const val CONTACT_WEIGHT = 60
    private const val OPENNESS_WEIGHT = 80

    /**
     * Construction bonus for lining up with the Lee lattice of the torches around (minus this much per block off it,
     * down to 0). On flat ground that lattice tiles the floor perfectly, and torches that each follow a neighbour
     * but pick different ones of the two mirror-image lattices leave single dark blocks where those meet.
     */
    private const val LATTICE_WEIGHT = 150

    /**
     * Construction looks ahead for the best this many torches: how well the dark floor left next to their light can
     * still be lit (in weight units, so a stranded block costs up to [STRANDED_CAP] / [REQUIRED_WEIGHT] blocks).
     */
    private const val LOOKAHEAD_OPTIONS = 6

    /**
     * Dark floor whose best torch would light less than this (weight units) is an orphan: first try to move a torch
     * up to [NUDGE_SLACK] blocks beyond the reach from it so it lights it, instead of adding a nearly useless one.
     */
    private const val ORPHAN_GAIN = 600
    private const val NUDGE_SLACK = 3
    private const val STRANDED_CAP = 1200

    /** How much the lookahead's stranded floor gain counts against a torch's own score (times [SCORE_SCALE]). */
    private const val STRANDED_WEIGHT = 2
    private const val LATTICE_FALLOFF = 75

    /** Relaxation score: darkest floor counts this much more than the average light. */
    private const val MIN_LIGHT_WEIGHT = 4f
    private const val RELAX_OPENNESS_WEIGHT = 0.6f

    /** Relaxation: value of every halo block that a move newly lights (pushes edge torches outwards). */
    private const val RELAX_HALO_WEIGHT = 0.01f
    private const val RELAX_ROUNDS = 6
    private const val EPS = 1e-4f

    /** Candidates tried as the first torch when looking for a pair. */
    private const val PAIR_FIRST_CANDIDATES = 24

    /** Upper bound on accepted reductions, to bound the runtime. */
    private const val MAX_REDUCTIONS = 64


    /** @return candidate indices of the chosen torches: the kept ones still needed, then the new ones */
    fun solve(problem: Problem): IntArray {
        if (problem.candidates.isEmpty() || problem.maxTorches <= 0) return IntArray(0)
        return Solver(problem).run()
    }

    private class Solver(p: Problem) {
        private val candidates = p.candidates
        private val targetCells = p.targetCells
        private val tx = p.targetX
        private val ty = p.targetY
        private val tz = p.targetZ
        private val targetCount = p.targetCount
        private val litAdjacent = p.litAdjacent
        private val neighborStart = p.neighborStart
        private val neighbors = p.neighbors
        private val minLight = p.minLight
        private val reach = p.reach
        private val maxTorches = p.maxTorches

        private val index = CoverIndex(candidates, targetCount)
        private val sticky = BooleanArray(candidates.size)
        private val isChosen = BooleanArray(candidates.size)
        private val chosen = ArrayList<Int>()
        private val coverCount = IntArray(targetCount)

        /** Targets that have to stay lit: the core, plus everything a kept torch lights. */
        private val required = BooleanArray(targetCount) { it < p.coreCount }

        /** Weighted dark floor each candidate would light that no chosen torch lights yet. */
        private val gain = IntArray(candidates.size)

        private val stamp = IntArray(targetCount)
        private var stampValue = 0

        /** Construction weight per target. */
        private val weights = IntArray(targetCount)

        init {
            for (k in p.kept) {
                sticky[k] = true
                for (t in candidates[k].covers) required[t] = true
            }
            for (t in 0 until targetCount) weights[t] = if (required[t]) REQUIRED_WEIGHT else HALO_WEIGHT
            for (c in candidates.indices) {
                var g = 0
                for (t in candidates[c].covers) g += weight(t)
                gain[c] = g
            }
            for (k in p.kept) add(k)
        }

        fun run(): IntArray {
            construct()
            prune()
            reduce()
            untangle()
            relax()
            prune()
            // Kept torches first, in their old order, then the new ones in world order.
            val kept = chosen.filter { sticky[it] }
            val fresh = chosen.filter { !sticky[it] }.sortedWith { a, b -> compareWorldPos(candidates[a], candidates[b]) }
            return (kept + fresh).toIntArray()
        }

        private fun weight(t: Int) = weights[t]

        // ---- Bookkeeping ----

        private fun add(c: Int) {
            isChosen[c] = true
            chosen.add(c)
            for (t in candidates[c].covers) {
                if (coverCount[t]++ == 0) {
                    val w = weight(t)
                    index.forEach(t) { other -> gain[other] -= w }
                }
            }
        }

        private fun remove(c: Int) {
            isChosen[c] = false
            chosen.remove(c)
            for (t in candidates[c].covers) {
                if (--coverCount[t] == 0) {
                    val w = weight(t)
                    index.forEach(t) { other -> gain[other] += w }
                }
            }
        }

        private fun isFrontier(t: Int): Boolean {
            if (litAdjacent[t]) return true
            for (k in neighborStart[t] until neighborStart[t + 1]) if (coverCount[neighbors[k]] > 0) return true
            return false
        }

        // ---- Construction ----

        private fun construct() {
            val frontier = IntArrayList()
            val isFrontier = BooleanArray(targetCount)
            while (chosen.size < maxTorches) {
                frontier.clear()
                var anyDark = false
                for (t in 0 until targetCount) {
                    isFrontier[t] = false
                    if (coverCount[t] > 0 || index.count(t) == 0) continue
                    if (isFrontier(t)) {
                        isFrontier[t] = true
                        if (required[t]) frontier.add(t)
                    }
                    if (required[t]) anyDark = true
                }
                if (!anyDark) return
                if (frontier.size == 0) {
                    // Nothing lit next to the dark floor: start from scratch anywhere.
                    for (t in 0 until targetCount) {
                        if (required[t] && coverCount[t] == 0 && index.count(t) > 0) frontier.add(t)
                    }
                }

                // The dark floor whose best torch lights the least: the one that is hardest to light well.
                var target = -1
                var targetBest = Int.MAX_VALUE
                for (i in 0 until frontier.size) {
                    val t = frontier[i]
                    var best = 0
                    index.forEach(t) { c -> if (!isChosen[c] && gain[c] > best) best = gain[c] }
                    if (best < targetBest || (best == targetBest && tieBreakTarget(t, target))) {
                        target = t
                        targetBest = best
                    }
                }

                // Floor that only a nearly useless torch could still light: rather move a torch next to it a bit.
                if (targetBest < ORPHAN_GAIN && nudgeOver(target)) continue

                // The torch lighting it that lights the most other dark floor, flush against the light already there,
                // and doesn't strand dark floor next to its light that only a nearly useless torch could still light.
                val options = ArrayList<LongArray>()
                index.forEach(target) { c ->
                    if (isChosen[c]) return@forEach
                    val cand = candidates[c]
                    var contact = 0
                    for (t in cand.covers) if (isFrontier[t]) contact++
                    val score = gain[c] * SCORE_SCALE + CONTACT_WEIGHT * contact +
                        (OPENNESS_WEIGHT * cand.openness).toInt() + latticeBonus(cand)
                    options.add(longArrayOf(score.toLong(), c.toLong()))
                }
                options.sortWith { a, b ->
                    if (a[0] != b[0]) b[0].compareTo(a[0]) else compareWorldPos(candidates[a[1].toInt()], candidates[b[1].toInt()])
                }
                var pick = -1
                var pickScore = Long.MIN_VALUE
                for (k in 0 until minOf(LOOKAHEAD_OPTIONS, options.size)) {
                    val c = options[k][1].toInt()
                    val score = options[k][0] + (SCORE_SCALE * STRANDED_WEIGHT).toLong() * strandedGain(c)
                    if (score > pickScore) {
                        pick = c
                        pickScore = score
                    }
                }
                if (pick < 0) return
                add(pick)
            }
        }

        private val anchorX = IntArray(p.anchors.size / 3) { p.anchors[3 * it] }
        private val anchorY = IntArray(p.anchors.size / 3) { p.anchors[3 * it + 1] }
        private val anchorZ = IntArray(p.anchors.size / 3) { p.anchors[3 * it + 2] }

        /**
         * [LATTICE_WEIGHT] minus [LATTICE_FALLOFF] per block that [c] is off the Lee lattice of the closest light
         * sources around it (chosen torches and [Problem.anchors] within lattice-neighbour distance), or of the
         * world origin if there are none, so the first torches in a dark area always line up the same way.
         */
        private fun latticeBonus(c: Candidate): Int {
            val near = 2 * reach + 3
            var best = Int.MAX_VALUE
            var any = false
            fun consider(x: Int, y: Int, z: Int) {
                if (abs(c.x - x) + abs(c.z - z) > near || abs(c.y - y) > reach) return
                any = true
                best = minOf(best, latticeOffset(c.x - x, c.z - z, reach))
            }
            for (o in chosen) consider(candidates[o].x, candidates[o].y, candidates[o].z)
            for (i in anchorX.indices) consider(anchorX[i], anchorY[i], anchorZ[i])
            if (!any) best = latticeOffset(c.x, c.z, reach)
            return maxOf(0, LATTICE_WEIGHT - LATTICE_FALLOFF * best)
        }

        /**
         * Tries to move one chosen torch close to [orphan] so that it lights the orphan too, besides all the
         * required floor that only it lit. Returns whether that worked.
         */
        private fun nudgeOver(orphan: Int): Boolean {
            val near = chosen.filter {
                val c = candidates[it]
                !(sticky[it] && c.truncated) &&
                    abs(c.x - tx[orphan]) + abs(c.y - ty[orphan]) + abs(c.z - tz[orphan]) <= reach + NUDGE_SLACK
            }.sortedWith(
                compareBy<Int> { abs(candidates[it].x - tx[orphan]) + abs(candidates[it].y - ty[orphan]) + abs(candidates[it].z - tz[orphan]) }
                    .thenComparator { a, b -> compareWorldPos(candidates[a], candidates[b]) }
            )
            for (k in near) {
                remove(k)
                val need = uncoveredRequired(intArrayOf(k))
                need.add(orphan)
                val moved = if (fitsOne(need)) findSingle(need) else -1
                if (moved >= 0) {
                    add(moved)
                    sticky[moved] = false
                    return true
                }
                add(k)
            }
            return false
        }

        /**
         * With [c] chosen, the most the best torch could still newly light for the worst-off dark floor right next
         * to its light, capped at [STRANDED_CAP]. Low means picking [c] strands that floor: lighting it later takes a
         * torch that lights hardly anything else.
         */
        private fun strandedGain(c: Int): Int {
            add(c)
            val s = ++stampValue
            var worst = STRANDED_CAP
            for (t in candidates[c].covers) {
                for (k in neighborStart[t] until neighborStart[t + 1]) {
                    val r = neighbors[k]
                    if (stamp[r] == s || coverCount[r] > 0 || index.count(r) == 0) continue
                    stamp[r] = s
                    var best = 0
                    index.forEach(r) { o -> if (!isChosen[o] && gain[o] > best) best = gain[o] }
                    if (best < worst) worst = best
                }
            }
            remove(c)
            return worst
        }

        /** Whether target [a] goes before [b] among equally hard ones: fewer candidates, then world order. */
        private fun tieBreakTarget(a: Int, b: Int): Boolean {
            if (b < 0) return true
            val da = index.count(a)
            val db = index.count(b)
            if (da != db) return da < db
            return targetCells[a] < targetCells[b]
        }

        // ---- Reduction ----

        /** Removes torches that light no required floor on their own (the emptiest first). */
        private fun prune() {
            val order = chosen.sortedWith(
                compareBy<Int> { uniqueRequired(it) }.thenBy { if (sticky[it]) 1 else 0 }
                    .thenComparator { a, b -> compareWorldPos(candidates[a], candidates[b]) }
            )
            for (c in order) {
                if (sticky[c] && candidates[c].truncated) continue
                if (uniqueRequired(c) == 0) remove(c)
            }
        }

        private fun uniqueRequired(c: Int): Int {
            var n = 0
            for (t in candidates[c].covers) if (required[t] && coverCount[t] == 1) n++
            return n
        }

        /**
         * Replaces 2 neighbouring torches by 1, or 3 by 2, wherever the replacement still lights all the required
         * floor they lit and doesn't give up much more halo than a torch is worth.
         */
        private fun reduce() {
            val reachable = 2 * reach + 2
            var accepted = 0
            var improved = true
            while (improved && accepted < MAX_REDUCTIONS && chosen.size > 1) {
                improved = false
                val order = chosen.sortedWith { a, b -> compareWorldPos(candidates[a], candidates[b]) }
                outer@ for (f in order) {
                    if (!isChosen[f] || (sticky[f] && candidates[f].truncated)) continue
                    val fc = candidates[f]
                    val near = chosen.filter {
                        it != f && !(sticky[it] && candidates[it].truncated) && distance(fc, candidates[it]) <= reachable
                    }.sortedWith(
                        compareBy<Int> { distance(fc, candidates[it]) }
                            .thenComparator { a, b -> compareWorldPos(candidates[a], candidates[b]) }
                    )
                    if (near.isEmpty()) continue
                    // 2 -> 1 with the closest neighbours first, then 3 -> 2.
                    for (j in near.take(4)) {
                        if (tryReplace(intArrayOf(f, j))) {
                            accepted++
                            improved = true
                            break@outer
                        }
                    }
                    val three = near.take(4)
                    for (a in three.indices) for (b in a + 1 until three.size) {
                        if (tryReplace(intArrayOf(f, three[a], three[b]))) {
                            accepted++
                            improved = true
                            break@outer
                        }
                    }
                }
            }
        }

        /** Tries to replace [group] by one torch fewer. Leaves everything as it was if that doesn't work. */
        private fun tryReplace(group: IntArray): Boolean {
            val worth = torchWorth()
            val haloBefore = haloOnlyLitBy(group)
            for (c in group) remove(c)
            val lost = uncoveredRequired(group)
            val replacement: IntArray? = when {
                lost.size == 0 -> IntArray(0)
                group.size == 2 -> if (fitsOne(lost)) findSingle(lost).takeIf { it >= 0 }?.let { intArrayOf(it) } else null
                else -> findPair(lost)
            }
            if (replacement != null) {
                for (c in replacement) add(c)
                val haloAfter = haloLitBy(replacement)
                val saved = group.size - replacement.size
                if (haloBefore - haloAfter <= saved * worth) return true
                for (c in replacement) remove(c)
            }
            for (c in group) add(c)
            return false
        }

        /**
         * Whether [need] could fit under one torch at all: a torch lights at most [reach] blocks away (taxicab), so
         * in the rotated coordinates x + z and x - z the targets must span at most twice that.
         */
        private fun fitsOne(need: IntArrayList): Boolean {
            var minU = Int.MAX_VALUE
            var maxU = Int.MIN_VALUE
            var minV = Int.MAX_VALUE
            var maxV = Int.MIN_VALUE
            var minY = Int.MAX_VALUE
            var maxY = Int.MIN_VALUE
            for (i in 0 until need.size) {
                val t = need[i]
                val u = tx[t] + tz[t]
                val v = tx[t] - tz[t]
                if (u < minU) minU = u
                if (u > maxU) maxU = u
                if (v < minV) minV = v
                if (v > maxV) maxV = v
                if (ty[t] < minY) minY = ty[t]
                if (ty[t] > maxY) maxY = ty[t]
            }
            val span = 2 * reach
            return maxU - minU <= span && maxV - minV <= span && maxY - minY <= span
        }

        /** About half the floor a torch lights here on average: the halo worth giving up to save a torch. */
        private fun torchWorth(): Int {
            if (chosen.isEmpty()) return 0
            var sum = 0
            for (c in chosen) sum += candidates[c].covers.size
            return sum / chosen.size / 2
        }

        /** Halo targets lit by [group] and no other chosen torch. */
        private fun haloOnlyLitBy(group: IntArray): Int {
            val s = ++stampValue
            var n = 0
            for (c in group) for (t in candidates[c].covers) {
                if (required[t] || stamp[t] == s) continue
                stamp[t] = s
                var others = coverCount[t]
                for (g in group) if (covers(g, t)) others--
                if (others == 0) n++
            }
            return n
        }

        /** Halo targets lit by [group] and no other chosen torch, with [group] chosen. */
        private fun haloLitBy(group: IntArray): Int = haloOnlyLitBy(group)

        private fun covers(c: Int, t: Int): Boolean = candidates[c].covers.binarySearch(t) >= 0

        private fun uncoveredRequired(group: IntArray): IntArrayList {
            val out = IntArrayList()
            val s = ++stampValue
            for (c in group) for (t in candidates[c].covers) {
                if (required[t] && coverCount[t] == 0 && stamp[t] != s) {
                    stamp[t] = s
                    out.add(t)
                }
            }
            return out
        }

        /** The best candidate (not chosen) that lights every target in [need], or -1. */
        private fun findSingle(need: IntArrayList): Int {
            val s = ++stampValue
            var rarest = -1
            for (i in 0 until need.size) {
                val t = need[i]
                stamp[t] = s
                if (rarest < 0 || index.count(t) < index.count(rarest)) rarest = t
            }
            if (rarest < 0) return -1
            var best = -1
            var bestScore = Float.NEGATIVE_INFINITY
            index.forEach(rarest) { c ->
                if (isChosen[c]) return@forEach
                val cand = candidates[c]
                if (cand.covers.size < need.size) return@forEach
                var matched = 0
                var minL = 15
                var newHalo = 0
                for (k in cand.covers.indices) {
                    val t = cand.covers[k]
                    if (stamp[t] == s) {
                        matched++
                        val l = cand.lights[k].toInt()
                        if (l < minL) minL = l
                    } else if (coverCount[t] == 0) {
                        newHalo++
                    }
                }
                if (matched != need.size) return@forEach
                val score = newHalo * HALO_WEIGHT / 10f + minL * 2f + cand.openness
                if (best < 0 || score > bestScore + EPS || (score > bestScore - EPS && compareWorldPos(cand, candidates[best]) < 0)) {
                    best = c
                    bestScore = score
                }
            }
            return best
        }

        /**
         * Two candidates that together light every target in [need] (or one, if it can alone and [allowSingle]), the
         * best by [score] (called with both added), or null.
         */
        private fun findPair(
            need: IntArrayList,
            allowSingle: Boolean = true,
            score: (Int, Int) -> Float = ::pairScore
        ): IntArray? {
            if (allowSingle && fitsOne(need)) {
                val single = findSingle(need)
                if (single >= 0) return intArrayOf(single)
            }

            var anchor = -1
            for (i in 0 until need.size) {
                val t = need[i]
                if (anchor < 0 || index.count(t) < index.count(anchor) ||
                    (index.count(t) == index.count(anchor) && targetCells[t] < targetCells[anchor])
                ) anchor = t
            }
            if (anchor < 0 || index.count(anchor) == 0) return null

            // The candidates lighting the anchor that light the most of what is needed.
            val s = ++stampValue
            for (i in 0 until need.size) stamp[need[i]] = s
            val firsts = ArrayList<Pair<Int, Int>>()
            index.forEach(anchor) { c ->
                if (isChosen[c]) return@forEach
                var hits = 0
                for (t in candidates[c].covers) if (stamp[t] == s) hits++
                firsts.add(c to hits)
            }
            firsts.sortWith(compareByDescending<Pair<Int, Int>> { it.second }
                .thenComparator { a, b -> compareWorldPos(candidates[a.first], candidates[b.first]) })

            var best: IntArray? = null
            var bestScore = Float.NEGATIVE_INFINITY
            val rest = IntArrayList()
            for ((first, _) in firsts.take(PAIR_FIRST_CANDIDATES)) {
                add(first)
                rest.clear()
                for (i in 0 until need.size) if (coverCount[need[i]] == 0) rest.add(need[i])
                val second = if (fitsOne(rest)) findSingle(rest) else -1
                if (second >= 0) {
                    add(second)
                    val value = score(first, second)
                    remove(second)
                    if (value > bestScore + EPS) {
                        best = intArrayOf(first, second)
                        bestScore = value
                    }
                }
                remove(first)
            }
            return best
        }

        /** Taxicab distance from [c] to the closest other chosen torch, at most [cap]. */
        private fun spacing(c: Int, cap: Int): Int {
            val cand = candidates[c]
            var best = cap
            for (o in chosen) if (o != c) best = minOf(best, distance(cand, candidates[o]))
            return best
        }

        /**
         * New torches cramped next to another one (closer than [clump]) are moved apart together with a new neighbour:
         * the two are replaced by the pair lighting the same required floor that is spread the most.
         */
        private fun untangle() {
            val clump = maxOf(4, reach / 2)
            val cap = 2 * reach + 2
            var accepted = 0
            var changed = true
            while (changed && accepted < MAX_REDUCTIONS) {
                changed = false
                val cramped = chosen.filter { !sticky[it] && spacing(it, cap) < clump }
                    .sortedWith(compareBy<Int> { spacing(it, cap) }.thenComparator { a, b -> compareWorldPos(candidates[a], candidates[b]) })
                outer@ for (a in cramped) {
                    if (!isChosen[a]) continue
                    val ca = candidates[a]
                    val partners = chosen.filter { it != a && !sticky[it] && distance(ca, candidates[it]) <= cap }
                        .sortedWith(compareBy<Int> { distance(ca, candidates[it]) }.thenComparator { x, y -> compareWorldPos(candidates[x], candidates[y]) })
                    for (b in partners.take(4)) {
                        val before = minOf(spacing(a, cap), spacing(b, cap))
                        val haloBefore = haloOnlyLitBy(intArrayOf(a, b))
                        remove(a)
                        remove(b)
                        val lost = uncoveredRequired(intArrayOf(a, b))
                        val pair = if (lost.size == 0) null else findPair(lost, allowSingle = false) { x, y ->
                            minOf(spacing(x, cap), spacing(y, cap)) + pairScore(x, y) * 1e-3f
                        }
                        if (pair != null) {
                            for (c in pair) add(c)
                            val after = minOf(spacing(pair[0], cap), spacing(pair[1], cap))
                            if (after >= before + 2 && haloLitBy(pair) >= haloBefore - torchWorth()) {
                                accepted++
                                changed = true
                                break@outer
                            }
                            for (c in pair) remove(c)
                        }
                        add(a)
                        add(b)
                    }
                }
            }
        }

        /** How good a pair just added is: halo it lights, how far apart the two are (up to the reach). */
        private fun pairScore(a: Int, b: Int): Float {
            val halo = haloLitBy(intArrayOf(a, b))
            val apart = minOf(distance(candidates[a], candidates[b]), 2 * reach)
            return halo * HALO_WEIGHT / 10f + apart * 0.5f + candidates[a].openness + candidates[b].openness
        }

        // ---- Relaxation ----

        /** Per target: the brightest and second brightest light from chosen torches, and which torch is brightest. */
        private val best1 = IntArray(targetCount)
        private val best2 = IntArray(targetCount)
        private val owner = IntArray(targetCount)

        private fun computeBest() {
            best1.fill(0)
            best2.fill(0)
            owner.fill(-1)
            for (c in chosen) {
                val cand = candidates[c]
                for (k in cand.covers.indices) {
                    val t = cand.covers[k]
                    val l = cand.lights[k].toInt()
                    if (l > best1[t] || (l == best1[t] && owner[t] >= 0 && c < owner[t])) {
                        if (owner[t] != c) best2[t] = best1[t]
                        best1[t] = l
                        owner[t] = c
                    } else if (l > best2[t]) {
                        best2[t] = l
                    }
                }
            }
        }

        private fun relax() {
            val lightOf = IntArray(targetCount)
            val lightStamp = IntArray(targetCount)
            var lightStampValue = 0
            val assigned = IntArrayList()
            for (round in 0 until RELAX_ROUNDS) {
                var moved = false
                val order = chosen.filter { !sticky[it] }.sortedWith { a, b -> compareWorldPos(candidates[a], candidates[b]) }
                for (c in order) {
                    if (!isChosen[c]) continue
                    computeBest()
                    // The floor this torch is the brightest light for, and the light it'd get from the others.
                    assigned.clear()
                    var rarest = -1
                    val cand = candidates[c]
                    for (k in cand.covers.indices) {
                        val t = cand.covers[k]
                        if (owner[t] != c || cand.lights[k] <= best2[t]) continue
                        assigned.add(t)
                        if (best2[t] < minLight && (rarest < 0 || index.count(t) < index.count(rarest))) rarest = t
                    }
                    if (rarest < 0) continue

                    fun score(option: Candidate): Float {
                        val ls = ++lightStampValue
                        for (k in option.covers.indices) {
                            val t = option.covers[k]
                            lightStamp[t] = ls
                            lightOf[t] = option.lights[k].toInt()
                        }
                        var minEff = 15
                        var sum = 0
                        for (i in 0 until assigned.size) {
                            val t = assigned[i]
                            val l = if (lightStamp[t] == ls) lightOf[t] else 0
                            val eff = maxOf(l, best2[t])
                            if (eff < minLight) return Float.NEGATIVE_INFINITY
                            if (eff < minEff) minEff = eff
                            sum += eff
                        }
                        var newHalo = 0
                        for (t in option.covers) if (!required[t] && best1[t] == 0) newHalo++
                        return MIN_LIGHT_WEIGHT * minEff + sum.toFloat() / assigned.size +
                            RELAX_OPENNESS_WEIGHT * option.openness + RELAX_HALO_WEIGHT * newHalo
                    }

                    val current = score(cand)
                    var best = c
                    var bestScore = current
                    index.forEach(rarest) { o ->
                        if (isChosen[o]) return@forEach
                        val option = candidates[o]
                        val s = score(option)
                        if (s > bestScore + EPS || (s > bestScore - EPS && best != c && compareWorldPos(option, candidates[best]) < 0)) {
                            best = o
                            bestScore = s
                        }
                    }
                    if (best != c && bestScore > current + EPS) {
                        remove(c)
                        add(best)
                        moved = true
                    }
                }
                if (!moved) break
            }
        }
    }

    /**
     * Taxicab distance from (dx, dz) to the closest point of the Lee lattice spanned by (r, r + 1) and (r + 1, -r)
     * for reach r. Its diamonds of radius r tile the plane without gaps or overlap (2r² + 2r + 1 blocks each).
     */
    internal fun latticeOffset(dx: Int, dz: Int, reach: Int): Int {
        val r = reach.toLong()
        val det = (2 * r * r + 2 * r + 1).toDouble()
        val u = (r * dx + (r + 1) * dz) / det
        val v = ((r + 1) * dx - r * dz) / det
        val u0 = kotlin.math.floor(u).toLong()
        val v0 = kotlin.math.floor(v).toLong()
        var best = Long.MAX_VALUE
        for (i in u0..u0 + 1) for (j in v0..v0 + 1) {
            val px = i * r + j * (r + 1)
            val pz = i * (r + 1) - j * r
            best = minOf(best, abs(dx - px) + abs(dz - pz))
        }
        return best.toInt()
    }

    private fun distance(a: Candidate, b: Candidate): Int = abs(a.x - b.x) + abs(a.y - b.y) + abs(a.z - b.z)

    private fun compareWorldPos(a: Candidate, b: Candidate): Int {
        if (a.x != b.x) return a.x.compareTo(b.x)
        if (a.z != b.z) return a.z.compareTo(b.z)
        return a.y.compareTo(b.y)
    }

    /** Flat CSR mapping from each target id to the candidate indices that light it. */
    private class CoverIndex(candidates: List<Candidate>, targetCount: Int) {
        private val start = IntArray(targetCount + 1)
        private val entries: IntArray

        init {
            for (candidate in candidates) for (target in candidate.covers) start[target + 1]++
            for (target in 0 until targetCount) start[target + 1] += start[target]
            entries = IntArray(start[targetCount])
            val fill = start.copyOf(targetCount)
            candidates.forEachIndexed { i, candidate ->
                for (target in candidate.covers) entries[fill[target]++] = i
            }
        }

        fun count(target: Int): Int = start[target + 1] - start[target]

        inline fun forEach(target: Int, action: (Int) -> Unit) {
            for (k in start[target] until start[target + 1]) action(entries[k])
        }
    }

    private class IntArrayList(initialCapacity: Int = 64) {
        private var data = IntArray(initialCapacity)
        var size = 0
            private set

        fun add(value: Int) {
            if (size == data.size) data = data.copyOf(size * 2)
            data[size++] = value
        }

        operator fun get(i: Int): Int = data[i]

        fun clear() {
            size = 0
        }
    }
}
