package ca.saboor.discs.screen

/** Only the tiles touched by the centered picture need pixels. Edge padding stays black. */
internal class MapFrameLayout(
    val sourceWidth: Int, val sourceHeight: Int, columns: Int, rows: Int,
    limit: CompanionResolution.MapSizeLimit?
) {
    private val content = if (limit == null) CompanionResolution.Size(columns * 128, rows * 128)
        else CompanionResolution.fitWithin(sourceWidth, sourceHeight,
            minOf(columns, limit.columns) * 128, minOf(rows, limit.rows) * 128)
    private val x = (columns * 128 - content.width) / 2
    private val y = (rows * 128 - content.height) / 2
    val left = x / 128 * 128
    val top = y / 128 * 128
    val width = (x + content.width + 127) / 128 * 128 - left
    val height = (y + content.height + 127) / 128 * 128 - top
    private val padded = if (content.width == width && content.height == height) null else ByteArray(width * height * 3)

    fun contains(column: Int, row: Int) =
        column * 128 in left until left + width && row * 128 in top until top + height

    fun scale(source: ByteArray, scaler: RgbFrameScaler): ByteArray {
        val pixels = scaler.scale(source, sourceWidth, sourceHeight, content.width, content.height)
        val canvas = padded ?: return pixels
        val stride = content.width * 3
        for (row in 0 until content.height) {
            System.arraycopy(pixels, row * stride, canvas, ((y - top + row) * width + x - left) * 3, stride)
        }
        return canvas
    }
}
