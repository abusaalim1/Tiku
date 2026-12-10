package com.tiku.app

/**
 * ROUND 99 (owner order 2026-12-10): emojis are NOT supported in
 * user-composed chat messages — they cannot be written in the
 * composer at all, and the send path strips any that somehow got
 * in (old drafts, share-intent text) before encrypting.
 *
 * Scope boundary, deliberate: this touches ONLY text the user
 * composes as a message. Emoji reactions, Tika AI's own replies
 * (including the exact identity line), already-received/old
 * messages, nicknames/themes and every other field are untouched.
 *
 * The stripper works on code points and removes the full emoji
 * space: pictographs/emoticons/transport/supplemental planes,
 * misc symbols + dingbats, flags (regional indicators and tag
 * sequences), skin-tone modifiers, ZWJ sequences, keycap
 * sequences, variation selectors. Ordinary text and the symbols
 * people actually type survive untouched: punctuation, currency
 * (₹ $ € £), math (± × ÷ °), basic arrows (← ↑ → ↓), © ® ™,
 * bullets, quotes, dashes, and Indic scripts — a ZWJ between
 * Indic letters (conjuncts) is NOT an emoji joiner and is kept;
 * a ZWJ is dropped only when it joins a removed emoji.
 */
object EmojiBlock {

    /** True when [cp] is an emoji code point (or emoji-only
     *  modifier/selector) that must never enter a message. */
    fun isEmojiCodePoint(cp: Int): Boolean = when {
        // Pictographs, emoticons, transport, flags (regional
        // indicators 1F1E6–1F1FF), skin tones (1F3FB–1F3FF),
        // supplemental + extended-A: the whole emoji planes.
        cp in 0x1F000..0x1FAFF -> true
        // Misc symbols + dingbats (☀ ★ ♥ ♠ ⚠ ✂ ✈ ❤ ➕ …).
        cp in 0x2600..0x27BF -> true
        // Variation selectors (emoji presentation FE0E/FE0F and
        // the supplement) + tag characters (subdivision flags).
        cp in 0xFE00..0xFE0F -> true
        cp in 0xE0020..0xE007F -> true
        cp in 0xE0100..0xE01EF -> true
        // Combining enclosing keycap (the 1️⃣ tail; the base digit
        // is handled as a sequence in [strip]).
        cp == 0x20E3 -> true
        // Emoji-presentable singles outside the blocks above.
        cp == 0x203C || cp == 0x2049 -> true // ‼ ⁉
        cp == 0x2139 -> true // ℹ
        cp in 0x2194..0x2199 -> true // ↔ ↕ ↖ ↗ ↘ ↙ (←↑→↓ stay)
        cp == 0x21A9 || cp == 0x21AA -> true // ↩ ↪
        cp == 0x231A || cp == 0x231B -> true // ⌚ ⌛
        cp == 0x2328 -> true // ⌨
        cp == 0x23CF -> true // ⏏
        cp in 0x23E9..0x23F3 -> true // ⏩…⏳
        cp in 0x23F8..0x23FA -> true // ⏸ ⏹ ⏺
        cp == 0x24C2 -> true // Ⓜ
        cp == 0x25AA || cp == 0x25AB -> true // ▪ ▫
        cp == 0x25B6 || cp == 0x25C0 -> true // ▶ ◀
        cp in 0x25FB..0x25FE -> true // ◻ ◼ ◽ ◾
        cp == 0x2934 || cp == 0x2935 -> true // ⤴ ⤵
        cp == 0x2B05 || cp == 0x2B06 || cp == 0x2B07 -> true // ⬅ ⬆ ⬇
        cp == 0x2B1B || cp == 0x2B1C -> true // ⬛ ⬜
        cp == 0x2B50 || cp == 0x2B55 -> true // ⭐ ⭕
        cp == 0x3030 || cp == 0x303D -> true // 〰 〽
        cp == 0x3297 || cp == 0x3299 -> true // ㊗ ㊙
        else -> false
    }

    /**
     * [text] with every emoji removed. Keycap sequences
     * (digit, # or * plus optional FE0F plus 20E3) go whole, base included;
     * a bare digit, # or * is ordinary text and stays. A ZWJ (200D)
     * is dropped only when it touches a removed emoji on either
     * side — Indic conjunct ZWJs survive.
     */
    fun strip(text: String): String {
        if (text.isEmpty()) return text
        // Fast path: nothing emoji-shaped present at all.
        var i = 0
        var any = false
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            if (isEmojiCodePoint(cp) || cp == 0x200D) { any = true; break }
            i += Character.charCount(cp)
        }
        if (!any) return text

        // Code points with a removed flag each.
        val cps = ArrayList<Int>(text.length)
        i = 0
        while (i < text.length) {
            val cp = Character.codePointAt(text, i)
            cps.add(cp)
            i += Character.charCount(cp)
        }
        val removed = BooleanArray(cps.size)
        for (k in cps.indices) {
            if (isEmojiCodePoint(cps[k])) removed[k] = true
        }
        // Keycap base: [0-9#*] (FE0F)? 20E3 — drop the base too.
        for (k in cps.indices) {
            if (cps[k] != 0x20E3) continue
            var j = k - 1
            if (j >= 0 && cps[j] == 0xFE0F) j--
            if (j >= 0 && (cps[j] in '0'.code..'9'.code ||
                    cps[j] == '#'.code || cps[j] == '*'.code)
            ) removed[j] = true
        }
        // ZWJ: drop only when joining a removed emoji.
        for (k in cps.indices) {
            if (cps[k] != 0x200D) continue
            val prevRemoved = (k - 1 downTo 0).firstOrNull { cps[it] != 0x200D }
                ?.let { removed[it] } == true
            val nextRemoved = (k + 1 until cps.size).firstOrNull { cps[it] != 0x200D }
                ?.let { removed[it] } == true
            if (prevRemoved || nextRemoved) removed[k] = true
        }
        val sb = StringBuilder(text.length)
        for (k in cps.indices) {
            if (!removed[k]) sb.appendCodePoint(cps[k])
        }
        return sb.toString()
    }

    /** Length of [strip] applied to the first [upTo] chars —
     *  maps a caret/selection offset across a strip. */
    fun strippedLengthUpTo(text: String, upTo: Int): Int =
        strip(text.substring(0, upTo.coerceIn(0, text.length))).length
}
