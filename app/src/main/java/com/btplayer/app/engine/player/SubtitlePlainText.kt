package com.btplayer.app.engine.player

import org.jsoup.nodes.Entities

// Match only cue markup. A generic <...> pattern also consumes comparisons in dialogue.
private val cueMarkup = Regex(
    """\{\\[^{}\r\n]*\}|</?(?:i|b|u|s|font)[ \t]*>|<font[ \t][^<>\r\n]*>|<(br)[ \t]*/?>""",
    RegexOption.IGNORE_CASE,
)
private val bareAmpersand = Regex("""&(?!(?:[a-zA-Z][a-zA-Z0-9]{1,31}|#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6});)""")

/** Plain text for Android's subtitle overlay and the preview. Keep source files intact for libmpv. */
internal fun plainSubtitleText(text: String): String {
    val plain = if ('<' in text || '{' in text) {
        cueMarkup.replace(text) { if (it.groups[1] != null) "\n" else "" }
    } else text
    // Decode once, after tag removal, so escaped literals such as &lt;i&gt; stay visible.
    if ('&' !in plain || ';' !in plain) return plain
    // jsoup also accepts missing semicolons. Preserve ordinary text like "&copy" literally.
    return Entities.unescape(bareAmpersand.replace(plain, "&amp;"))
}
