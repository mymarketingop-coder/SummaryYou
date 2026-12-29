package com.talosross.summaryyou.translate

internal enum class BlockKind { TITLE, SECTION, ITEM, TEXT, RULE, PHOTO }

/** [box] of a picture: top, left, bottom, right in thousandths of the page. */
internal data class Block(val kind: BlockKind, val text: String, val box: List<Int> = emptyList())

/** What one page of the original holds, once translated. */
internal data class PageText(
    val printedNumber: String,
    val header: String,
    val body: List<Block>,
    val notes: List<Block>
)

private val PAGE_MARK = Regex("""(?m)^\s*@@PAGE\s+(\d+)\s*$""")

/** Cuts an answer at its "@@PAGE n" lines; the key is n. */
internal fun splitPages(answer: String): Map<Int, String> {
    val marks = PAGE_MARK.findAll(answer).toList()
    return marks.mapIndexed { i, mark ->
        val end = marks.getOrNull(i + 1)?.range?.first ?: answer.length
        mark.groupValues[1].toInt() to answer.substring(mark.range.last + 1, end).trim()
    }.toMap()
}

/** Reads the simple markup of one translated page. */
internal fun readPage(section: String): PageText {
    var number = ""
    var header = ""
    var inNotes = false
    val body = mutableListOf<Block>()
    val notes = mutableListOf<Block>()
    for (raw in section.replace("**", "").lines()) {
        val line = raw.trim()
        when {
            line.isEmpty() -> Unit
            line.startsWith("@@NUMBER") -> number = line.removePrefix("@@NUMBER").trim()
            line.startsWith("@@HEADER") -> header = line.removePrefix("@@HEADER").trim()
            line.startsWith("@@NOTES") -> inNotes = true
            line.startsWith("@@PHOTO") -> (if (inNotes) notes else body).add(
                Block(BlockKind.PHOTO, "", Regex("""\d+""").findAll(line).map { it.value.toInt() }.toList())
            )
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
                }
            )
        }
    }
    return PageText(number, header, body, notes)
}
