package app.yoshisumi.kakushi

internal class GroupFilter(groups: List<Group>, manualOnly: Boolean) {
    // A different profile may have no manual groups. Keep the preference dormant there.
    val canToggle = groups.any { it.selectable } && groups.any { !it.selectable }
    val visible = if (manualOnly && canToggle) groups.filter { it.selectable } else groups
}

internal data class GroupLabel(val emoji: String?, val text: String)

internal fun groupLabel(title: String): GroupLabel {
    val start = title.skipLabelSpace(0)
    var end = title.emojiElementEnd(start) ?: start
    while (end > start && title.getOrNull(end) == '\u200D') {
        end = title.emojiElementEnd(end + 1) ?: break
    }
    val emoji = if (end > start) title.substring(start, end) else null
    val textStart = title.skipLabelSpace(end)
    var textEnd = title.length
    while (textEnd > textStart) {
        val cp = title.codePointBefore(textEnd)
        // A trailing flag's tags are format characters too.
        if (cp in 0xE0020..0xE007F || !isLabelSpace(cp)) break
        textEnd -= Character.charCount(cp)
    }
    return GroupLabel(emoji, title.substring(textStart, textEnd))
}

private fun isLabelSpace(cp: Int) = Character.isWhitespace(cp) || Character.isSpaceChar(cp) ||
    cp == 0x85 || cp == 0x34F || Character.getType(cp) == Character.FORMAT.toInt()

private fun String.skipLabelSpace(start: Int): Int {
    var i = start
    while (i < length) {
        val cp = codePointAt(i)
        if (!isLabelSpace(cp) && cp !in 0xFE00..0xFE0F && cp !in 0xE0100..0xE01EF) break
        i += Character.charCount(cp)
    }
    return i
}

private fun String.pointOrEnd(index: Int) = if (index < length) codePointAt(index) else -1

// UTS #51 ED-14..16. Scan complete elements so a stray joiner never consumes ordinary text.
private fun String.emojiElementEnd(start: Int): Int? {
    if (start >= length) return null
    val base = codePointAt(start)
    var end = start + Character.charCount(base)
    if (base in 0x1F1E6..0x1F1FF) {
        if (pointOrEnd(end) !in 0x1F1E6..0x1F1FF) return null
        end += 2
    } else if (base == '#'.code || base == '*'.code || base in '0'.code..'9'.code) {
        if (getOrNull(end) == '\uFE0F') end++
        return if (getOrNull(end) == '\u20E3') end + 1 else null
    } else if (!isEmojiBase(base)) return null

    if (getOrNull(end) == '\uFE0E') return null // Explicit text presentation.
    if (getOrNull(end) == '\uFE0F') end++
    if (pointOrEnd(end) in 0x1F3FB..0x1F3FF) end += 2
    if (pointOrEnd(end) in 0xE0020..0xE007E) {
        do { end += 2 } while (pointOrEnd(end) in 0xE0020..0xE007E)
        if (pointOrEnd(end) != 0xE007F) return null
        end += 2
    }
    return end
}

