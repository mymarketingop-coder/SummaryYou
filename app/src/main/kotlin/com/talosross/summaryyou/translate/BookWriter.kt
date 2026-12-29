package com.talosross.summaryyou.translate

import android.content.ContentValues
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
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

/**
 * Writes the translation page for page: page n of the new file holds page n of the original,
 * at the same size, with its footnotes at the foot under a line.
 */
object BookWriter {

    fun write(
        context: Context,
        name: String,
        pages: List<String>,
        sizes: List<Pair<Int, Int>>,
        rightToLeft: Boolean
    ): Uri {
        val document = PdfDocument()
        try {
            var number = 0
            pages.forEachIndexed { i, section ->
                val (width, height) = sizes[i]
                number = Sheet(document, width, height, rightToLeft, number).draw(readPage(section))
            }
            if (number == 0) throw IOException("Empty translation")
            return save(context, name) { document.writeTo(it) }
        } finally {
            document.close()
        }
    }

    private class Sheet(
        private val document: PdfDocument,
        private val width: Int,
        private val height: Int,
        private val rightToLeft: Boolean,
        private var number: Int
    ) {
        private val unit = width / 595f
        private val margin = (width * 0.1f).toInt()
        private val textWidth = width - 2 * margin
        private val top = (height * 0.085f).toInt()
        private val bottom = height - (height * 0.085f).toInt()
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 0.8f * unit }

        private fun layout(block: Block, size: Float): StaticLayout {
            val heading = block.kind == BlockKind.TITLE || block.kind == BlockKind.SECTION
            val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
                textSize = size * when (block.kind) {
                    BlockKind.TITLE -> 1.5f
                    BlockKind.SECTION -> 1.2f
                    else -> 1f
                }
                typeface = if (heading) Typeface.create(Typeface.SERIF, Typeface.BOLD) else Typeface.SERIF
            }
            return StaticLayout.Builder.obtain(block.text, 0, block.text.length, paint, textWidth)
                .setTextDirection(if (rightToLeft) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setJustificationMode(
                    if (block.kind == BlockKind.TEXT) Layout.JUSTIFICATION_MODE_INTER_WORD
                    else Layout.JUSTIFICATION_MODE_NONE
                )
                .setLineSpacing(0f, 1.25f)
                .build()
        }

        private fun heightOf(layouts: List<Pair<Block, StaticLayout>>, size: Float): Int =
            layouts.sumOf { (block, l) -> (if (block.kind == BlockKind.RULE) size else l.height + size * 0.5f).toInt() }

        /** Draws one page of the original and returns the number of the last sheet used. */
        fun draw(content: PageText): Int {
            // The largest letters with which the page holds what the original page holds
            var size = 12f * unit
            var body: List<Pair<Block, StaticLayout>>
            var notes: List<Pair<Block, StaticLayout>>
            while (true) {
                body = content.body.map { it to layout(it, size) }
                notes = content.notes.map { it to layout(it, size * 0.8f) }
                val needed = heightOf(body, size) + heightOf(notes, size * 0.8f) + if (notes.isEmpty()) 0f else size * 2
                if (needed.toInt() <= bottom - top || size <= 6.5f * unit) break
                size -= 0.4f * unit
            }

            var page = open(content)
            var y = top.toFloat()

            /** Goes on to another sheet when even small letters are not enough. */
            fun place(block: Block, l: StaticLayout, gap: Float) {
                if (block.kind == BlockKind.RULE) {
                    rule(page.canvas, y + gap / 2, textWidth.toFloat())
                    y += gap
                    return
                }
                var from = 0
                while (from < l.lineCount) {
                    val start = l.getLineTop(from)
                    var end = from
                    while (end < l.lineCount && y + l.getLineBottom(end) - start <= bottom + 1) end++
                    if (end == from) {
                        if (y <= top) end = from + 1
                        else {
                            document.finishPage(page)
                            page = open(content)
                            y = top.toFloat()
                            continue
                        }
                    }
                    val high = l.getLineBottom(end - 1) - start
                    page.canvas.save()
                    page.canvas.translate(margin.toFloat(), y - start)
                    page.canvas.clipRect(0, start, textWidth, start + high)
                    l.draw(page.canvas)
                    page.canvas.restore()
                    y += high
                    from = end
                }
                y += gap * 0.5f
            }

            body.forEach { (block, l) -> place(block, l, size) }
            if (notes.isNotEmpty()) {
                // Footnotes sit at the foot of the page, as in a book
                val notesHeight = heightOf(notes, size * 0.8f)
                y = maxOf(y + size * 0.5f, bottom - notesHeight - size)
                rule(page.canvas, y, textWidth / 3f)
                y += size
                notes.forEach { (block, l) -> place(block, l, size * 0.8f) }
            }
            document.finishPage(page)
            return number
        }

        private fun rule(canvas: Canvas, y: Float, length: Float) {
            val x = if (rightToLeft) width - margin - length else margin.toFloat()
            canvas.drawLine(x, y, x + length, y, line)
        }

        private fun open(content: PageText): PdfDocument.Page {
            number++
            val page = document.startPage(PdfDocument.PageInfo.Builder(width, height, number).create())
            val small = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
                textSize = 9f * unit
                textAlign = Paint.Align.CENTER
                typeface = Typeface.SERIF
            }
            if (content.header.isNotEmpty()) {
                page.canvas.drawText(content.header.take(90), width / 2f, top * 0.6f, small)
            }
            if (content.printedNumber.isNotEmpty()) {
                page.canvas.drawText(content.printedNumber, width / 2f, height - top * 0.45f, small)
            }
            return page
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
