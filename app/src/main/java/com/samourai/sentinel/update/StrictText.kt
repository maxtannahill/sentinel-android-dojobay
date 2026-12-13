package com.samourai.sentinel.update

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Byte-to-text rules every signed file shares: strict UTF-8, no BOM, LF only. */
internal object StrictText {
    fun decode(data: ByteArray, what: String): String {
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data)).toString()
        } catch (e: CharacterCodingException) {
            ReleaseError.ENCODING.fail("$what is not valid UTF-8")
        }
        if (text.startsWith("\uFEFF")) ReleaseError.ENCODING.fail("$what starts with a byte order mark")
        if (text.indexOf('\r') >= 0) ReleaseError.LINE_ENDINGS.fail("$what contains a carriage return")
        return text
    }

    /** split on LF, keeping empty pieces (like Python's str.split("\n")). */
    fun lines(text: String): List<String> = text.split('\n')
}
