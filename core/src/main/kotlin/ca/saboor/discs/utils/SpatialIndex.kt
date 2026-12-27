package ca.saboor.discs.utils

import kotlin.math.floor

/** Small immutable position entries, indexed by world and horizontal cell. */
internal class SpatialIndex<K, V>(private val cellSize: Int = 32) {
    private data class Cell(val world: String, val x: Int, val z: Int)
    private data class Entry<V>(val cell: Cell, val x: Double, val y: Double, val z: Double, val value: V) {
        fun within(x: Double, y: Double, z: Double, radiusSquared: Double): Boolean {
            val dx = this.x - x
            val dy = this.y - y
            val dz = this.z - z
            return dx * dx + dy * dy + dz * dz <= radiusSquared
        }
    }
    private val entries = HashMap<K, Entry<V>>()
    private val cells = HashMap<Cell, MutableMap<K, Entry<V>>>()
    private fun cell(value: Double) = floor(value / cellSize).toInt()

    @Synchronized fun put(key: K, world: String, x: Double, y: Double, z: Double, value: V) {
        val previous = entries[key]?.cell
        val cx = cell(x)
        val cz = cell(z)
        val target = if (previous != null && previous.world == world && previous.x == cx && previous.z == cz) {
            previous
        } else {
            if (previous != null) remove(key)
            Cell(world, cx, cz)
        }
        val entry = Entry(target, x, y, z, value)
        entries[key] = entry
        cells.getOrPut(entry.cell) { HashMap() }[key] = entry
    }
    @Synchronized fun remove(key: K) {
        val old = entries.remove(key) ?: return
        cells[old.cell]?.let { bucket -> if (bucket.apply { remove(key) }.isEmpty()) cells.remove(old.cell) }
    }
    @Synchronized fun nearby(world: String, x: Double, y: Double, z: Double, range: Double): List<V> {
        val result = ArrayList<V>()
        visit(world, x, y, z, range) { result.add(it) }
        return result
    }

    @Synchronized fun hasNearby(world: String, x: Double, y: Double, z: Double, range: Double): Boolean {
        visit(world, x, y, z, range) { return true }
        return false
    }

    private inline fun visit(world: String, x: Double, y: Double, z: Double, range: Double, found: (V) -> Unit) {
        if (entries.isEmpty() || range < 0.0 || range.isNaN()) return
        val radiusSquared = range * range
        val minX = cell(x - range)
        val maxX = cell(x + range)
        val minZ = cell(z - range)
        val maxZ = cell(z + range)
        // For sparse worlds a full scan costs less than looking up every empty cell.
        // Divide instead of multiplying the spans so extreme ranges cannot overflow.
        val width = maxX.toLong() - minX + 1
        val depth = maxZ.toLong() - minZ + 1
        if (width > entries.size / depth) {
            for (entry in entries.values) {
                if (entry.cell.world == world && entry.within(x, y, z, radiusSquared)) found(entry.value)
            }
            return
        }
        for (cx in minX..maxX) for (cz in minZ..maxZ) {
            val bucket = cells[Cell(world, cx, cz)] ?: continue
            for (entry in bucket.values) {
                if (entry.within(x, y, z, radiusSquared)) found(entry.value)
            }
        }
    }

    @Synchronized fun clear() { entries.clear(); cells.clear() }
}
