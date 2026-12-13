package com.samourai.sentinel.update

/**
 * The accepted signed-message layouts, kept in one place on purpose. They
 * match the release tool's layouts.py and the shared vectors exactly:
 *
 *     mobile:  <text>\n\nBIP47: <code>
 *     desktop: Ashigaru BIP47 signed message:\n<text>\n\nBIP47: <code>
 *
 * LF only, no trailing newline. Nothing else is accepted.
 */
object ReleaseLayouts {
    enum class Layout(val prefix: String) {
        // The empty prefix must come last so a known prefix is matched first.
        DESKTOP("Ashigaru BIP47 signed message:\n"),
        MOBILE(""),
    }

    const val SEPARATOR = "\n\n"
    const val BIP47_LINE_PREFIX = "BIP47: "

    fun wrap(layout: Layout, text: String, code: String): String =
        layout.prefix + text + SEPARATOR + BIP47_LINE_PREFIX + code

    fun splitPrefix(body: String): Pair<Layout, String> {
        for (l in Layout.values()) if (body.startsWith(l.prefix)) return l to body.substring(l.prefix.length)
        throw IllegalStateException("unreachable")
    }
}
