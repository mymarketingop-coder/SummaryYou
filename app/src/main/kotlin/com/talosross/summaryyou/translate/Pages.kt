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

private fun tidy(text: String) = text.replace(INVISIBLE, "").replace("**", "").replace(BEFORE_MARK, "")

/** Cuts an answer at its "@@PAGE n" lines; the key is n. */
internal fun splitPages(answer: String): Map<Int, String> {
    val text = tidy(answer)
    val marks = PAGE_MARK.findAll(text).toList()
    return marks.mapIndexed { i, mark ->
        val end = marks.getOrNull(i + 1)?.range?.first ?: text.length
        mark.groupValues[1].toInt() to text.substring(mark.range.last + 1, end).trim()
    }.toMap()
}

/** Whether a page really came back translated; [inked] says that the original is not blank. */
internal fun isTranslated(section: String, arabic: Boolean, inked: Boolean): Boolean {
    val page = readPage(section)
    val letters = (page.body + page.notes).flatMap { block -> block.text.filter { it.isLetter() }.toList() }
    if (letters.isEmpty()) return !inked || page.body.any { it.kind == BlockKind.PHOTO }
    if (letters.any { Character.UnicodeScript.of(it.code) !in SCRIPTS }) return false
    if (!arabic || letters.size < 40) return true
    return letters.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.ARABIC } * 2 >= letters.size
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
