package de.lenox.lightoverlay

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.Level
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.block.BaseTorchBlock

/**
 * Copies the box from [minX], [minY], [minZ] to [maxX], [maxY], [maxZ] (inclusive) of [level] into a [LightSnapshot],
 * clamped to the build height. Runs on the client thread, chunk by chunk.
 */
fun LightSnapshot.Companion.take(level: Level, minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int): LightSnapshot {
    val bottom = maxOf(minY, level.minY)
    val top = maxOf(bottom, minOf(maxY, level.maxY))
    val snapshot = LightSnapshot.empty(minX, bottom, minZ, maxX - minX + 1, top - bottom + 1, maxZ - minZ + 1)
    snapshot.fill(level)
    return snapshot
}

private fun LightSnapshot.fill(level: Level) {
    val pos = BlockPos.MutableBlockPos()
    val torchList = ArrayList<Long>()
    val chunkSource = level.chunkSource

    for (cx in (minX shr 4)..(maxX shr 4)) {
        val startX = maxOf(minX, cx shl 4)
        val endX = minOf(maxX, (cx shl 4) + 15)
        for (cz in (minZ shr 4)..(maxZ shr 4)) {
            val chunk = chunkSource.getChunkNow(cx, cz) ?: continue
            val startZ = maxOf(minZ, cz shl 4)
            val endZ = minOf(maxZ, (cz shl 4) + 15)
            for (x in startX..endX) {
                for (z in startZ..endZ) {
                    pos.set(x, minY - 1, z)
                    val belowState = chunk.getBlockState(pos)
                    var floorBelow = !belowState.isAir && belowState.isFaceSturdy(level, pos, Direction.UP)
                    for (y in minY..maxY) {
                        pos.set(x, y, z)
                        val state = chunk.getBlockState(pos)
                        val cell = index(x, y, z)
                        if (state.isAir) {
                            // Air has dampening 0 (already initialized), is non-solid, and can hold a torch.
                            if (floorBelow) setFloor(cell, level.getBrightness(LightLayer.BLOCK, pos), placeable = true)
                            floorBelow = false
                            continue
                        }
                        //? if >=26.1 {
                        /*setDampening(cell, state.lightDampening)
                        *///?} else {
                        setDampening(cell, state.lightBlock)
                        //?}
                        if (floorBelow && state.getCollisionShape(level, pos).isEmpty && state.fluidState.isEmpty) {
                            setFloor(cell, level.getBrightness(LightLayer.BLOCK, pos), placeable = state.canBeReplaced())
                        }
                        if (state.block is BaseTorchBlock) torchList.add(pos.asLong())
                        floorBelow = state.isFaceSturdy(level, pos, Direction.UP)
                    }
                }
            }
        }
    }
    setTorches(torchList.toLongArray())
}
