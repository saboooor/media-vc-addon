package ca.saboor.discs.command.subcommand

import ca.saboor.discs.command.subcommand.HologramRequest.Action
import ca.saboor.discs.event.HologramOffset
import ca.saboor.discs.event.HologramVisibility
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class HologramRequestTest {
    private fun parse(vararg args: String) = HologramRequest.parse(arrayOf("hologram", *args))

    @Test fun `legacy commands target the main display and queue editing is explicit`() {
        assertEquals(HologramRequest(false, Action.EDIT), parse())
        assertEquals(parse(), parse("main", "edit"))
        assertEquals(HologramRequest(true, Action.EDIT), parse("QUEUE"))
        for (name in listOf("done", "gui", "status", "reset", "show", "hide")) {
            assertEquals(parse(name), parse("main", name))
            assertEquals(parse(name)!!.copy(queue = true), parse("queue", name))
        }
    }

    @Test fun `visibility changes only the selected display`() {
        val both = HologramVisibility()
        val mainOnly = parse("queue", "hide")!!.visibility(both)
        assertEquals(HologramVisibility(main = true, queue = false), mainOnly)
        val neither = parse("hide")!!.visibility(mainOnly)
        assertEquals(HologramVisibility(main = false, queue = false), neither)
        assertEquals(HologramVisibility(main = false, queue = true), parse("queue", "show")!!.visibility(neither))
    }

    @Test fun `move is relative and exact offsets replace the selected position`() {
        val current = HologramOffset(1.0, 2.0, 3.0)
        assertEquals(current.copy(y = 2.25), parse("move", "up")!!.destination(current))
        assertEquals(current.copy(z = 2.5), parse("queue", "move", "north", "0.5")!!.destination(current))
        assertEquals(current.copy(x = -1.0), parse("QUEUE", "MOVE", "WEST", "2")!!.destination(current))
        assertEquals(HologramOffset(-24.0, 0.0, 24.0), parse("queue", "offset", "-24", "0", "24")!!.destination(current))
        assertNull(parse("move", "east", "24")!!.destination(current))
        assertNull(parse("offset", "0", "-25", "0")!!.destination(current))
    }

    @Test fun `invalid coordinates never silently turn into a default move`() {
        for (amount in listOf("wrong", "NaN", "Infinity", "-Infinity", "1e500")) {
            assertNull(parse("queue", "move", "up", amount))
            assertNull(parse("offset", amount, "0", "0"))
        }
        assertNull(parse("move"))
        assertNull(parse("move", "sideways"))
        assertNull(parse("queue", "offset", "1", "2"))
        assertNull(parse("main", "hide", "extra"))
    }

    @Test fun `completions work before and after an explicit display selector`() {
        fun suggest(vararg args: String) = HologramRequest.suggestions(arrayOf("hologram", *args))
        assertEquals(listOf("queue"), suggest("q"))
        assertEquals(listOf("status"), suggest("QUEUE", "st"))
        assertEquals(listOf("north"), suggest("move", "n"))
        assertEquals(listOf("west"), suggest("queue", "move", "w"))
        assertTrue(suggest("queue", "offset", "").isEmpty())
    }
}
