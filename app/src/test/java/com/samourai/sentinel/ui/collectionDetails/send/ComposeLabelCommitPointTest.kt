package com.samourai.sentinel.ui.collectionDetails.send

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #729 (#644 follow-up): the finalize hook for a compose label, pinned
 * where the behavioural tests cannot reach: the Broadcast screen is an
 * activity, so the guard that its hook fires only on a successful
 * broadcast, and that nothing else writes address labels on the compose
 * path, is read from the source (the same way DisplaySecurePolicyTest
 * pins that screen's window policy).
 */
class ComposeLabelCommitPointTest {

    private fun root(): File =
        sequenceOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: error("missing src/main/java from ${File(".").absolutePath}")

    private fun source(relative: String): String =
        File(root(), relative).also { check(it.isFile) { "missing $relative" } }.readText()

    @Test
    fun `the Broadcast screen commits the label once, only on the success branch`() {
        val text = source("com/samourai/sentinel/ui/broadcast/BroadcastTx.kt")
        val call = "PendingDestinationLabel.commitOnBroadcast("
        assertEquals("one hook", 1, Regex(Regex.escape(call)).findAll(text).count())
        val success = text.indexOf("if (it == null) {")
        val failure = text.indexOf("} else if (it is CancellationException)")
        val hook = text.indexOf(call)
        assertTrue("success branch present", success >= 0 && failure > success)
        assertTrue("hook sits inside the success branch", hook in (success + 1) until failure)
    }

    @Test
    fun `no address label is written by the compose path`() {
        val doors = listOf("setAddrLabel(", "setOwnComposeAddrLabel(")
        val allowed = setOf(
            "com/samourai/sentinel/data/repository/LabelRepository.kt",
            "com/samourai/sentinel/ui/collectionDetails/send/PendingDestinationLabel.kt",
        )
        val offenders = root().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file -> doors.any { file.readText().contains(it) } }
            .map { it.relativeTo(root()).invariantSeparatorsPath }
            .filter { it !in allowed }
            .toList()
        assertEquals("only the finalize door writes a compose label", emptyList<String>(), offenders)
    }
}