// Unicode 18.0 Emoji ranges, merged and excluding keycap bases, regional indicators and skin tones.
// https://www.unicode.org/Public/18.0.0/ucd/emoji/emoji-data.txt
private fun isEmojiBase(cp: Int) = when (cp) {
    0xA9, 0xAE, 0x203C, 0x2049, 0x2122, 0x2139, in 0x2194..0x2199, in 0x21A9..0x21AA,
    in 0x231A..0x231B, 0x2328, 0x23CF, in 0x23E9..0x23F3, in 0x23F8..0x23FA, 0x24C2,
    in 0x25AA..0x25AB, 0x25B6, 0x25C0, in 0x25FB..0x25FE, in 0x2600..0x2604, 0x260E, 0x2611,
    in 0x2614..0x2615, 0x2618, 0x261D, 0x2620, in 0x2622..0x2623, 0x2626, 0x262A, in 0x262E..0x262F,
    in 0x2638..0x263A, 0x2640, 0x2642, in 0x2648..0x2653, in 0x265F..0x2660, 0x2663,
    in 0x2665..0x2666, 0x2668, 0x267B, in 0x267E..0x267F, in 0x2692..0x2697, 0x2699,
    in 0x269B..0x269C, in 0x26A0..0x26A1, 0x26A7, in 0x26AA..0x26AB, in 0x26B0..0x26B1,
    in 0x26BD..0x26BE, in 0x26C4..0x26C5, 0x26C8, in 0x26CE..0x26CF, 0x26D1, in 0x26D3..0x26D4,
    in 0x26E9..0x26EA, in 0x26F0..0x26F5, in 0x26F7..0x26FA, 0x26FD, 0x2702, 0x2705,
    in 0x2708..0x270D, 0x270F, 0x2712, 0x2714, 0x2716, 0x271D, 0x2721, 0x2728, in 0x2733..0x2734,
    0x2744, 0x2747, 0x274C, 0x274E, in 0x2753..0x2755, 0x2757, in 0x2763..0x2764, in 0x2795..0x2797,
    0x27A1, 0x27B0, 0x27BF, in 0x2934..0x2935, in 0x2B05..0x2B07, in 0x2B1B..0x2B1C, 0x2B50, 0x2B55,
    0x3030, 0x303D, 0x3297, 0x3299,
    0x1F004, 0x1F0CF, in 0x1F170..0x1F171, in 0x1F17E..0x1F17F, 0x1F18E, in 0x1F191..0x1F19A,
    in 0x1F201..0x1F202, 0x1F21A, 0x1F22F, in 0x1F232..0x1F23A, in 0x1F250..0x1F251,
    in 0x1F300..0x1F321, in 0x1F324..0x1F393, in 0x1F396..0x1F397, in 0x1F399..0x1F39B,
    in 0x1F39E..0x1F3F0, in 0x1F3F3..0x1F3F5, in 0x1F3F7..0x1F3FA, in 0x1F400..0x1F4FD,
    in 0x1F4FF..0x1F53D, in 0x1F549..0x1F54E, in 0x1F550..0x1F567, in 0x1F56F..0x1F570,
    in 0x1F573..0x1F57A, 0x1F587, in 0x1F58A..0x1F58D, 0x1F590, in 0x1F595..0x1F596,
    in 0x1F5A4..0x1F5A5, 0x1F5A8, in 0x1F5B1..0x1F5B2, 0x1F5BC, in 0x1F5C2..0x1F5C4,
    in 0x1F5D1..0x1F5D3, in 0x1F5DC..0x1F5DE, 0x1F5E1, 0x1F5E3, 0x1F5E8, 0x1F5EF, 0x1F5F3,
    in 0x1F5FA..0x1F64F, in 0x1F680..0x1F6C5, in 0x1F6CB..0x1F6D2, in 0x1F6D5..0x1F6D9,
    in 0x1F6DC..0x1F6E5, 0x1F6E9, in 0x1F6EB..0x1F6EC, 0x1F6F0, in 0x1F6F3..0x1F6FC,
    in 0x1F7E0..0x1F7EB, 0x1F7F0, in 0x1F90C..0x1F93A, in 0x1F93C..0x1F945, in 0x1F947..0x1F9FF,
    in 0x1FA70..0x1FA7C, in 0x1FA80..0x1FAC6, 0x1FAC8, in 0x1FACC..0x1FADD, in 0x1FADF..0x1FAEB,
    in 0x1FAEF..0x1FAFA -> true
    else -> false
}

/*
 * UNICODE LICENSE V3
 * COPYRIGHT AND PERMISSION NOTICE
 * Copyright © 1991-2026 Unicode, Inc.
 *
 * NOTICE TO USER: Carefully read the following legal agreement. BY
 * DOWNLOADING, INSTALLING, COPYING OR OTHERWISE USING DATA FILES, AND/OR
 * SOFTWARE, YOU UNEQUIVOCALLY ACCEPT, AND AGREE TO BE BOUND BY, ALL OF THE
 * TERMS AND CONDITIONS OF THIS AGREEMENT. IF YOU DO NOT AGREE, DO NOT
 * DOWNLOAD, INSTALL, COPY, DISTRIBUTE OR USE THE DATA FILES OR SOFTWARE.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a
 * copy of data files and any associated documentation (the "Data Files") or
 * software and any associated documentation (the "Software") to deal in the
 * Data Files or Software without restriction, including without limitation
 * the rights to use, copy, modify, merge, publish, distribute, and/or sell
 * copies of the Data Files or Software, and to permit persons to whom the
 * Data Files or Software are furnished to do so, provided that either (a)
 * this copyright and permission notice appear with all copies of the Data
 * Files or Software, or (b) this copyright and permission notice appear in
 * associated Documentation.
 *
 * THE DATA FILES AND SOFTWARE ARE PROVIDED "AS IS", WITHOUT WARRANTY OF ANY
 * KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
 * MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT OF
 * THIRD PARTY RIGHTS. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR HOLDERS
 * INCLUDED IN THIS NOTICE BE LIABLE FOR ANY CLAIM, OR ANY SPECIAL INDIRECT
 * OR CONSEQUENTIAL DAMAGES, OR ANY DAMAGES WHATSOEVER RESULTING FROM LOSS OF
 * USE, DATA OR PROFITS, WHETHER IN AN ACTION OF CONTRACT, NEGLIGENCE OR OTHER
 * TORTIOUS ACTION, ARISING OUT OF OR IN CONNECTION WITH THE USE OR
 * PERFORMANCE OF THE DATA FILES OR SOFTWARE.
 *
 * Except as contained in this notice, the name of a copyright holder shall
 * not be used in advertising or otherwise to promote the sale, use or other
 * dealings in these Data Files or Software without prior written
 * authorization of the copyright holder.
 */
