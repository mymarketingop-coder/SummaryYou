package com.talosross.summaryyou.translate

import android.content.ContentValues
import android.content.Context
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.io.OutputStream

internal enum class BlockKind { TITLE, SECTION, ITEM, TEXT }

internal data class Block(val kind: BlockKind, val text: String)

/** Reads the simple markup of the translation; a part starting with [CONT] goes on a paragraph. */
internal fun blocks(parts: List<String>): List<Block> {
    val result = mutableListOf<Block>()
    for (part in parts) {
        var continues = part.trimStart().startsWith("[CONT]")
        for (raw in part.replace("[CONT]", "").replace("**", "").lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.all { it in "|-: " }) continue
            val block = when {
                line.startsWith("# ") -> Block(BlockKind.TITLE, line.drop(2))
                line.startsWith("##") -> Block(BlockKind.SECTION, line.trimStart('#', ' '))
                line.startsWith("- ") || line.startsWith("* ") -> Block(BlockKind.ITEM, "• " + line.drop(2))
                line.startsWith("|") -> Block(BlockKind.ITEM, line.trim('|', ' ').replace("|", " — "))
                else -> Block(BlockKind.TEXT, line)
            }
            val previous = result.lastOrNull()
            if (continues && block.kind == BlockKind.TEXT && previous?.kind == BlockKind.TEXT) {
                result[result.lastIndex] = previous.copy(text = previous.text + " " + block.text)
            } else {
                result.add(block)
            }
            continues = false
        }
    }
    return result
}

/** Lays the translation out as a book: A4 pages, titles, numbered pages, right to left for Arabic. */
object BookWriter {
    private const val WIDTH = 595
    private const val HEIGHT = 842
    private const val MARGIN = 56
    private const val BOTTOM = HEIGHT - 64

    fun write(context: Context, name: String, parts: List<String>, rightToLeft: Boolean): Uri {
        val document = PdfDocument()
        try {
            var number = 0
            var page: PdfDocument.Page? = null
            var y = MARGIN
            val footer = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
                textSize = 10f
                textAlign = android.graphics.Paint.Align.CENTER
            }

            fun close() {
                page?.let {
                    it.canvas.drawText(number.toString(), WIDTH / 2f, HEIGHT - 32f, footer)
                    document.finishPage(it)
                }
                page = null
            }

            fun open(): PdfDocument.Page {
                close()
                number++
                y = MARGIN
                return document.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, number).create())
                    .also { page = it }
            }

            for (block in blocks(parts)) {
                val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
                    textSize = when (block.kind) {
                        BlockKind.TITLE -> 18f
                        BlockKind.SECTION -> 14f
                        else -> 12f
                    }
                    typeface = if (block.kind == BlockKind.TITLE || block.kind == BlockKind.SECTION) {
                        Typeface.create(Typeface.SERIF, Typeface.BOLD)
                    } else {
                        Typeface.SERIF
                    }
                }
                val layout = StaticLayout.Builder
                    .obtain(block.text, 0, block.text.length, paint, WIDTH - 2 * MARGIN)
                    .setTextDirection(
                        if (rightToLeft) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR
                    )
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1.3f)
                    .build()
                if (page == null) open()
                val heading = block.kind == BlockKind.TITLE || block.kind == BlockKind.SECTION
                // A title is not left alone at the foot of a page
                if (heading && y > MARGIN && y + layout.height + 48 > BOTTOM) open()
                if (heading && y > MARGIN) y += 10
                var line = 0
                while (line < layout.lineCount) {
                    val top = layout.getLineTop(line)
                    var end = line
                    while (end < layout.lineCount && y + layout.getLineBottom(end) - top <= BOTTOM) end++
                    if (end == line) {
                        open()
                        continue
                    }
                    val height = layout.getLineBottom(end - 1) - top
                    val canvas = page!!.canvas
                    canvas.save()
                    canvas.translate(MARGIN.toFloat(), (y - top).toFloat())
                    canvas.clipRect(0, top, WIDTH - 2 * MARGIN, top + height)
                    layout.draw(canvas)
                    canvas.restore()
                    y += height
                    line = end
                }
                y += if (block.kind == BlockKind.ITEM) 3 else 9
            }
            if (number == 0) throw IOException("Empty translation")
            close()
            return save(context, name) { document.writeTo(it) }
        } finally {
            document.close()
        }
    }

    private fun save(context: Context, name: String, write: (OutputStream) -> Unit): Uri {
        val safe = name.replace(Regex("""[\\/:*?"<>|]"""), " ") + ".pdf"
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val file = File(context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), safe)
            file.outputStream().use(write)
            return FileProvider.getUriForFile(context, context.packageName + ".files", file)
        }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safe)
            put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SummaryYou")
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot create the file")
        resolver.openOutputStream(uri)?.use(write) ?: throw IOException("Cannot write the file")
        return uri
    }
}
