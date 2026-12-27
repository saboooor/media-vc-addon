package ca.saboor.discs

import ca.saboor.discs.visualizer.LightBlock
import java.lang.reflect.Proxy
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.data.BlockData
import org.bukkit.block.data.Lightable
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LightBlockTest {
    private fun data(material: Material): BlockData = Proxy.newProxyInstance(
        BlockData::class.java.classLoader, arrayOf(BlockData::class.java)
    ) { self, method, args -> when (method.name) {
        "getMaterial" -> material
        "clone" -> self
        "equals" -> self === args!![0]
        "hashCode" -> System.identityHashCode(self)
        else -> null
    } } as BlockData

    private class Fixture(var data: BlockData, val state: org.bukkit.block.TileState? = null) {
        var writes = 0
        val block = Proxy.newProxyInstance(Block::class.java.classLoader, arrayOf(Block::class.java)) { self, method, args ->
            when (method.name) {
                "hashCode" -> System.identityHashCode(self)
                "equals" -> self === args!![0]
                "getState" -> state
                "getType" -> data.material
                "getBlockData" -> data
                "setBlockData" -> { data = args!![0] as BlockData; writes++; null }
                else -> null
            }
        } as Block
    }

    @Test fun `a banner cycling back to its original color restores its pattern once`() {
        var restored = 0
        val state = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(org.bukkit.block.TileState::class.java)) { _, method, _ ->
            check(method.name == "update")
            restored++
            true
        } as org.bukkit.block.TileState
        val original = data(Material.RED_BANNER)
        val fixture = Fixture(original, state)
        LightBlock.update(fixture.block, original, true, colorStep = 1, colorResolver = ::data)
        assertEquals(Material.ORANGE_BANNER, fixture.data.material)
        assertEquals(0, restored)
        LightBlock.update(fixture.block, original, true, colorStep = 0, colorResolver = ::data)
        assertEquals(Material.RED_BANNER, fixture.data.material)
        assertEquals(1, restored)
        LightBlock.restore(fixture.block, original)
        assertEquals(1, restored)
    }

    @Test fun `a darkened glowstone restores its original data on release`() {
        val original = data(Material.GLOWSTONE)
        val fixture = Fixture(data(Material.BLACK_CONCRETE))
        LightBlock.restore(fixture.block, original)
        assertSame(original, fixture.data)
        assertEquals(1, fixture.writes)
        LightBlock.restore(fixture.block, original)
        assertEquals(1, fixture.writes)
    }

    @Test fun `lighting an off block restores the original material`() {
        val original = data(Material.SHROOMLIGHT)
        val fixture = Fixture(data(Material.BLACK_CONCRETE))
        LightBlock.update(fixture.block, original, true)
        assertSame(original, fixture.data)
    }

    @Test fun `replaced blocks are not overwritten by playback or cleanup`() {
        val fixture = Fixture(data(Material.DIAMOND_BLOCK))
        val original = data(Material.GLOWSTONE)
        LightBlock.update(fixture.block, original, true)
        LightBlock.restore(fixture.block, original)
        assertEquals(0, fixture.writes)
    }

    @Test fun `legacy solid emitters are accepted but ordinary blocks are not`() {
        assertTrue(LightBlock.supports(data(Material.REDSTONE_BLOCK)))
        assertTrue(LightBlock.supports(data(Material.BEACON)))
        assertTrue(LightBlock.supports(data(Material.GLOWSTONE)))
        assertTrue(LightBlock.supports(data(Material.SHROOMLIGHT)))
        assertTrue(LightBlock.supports(data(Material.WHITE_WOOL)))
        assertTrue(LightBlock.supports(data(Material.CYAN_WOOL)))
        assertFalse(LightBlock.supports(data(Material.STONE)))
        assertFalse(LightBlock.supports(data(Material.TORCH)))
    }

    @Test fun `wool blocks cycle colors when lit turn black wool when off and restore original wool color`() {
        val original = data(Material.WHITE_WOOL)
        val fixture = Fixture(original)
        val resolver: (Material) -> BlockData = { mat -> data(mat) }

        // Turn on at step 0 -> RED_WOOL
        LightBlock.update(fixture.block, original, true, colorStep = 0, colorResolver = resolver)
        assertEquals(Material.RED_WOOL, fixture.data.material)
        assertTrue(LightBlock.matches(fixture.block, original))

        // Turn on at step 4 -> CYAN_WOOL
        LightBlock.update(fixture.block, original, true, colorStep = 4, colorResolver = resolver)
        assertEquals(Material.CYAN_WOOL, fixture.data.material)
        assertTrue(LightBlock.matches(fixture.block, original))

        // Turn off -> BLACK_WOOL
        LightBlock.update(fixture.block, original, false, colorStep = 4, colorResolver = resolver)
        assertEquals(Material.BLACK_WOOL, fixture.data.material)
        assertTrue(LightBlock.matches(fixture.block, original))

        // Restore -> WHITE_WOOL
        LightBlock.restore(fixture.block, original)
        assertSame(original, fixture.data)
    }

    @Test fun `concrete powder stained glass terracotta carpets banners and candles are supported and cycle colors`() {
        val cases = listOf(
            Triple(Material.WHITE_CONCRETE, Material.RED_CONCRETE, Material.BLACK_CONCRETE),
            Triple(Material.WHITE_CONCRETE_POWDER, Material.RED_CONCRETE_POWDER, Material.BLACK_CONCRETE_POWDER),
            Triple(Material.WHITE_STAINED_GLASS, Material.RED_STAINED_GLASS, Material.BLACK_STAINED_GLASS),
            Triple(Material.WHITE_STAINED_GLASS_PANE, Material.RED_STAINED_GLASS_PANE, Material.BLACK_STAINED_GLASS_PANE),
            Triple(Material.WHITE_TERRACOTTA, Material.RED_TERRACOTTA, Material.BLACK_TERRACOTTA),
            Triple(Material.WHITE_GLAZED_TERRACOTTA, Material.RED_GLAZED_TERRACOTTA, Material.BLACK_GLAZED_TERRACOTTA),
            Triple(Material.WHITE_CARPET, Material.RED_CARPET, Material.BLACK_CARPET),
            Triple(Material.WHITE_BANNER, Material.RED_BANNER, Material.BLACK_BANNER),
            Triple(Material.WHITE_WALL_BANNER, Material.RED_WALL_BANNER, Material.BLACK_WALL_BANNER),
        )
        val resolver: (Material) -> BlockData = { mat -> data(mat) }
        for ((origMat, redMat, blackMat) in cases) {
            val original = data(origMat)
            assertTrue(LightBlock.supports(original), "Expected $origMat to be supported")
            val fixture = Fixture(original)
            LightBlock.update(fixture.block, original, true, colorStep = 0, colorResolver = resolver)
            assertEquals(redMat, fixture.data.material, "Expected $origMat step 0 -> $redMat")
            assertTrue(LightBlock.matches(fixture.block, original))
            LightBlock.update(fixture.block, original, false, colorStep = 0, colorResolver = resolver)
            assertEquals(blackMat, fixture.data.material, "Expected $origMat off -> $blackMat")
            assertTrue(LightBlock.matches(fixture.block, original))
            LightBlock.restore(fixture.block, original)
            assertSame(original, fixture.data, "Expected $origMat restore")
        }
        assertFalse(LightBlock.supports(data(Material.TERRACOTTA)))
        Material.values().firstOrNull { it.name == "CANDLE" }?.let { assertTrue(LightBlock.supports(data(it))) }
        Material.values().firstOrNull { it.name == "WHITE_CANDLE" }?.let { assertTrue(LightBlock.supports(data(it))) }
        Material.values().firstOrNull { it.name == "MOSS_CARPET" }?.let { assertFalse(LightBlock.supports(data(it))) }
    }
}
