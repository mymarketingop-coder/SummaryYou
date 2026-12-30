package com.talosross.summaryyou.translate

internal enum class BlockKind { TITLE, SECTION, ITEM, TEXT, RULE, PHOTO }

/** [box] of a picture: top, left, bottom, right in thousandths of the page. */
internal data class Block(
    val kind: BlockKind,
    val text: String,
    val box: List<Int> = emptyList(),
    val centered: Boolean = false
)

/** What one page of the original holds, once translated. */
internal data class PageText(
    val printedNumber: String,
    val header: String,
    val body: List<Block>,
    val notes: List<Block>
)

private val PAGE_MARK = Regex("""(?m)^\s*@@PAGE\s+(\d+)\s*$""")

// Arabic answers may carry invisible direction signs, which would hide the markers
private val INVISIBLE = Regex("[\\u061C\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069\\uFEFF]")
private val BEFORE_MARK = Regex("""(?m)^[ \t>`'"*-]+(?=@@)""")
private val PHOTO_MARK = Regex("""@@\s*PHOTOS?|PHOTOS?\s*@@""", RegexOption.IGNORE_CASE)
private val BOX_SIGNS = Regex("""[\d\[\](),.:;@|'"`-]+""")

private val CENTERED = Regex("""^((?:#+\s*)?)>>\s*""")

// Any other writing system in a French or Arabic translation is a mistake of the service
private val SCRIPTS = setOf(
    Character.UnicodeScript.LATIN, Character.UnicodeScript.ARABIC, Character.UnicodeScript.GREEK,
    Character.UnicodeScript.HEBREW, Character.UnicodeScript.COMMON, Character.UnicodeScript.INHERITED
)

// A name written in Arabic and then again as in the original: "ماري (Marie)"
private val ORIGINAL = Regex("""(\p{IsArabic}[»"'’]?)\s*[(\[]\s*\p{IsLatin}[\p{IsLatin}\s'’.\-]*[)\]]""")

private fun tidy(text: String) = text.replace(INVISIBLE, "").replace("**", "").replace(BEFORE_MARK, "")
    .replace(ORIGINAL, "$1")

/** Cuts an answer at its "@@PAGE n" lines; the key is n. */
internal fun splitPages(answer: String): Map<Int, String> {
    val text = tidy(answer)
    val marks = PAGE_MARK.findAll(text).toList()
    return marks.mapIndexed { i, mark ->
        val end = marks.getOrNull(i + 1)?.range?.first ?: text.length
        mark.groupValues[1].toInt() to text.substring(mark.range.last + 1, end).trim()
    }.toMap()
}

/** How well a page came back: BAD is not a translation, FLAWED has a few things left to mend. */
internal enum class Quality { BAD, FLAWED, GOOD }

private val ADDRESS = Regex("""(https?://|www\.)\S+|\S+@\S+""")
private val LATIN_WORD = Regex("""\p{IsLatin}{3,}""")

/** [inked] says that the original is not blank. */
internal fun quality(section: String, arabic: Boolean, inked: Boolean): Quality {
    val page = readPage(section)
    val text = (page.body + page.notes).joinToString(" ") { it.text }
    val letters = text.filter { it.isLetter() }
    if (letters.isEmpty()) {
        return if (!inked || page.body.any { it.kind == BlockKind.PHOTO }) Quality.GOOD else Quality.BAD
    }
    val stray = letters.any { Character.UnicodeScript.of(it.code) !in SCRIPTS }
    if (!arabic) return if (stray) Quality.FLAWED else Quality.GOOD
    val translated = letters.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.ARABIC }
    if (letters.length >= 40 && translated * 2 < letters.length) return Quality.BAD
    // Names and words still written as in the original
    val left = LATIN_WORD.findAll(text.replace(ADDRESS, "")).count()
    return if (stray || left >= 5) Quality.FLAWED else Quality.GOOD
}

/** Takes out the letters of writing systems that have nothing to do in the translation. */
internal fun withoutStrays(section: String) = section.filterNot {
    it.isLetter() && Character.UnicodeScript.of(it.code) !in SCRIPTS
}

/**
 * The service sometimes forgets a page number. Those it did read tell how the printed numbers follow
 * the pages of the file, which gives the missing ones.
 */
internal fun numbered(pages: List<PageText>): List<PageText> {
    val read = pages.mapIndexedNotNull { i, page -> page.printedNumber.toIntOrNull()?.let { i to it - i } }
    val (shift, times) = read.groupingBy { it.second }.eachCount().maxByOrNull { it.value }
        ?.toPair() ?: return pages
    if (times < 2) return pages
    val agreeing = read.filter { it.second == shift }.map { it.first }
    // Chapter openings print no number: they get theirs too, up to the end of the book
    val span = agreeing.first()..pages.lastIndex
    return pages.mapIndexed { i, page ->
        val missing = page.printedNumber.isEmpty() || page.printedNumber.toIntOrNull() != null
        if (i in span && missing) page.copy(printedNumber = (i + shift).toString()) else page
    }
}

/** Reads the simple markup of one translated page. */
internal fun readPage(section: String): PageText {
    var number = ""
    var header = ""
    var inNotes = false
    val body = mutableListOf<Block>()
    val notes = mutableListOf<Block>()
    for (raw in tidy(section).lines()) {
        var line = raw.trim()
        val centered = CENTERED.containsMatchIn(line)
        line = line.replace(CENTERED, "$1")
        when {
            line.isEmpty() -> Unit
            line.startsWith("@@NUMBER") -> number = line.removePrefix("@@NUMBER").trim()
            line.startsWith("@@HEADER") -> header = line.removePrefix("@@HEADER").trim()
            line.startsWith("@@NOTES") -> inNotes = true
            PHOTO_MARK.containsMatchIn(line) -> {
                val target = if (inNotes) notes else body
                val box = Regex("""\d+""").findAll(line).map { it.value.toInt() }.toList()
                target.add(Block(BlockKind.PHOTO, "", box))
                // A caption written on the same line is kept, the marker never shows
                val rest = line.replace(PHOTO_MARK, "").replace(BOX_SIGNS, " ").trim()
                if (rest.count { it.isLetter() } >= 3) target.add(Block(BlockKind.TEXT, rest))
            }
            line.startsWith("@@RULE") -> (if (inNotes) notes else body).add(Block(BlockKind.RULE, ""))
            // The dashes under the head of a table
            line.startsWith("|") && line.all { it in "|-: " } -> Unit
            else -> (if (inNotes) notes else body).add(
                when {
                    line.startsWith("# ") -> Block(BlockKind.TITLE, line.drop(2))
                    line.startsWith("##") -> Block(BlockKind.SECTION, line.trimStart('#', ' '))
                    line.startsWith("- ") || line.startsWith("* ") -> Block(BlockKind.ITEM, "• " + line.drop(2))
                    line.startsWith("|") -> Block(BlockKind.ITEM, line.trim('|', ' ').replace("|", " — "))
                    else -> Block(BlockKind.TEXT, line)
                }.copy(centered = centered)
            )
        }
    }
    return PageText(number, header, body, notes)
}
