package com.samourai.sentinel.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * #780: how one POST /xpub answer is classified. A 400 is a Dojo
 * rejection. A throw with no HTTP answer did not reach Dojo. 429 is
 * classified the same way as any other Dojo rejection. Nothing here
 * waits, and the outcome keeps no body.
 */
class PathRegistrationTest {

    @Test
    fun `a 200 status ok is registered`() {
        val outcome = classifyXpubRegistration(200, """{"status":"ok"}""")
        assertTrue(outcome.accepted)
        assertNull(outcome.layer)
        assertNull(outcome.httpCode)
    }

    @Test
    fun `a 200 with a spaced status ok is registered`() {
        assertTrue(classifyXpubRegistration(200, """{"status": "ok"}""").accepted)
    }

    @Test
    fun `a 400 is a Dojo rejection and is not registered`() {
        val outcome = classifyXpubRegistration(
            400,
            """{"status":"error","error":"Invalid xpub"}""",
        )
        assertFalse(outcome.accepted)
        assertEquals(RegistrationLayer.DOJO, outcome.layer)
        assertEquals(400, outcome.httpCode)
    }

    @Test
    fun `a 200 error envelope is a Dojo rejection`() {
        val outcome = classifyXpubRegistration(200, """{"status":"error","error":"no"}""")
        assertFalse(outcome.accepted)
        assertEquals(RegistrationLayer.DOJO, outcome.layer)
        assertEquals(200, outcome.httpCode)
    }

    @Test
    fun `http 429 is a Dojo rejection with no pause`() {
        // Dojo's POST /xpub handler does not send 429. If a proxy did,
        // the answer is still a rejection we can name. Classification
        // does not ask the caller to wait.
        val outcome = classifyXpubRegistration(429, """{"status":"error"}""")
        assertFalse(outcome.accepted)
        assertEquals(RegistrationLayer.DOJO, outcome.layer)
        assertEquals(429, outcome.httpCode)
        assertEquals(
            "Dojo rejected 1 (HTTP 429)",
            retryFailureNote(listOf(PathFailure(RegistrationLayer.DOJO, 429))),
        )
    }

    @Test
    fun `an IOException did not reach Dojo`() {
        val outcome = classifyXpubFailure(IOException("timed out"))
        assertFalse(outcome.accepted)
        assertEquals(RegistrationLayer.TRANSPORT, outcome.layer)
        assertNull(outcome.httpCode)
    }

    @Test
    fun `a non-io failure is not sent`() {
        val outcome = classifyXpubFailure(IllegalStateException("not configured"))
        assertEquals(RegistrationLayer.NOT_SENT, outcome.layer)
        assertNull(outcome.httpCode)
    }

    @Test
    fun `a path ref does not print its xpub`() {
        val path = DerivationPathRef("zpub-secret-value", "bip84")
        assertFalse(path.toString().contains("zpub"))
        assertFalse(path.toString().contains("secret"))
        assertTrue(path.toString().contains("bip84"))
    }

    @Test
    fun `retry note names each layer and a shared http code`() {
        val note = retryFailureNote(
            listOf(
                PathFailure(RegistrationLayer.DOJO, 400),
                PathFailure(RegistrationLayer.DOJO, 400),
                PathFailure(RegistrationLayer.DOJO, 400),
                PathFailure(RegistrationLayer.DOJO, 400),
                PathFailure(RegistrationLayer.TRANSPORT, null),
                PathFailure(RegistrationLayer.TRANSPORT, null),
                PathFailure(RegistrationLayer.TRANSPORT, null),
                PathFailure(RegistrationLayer.TRANSPORT, null),
                PathFailure(RegistrationLayer.TRANSPORT, null),
                PathFailure(RegistrationLayer.TRANSPORT, null),
            )
        )
        assertEquals(
            "Dojo rejected 4 (HTTP 400), 6 did not reach Dojo",
            note,
        )
        assertFalse(note.contains("unpair"))
        assertFalse(note.contains("zpub"))
    }

    @Test
    fun `retry note uses the singular when one path was not sent`() {
        assertEquals(
            "1 was not sent",
            retryFailureNote(listOf(PathFailure(RegistrationLayer.NOT_SENT, null))),
        )
        assertEquals(
            "2 were not sent",
            retryFailureNote(
                listOf(
                    PathFailure(RegistrationLayer.NOT_SENT, null),
                    PathFailure(RegistrationLayer.NOT_SENT, null),
                )
            ),
        )
    }

    @Test
    fun `mixed Dojo codes omit a single status`() {
        val note = retryFailureNote(
            listOf(
                PathFailure(RegistrationLayer.DOJO, 400),
                PathFailure(RegistrationLayer.DOJO, 500),
            )
        )
        assertEquals("Dojo rejected 2", note)
    }
}
