package com.hive.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONObject

class OptionsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun opt(type: String, default: String, choices: List<String> = emptyList(), min: Int = 0, max: Int = 0, systems: List<String> = emptyList()) =
        Options.Opt("k", "K", type, default, choices, min, max, systems, JSONObject())

    @Test fun boolChoiceAndIntAcceptOnlyLegalValues() {
        assertTrue(opt("bool", "0").valid("1")); assertFalse(opt("bool", "0").valid("true"))
        assertTrue(opt("choice", "a", listOf("a", "b")).valid("b")); assertFalse(opt("choice", "a", listOf("a", "b")).valid("c"))
        val i = opt("int", "1", min = 0, max = 3)
        assertTrue(i.valid("3")); assertFalse(i.valid("4")); assertFalse(i.valid("x")); assertFalse(i.valid(""))
    }

    @Test fun systemFilter() {
        assertTrue(opt("bool", "0").appliesTo("gb"))
        assertTrue(opt("bool", "0", systems = listOf("gba")).appliesTo("gba"))
        assertFalse(opt("bool", "0", systems = listOf("gba")).appliesTo("gb"))
    }

    @Test fun valuesAreStoredPerCellAndFallBackToTheDefault() {
        val options = Options(tmp.newFolder("options"))
        val declared = listOf(opt("int", "1", min = 0, max = 3))
        assertEquals("1", options.value("mgba", declared[0]))
        assertTrue(options.set("mgba", declared, "k", "2"))
        assertEquals("2", options.value("mgba", declared[0]))
        assertEquals("1", options.value("nestopia", declared[0]))
        assertFalse(options.set("mgba", declared, "k", "9")) // not legal
        assertFalse(options.set("mgba", declared, "nope", "1")) // not declared
        assertEquals("2", options.value("mgba", declared[0]))
    }

    @Test fun aSavedValueThatIsNoLongerLegalFallsBack() { // a newer cell version narrowed the range
        val options = Options(tmp.newFolder("options"))
        options.set("mgba", listOf(opt("int", "1", min = 0, max = 9)), "k", "7")
        assertEquals("1", options.value("mgba", opt("int", "1", min = 0, max = 3)))
    }

    @Test(expected = IllegalArgumentException::class) fun badCellIdIsRejected() {
        Options(tmp.newFolder("options")).set("../x", listOf(opt("bool", "0")), "k", "1")
    }
}