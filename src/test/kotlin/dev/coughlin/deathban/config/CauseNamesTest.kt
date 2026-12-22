package dev.coughlin.deathban.config

import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CauseNamesTest {
    @TempDir
    lateinit var tempDir: File

    private fun messages(yaml: String) = Messages(File(tempDir, "messages.yml").apply { writeText(yaml) })

    @Test
    fun `names are looked up by short or namespaced damage type`() {
        val messages =
            messages(
                "death-causes:\n  names:\n    out_of_world: the void\n    mypack:spikes: spikes\n    lava: ''\n",
            )
        assertEquals("the void", messages.causeName("minecraft:out_of_world"))
        assertEquals("spikes", messages.causeName("mypack:spikes"))
        // An empty name is no name.
        assertNull(messages.causeName("minecraft:lava"))
        assertNull(messages.causeName("minecraft:fall"))
        assertNull(messages.causeName(null))
        assertEquals(setOf("out_of_world", "mypack:spikes", "lava"), messages.causeNameKeys())
    }

    @Test
    fun `without a name the recorded cause is shown in lower case, as the webhook always did`() {
        val messages = messages("")
        assertEquals("fire tick", messages.causeText("FIRE_TICK", "minecraft:on_fire"))
        assertEquals("unknown", messages.causeText("UNKNOWN", null))
        assertTrue(messages.causeNameKeys().isEmpty())
    }

    @Test
    fun `the ignored message has a shipped default`() {
        val message = messages("").getCauseIgnored("the void")!!
        assertEquals("[DeathBan] That death (the void) did not count.", PlainTextComponentSerializer.plainText().serialize(message))
        assertNull(messages("death-causes:\n  ignored: ''\n").getCauseIgnored("x"))
    }

    @Test
    fun `names match regardless of case or minecraft namespace prefix`() {
        val file =
            File(tempDir, "messages.yml").apply {
                writeText(
                    """
                    death-causes:
                      names:
                        OUT_OF_WORLD: the void
                        minecraft:fall: a long drop
                        MyPack:Spikes: spikes
                    """.trimIndent() + "\n",
                )
            }
        val messages = Messages(file)

        assertEquals("the void", messages.causeName("minecraft:out_of_world"))
        assertEquals("the void", messages.causeName("out_of_world"))
        assertEquals("a long drop", messages.causeName("fall"))
        assertEquals("a long drop", messages.causeName("Minecraft:FALL"))
        assertEquals("spikes", messages.causeName("mypack:spikes"))
        assertNull(messages.causeName("   "))

        file.writeText("death-causes:\n  names:\n    out_of_world: the abyss\n")
        messages.reload()
        assertEquals("the abyss", messages.causeName("minecraft:out_of_world"))
        assertNull(messages.causeName("minecraft:fall"))
    }
}
