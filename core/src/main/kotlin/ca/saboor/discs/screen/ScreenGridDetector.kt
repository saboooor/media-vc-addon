package ca.saboor.discs.screen

import org.bukkit.Location
import org.bukkit.block.BlockFace
import org.bukkit.entity.ItemFrame

object ScreenGridDetector {

    private data class Cell(val x: Int, val y: Int, val z: Int)

    data class DetectionResult(
        val columns: Int,
        val rows: Int,
        val facing: BlockFace,
        val orderedFrames: List<List<ItemFrame>>,
        val centerX: Double,
        val centerY: Double,
        val centerZ: Double,
    )

    class DetectionException(message: String) : Exception(message)

    fun detectGrid(corner1: ItemFrame, corner2: ItemFrame): DetectionResult {
        if (corner1.world != corner2.world) {
            throw DetectionException("Both corner item frames must be in the same world.")
        }
        val facing = corner1.facing
        if (facing != corner2.facing) {
            throw DetectionException("Both corner item frames must face the same direction (found $facing and ${corner2.facing}).")
        }

        val first = corner1.location
        val second = corner2.location
        val b1x = first.blockX
        val b1y = first.blockY
        val b1z = first.blockZ
        val b2x = second.blockX
        val b2y = second.blockY
        val b2z = second.blockZ

        val minX = minOf(b1x, b2x)
        val maxX = maxOf(b1x, b2x)
        val minY = minOf(b1y, b2y)
        val maxY = maxOf(b1y, b2y)
        val minZ = minOf(b1z, b2z)
        val maxZ = maxOf(b1z, b2z)

        when (facing) {
            BlockFace.NORTH, BlockFace.SOUTH -> {
                if (b1z != b2z) {
                    throw DetectionException("Wall item frames facing $facing must be on the same wall plane (Z mismatch).")
                }
            }
            BlockFace.EAST, BlockFace.WEST -> {
                if (b1x != b2x) {
                    throw DetectionException("Wall item frames facing $facing must be on the same wall plane (X mismatch).")
                }
            }
            BlockFace.UP, BlockFace.DOWN -> {
                if (b1y != b2y) {
                    throw DetectionException("Horizontal item frames facing $facing must be on the same level (Y mismatch).")
                }
            }
            else -> throw DetectionException("Unsupported facing direction: $facing")
        }

        val columns: Int
        val rows: Int

        when (facing) {
            BlockFace.NORTH, BlockFace.SOUTH -> {
                columns = maxX - minX + 1
                rows = maxY - minY + 1
            }
            BlockFace.EAST, BlockFace.WEST -> {
                columns = maxZ - minZ + 1
                rows = maxY - minY + 1
            }
            BlockFace.UP, BlockFace.DOWN -> {
                columns = maxX - minX + 1
                rows = maxZ - minZ + 1
            }
            else -> throw DetectionException("Unsupported facing: $facing")
        }

        if (columns <= 0 || rows <= 0) {
            throw DetectionException("Invalid screen dimensions: ${columns}x${rows}")
        }
        if (columns > 32 || rows > 32) {
            throw DetectionException("Screen dimensions exceed maximum supported size of 32x32 frames (got ${columns}x${rows}).")
        }

        val centerLocation = Location(
            corner1.world,
            (minX + maxX) / 2.0 + 0.5,
            (minY + maxY) / 2.0 + 0.5,
            (minZ + maxZ) / 2.0 + 0.5
        )

        // The API takes half-extents. Index actual occupied blocks once, since a nearby
        // frame cannot fill a gap in the selected plane or serve two tiles.
        val candidates = HashMap<Cell, ItemFrame>(columns * rows)
        val entities = corner1.world.getNearbyEntities(centerLocation,
            (maxX - minX + 1) / 2.0, (maxY - minY + 1) / 2.0, (maxZ - minZ + 1) / 2.0)
        for (frame in entities) {
            if (frame !is ItemFrame || frame.facing != facing) continue
            val location = frame.location
            val cell = Cell(location.blockX, location.blockY, location.blockZ)
            if (cell.x !in minX..maxX || cell.y !in minY..maxY || cell.z !in minZ..maxZ) continue
            if (candidates.put(cell, frame) != null) {
                throw DetectionException("Multiple item frames at block ${cell.x}, ${cell.y}, ${cell.z}.")
            }
        }

        val grid = ArrayList<List<ItemFrame>>(rows)

        for (r in 0 until rows) {
            val rowList = ArrayList<ItemFrame>(columns)
            for (c in 0 until columns) {
                val targetBlockX: Int
                val targetBlockY: Int
                val targetBlockZ: Int

                when (facing) {
                    BlockFace.SOUTH -> {
                        targetBlockX = minX + c
                        targetBlockY = maxY - r
                        targetBlockZ = b1z
                    }
                    BlockFace.NORTH -> {
                        targetBlockX = maxX - c
                        targetBlockY = maxY - r
                        targetBlockZ = b1z
                    }
                    BlockFace.EAST -> {
                        targetBlockX = b1x
                        targetBlockY = maxY - r
                        targetBlockZ = maxZ - c
                    }
                    BlockFace.WEST -> {
                        targetBlockX = b1x
                        targetBlockY = maxY - r
                        targetBlockZ = minZ + c
                    }
                    BlockFace.UP, BlockFace.DOWN -> {
                        targetBlockX = minX + c
                        targetBlockY = b1y
                        targetBlockZ = minZ + r
                    }
                    else -> throw DetectionException("Unsupported facing: $facing")
                }

                val frame = candidates[Cell(targetBlockX, targetBlockY, targetBlockZ)]
                if (frame == null) {
                    throw DetectionException("Missing item frame at column ${c + 1}, row ${r + 1} (expected around block $targetBlockX, $targetBlockY, $targetBlockZ).")
                }
                rowList.add(frame)
            }
            grid.add(rowList)
        }

        return DetectionResult(
            columns = columns,
            rows = rows,
            facing = facing,
            orderedFrames = grid,
            centerX = centerLocation.x,
            centerY = centerLocation.y,
            centerZ = centerLocation.z
        )
    }
}
