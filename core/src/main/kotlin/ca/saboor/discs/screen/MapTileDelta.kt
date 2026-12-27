package ca.saboor.discs.screen

import java.util.Arrays

/** One rectangle in Minecraft's 128 by 128 map palette, packed row by row. */
internal data class MapTileRegion(val x: Int, val y: Int, val width: Int, val height: Int, val colors: ByteArray)

internal class MapTileDelta {
    private companion object { const val SIZE = 128 }
    private var previous: ByteArray? = null

    fun update(colors: ByteArray): MapTileRegion? {
        require(colors.size == SIZE * SIZE)
        val old = previous
        if (old == null) {
            previous = colors.copyOf()
            return MapTileRegion(0, 0, SIZE, SIZE, colors.copyOf())
        }
        val first = Arrays.mismatch(colors, old)
        if (first < 0) return null
        val minY = first / SIZE
        var maxY = SIZE - 1
        while (maxY > minY) {
            val start = maxY * SIZE
            if (!Arrays.equals(colors, start, start + SIZE, old, start, start + SIZE)) break
            maxY--
        }

        // Rows between the first and last change can only expand the two side edges.
        var minX = first % SIZE
        var maxX = minX
        for (y in minY..maxY) {
            if (minX == 0 && maxX == SIZE - 1) break
            val start = y * SIZE
            val left = Arrays.mismatch(colors, start, start + minX, old, start, start + minX)
            if (left >= 0) minX = left

            val after = start + maxX + 1
            if (Arrays.equals(colors, after, start + SIZE, old, after, start + SIZE)) continue
            var right = SIZE - 1
            while (right > maxX && colors[start + right] == old[start + right]) right--
            maxX = right
        }

        val width = maxX - minX + 1
        val height = maxY - minY + 1
        val packed = ByteArray(width * height)
        val firstByte = minY * SIZE + minX
        if (width == SIZE || height == 1) {
            colors.copyInto(packed, 0, firstByte, firstByte + packed.size)
            packed.copyInto(old, firstByte)
        } else {
            for (row in 0 until height) {
                val start = firstByte + row * SIZE
                colors.copyInto(packed, row * width, start, start + width)
                colors.copyInto(old, start, start, start + width)
            }
        }
        return MapTileRegion(minX, minY, width, height, packed)
    }
}
