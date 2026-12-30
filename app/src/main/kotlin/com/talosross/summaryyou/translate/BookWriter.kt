package com.talosross.summaryyou.translate

import android.content.ContentValues
import android.content.Context
import kotlin.math.roundToInt
import androidx.core.graphics.scale
import androidx.core.graphics.createBitmap
import android.os.ParcelFileDescriptor
import android.graphics.pdf.PdfRenderer
import android.graphics.RectF
import android.graphics.Color
import android.graphics.Bitmap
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
 * Writes the translation page for page: page n of the new file holds page n of the original, at the
 * same size, with its margins, its pictures in the middle of the text and its footnotes at the foot.
 */
object BookWriter {

    private class Fonts(val plain: Typeface, val bold: Typeface)

    /** A paragraph laid out, or a picture, or a line. */
    private class Item(
        val block: Block,
        val text: StaticLayout? = null,
        val picture: Bitmap? = null,
        val width: Float = 0f,
        val height: Float = 0f
    )

    fun write(context: Context, name: String, pages: List<String?>, source: File, rightToLeft: Boolean): Uri {
        val fonts = if (rightToLeft) {
            Fonts(
                Typeface.createFromAsset(context.assets, "fonts/Amiri-Regular.ttf"),
                Typeface.createFromAsset(context.assets, "fonts/Amiri-Bold.ttf")
            )
        } else {
            Fonts(Typeface.SERIF, Typeface.create(Typeface.SERIF, Typeface.BOLD))
        }
        val document = PdfDocument()
        try {
            var number = 0
            ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { file ->
                PdfRenderer(file).use { pdf ->
                    val looks = bookLooks(pdf)
                    val contents = numbered(pages.map { readPage(it.orEmpty()) })
                    contents.forEachIndexed { i, content ->
                        pdf.openPage(i).use { page ->
                            val image = picture(page)
                            val sheet = Sheet(
                                document, page.width, page.height, rightToLeft, fonts, image, looks[i], number
                            )
                            number = sheet.draw(content)
                        }
                    }
                }
            }
            if (number == 0) throw IOException("Empty translation")
            return save(context, name) { document.writeTo(it) }
        } finally {
            document.close()
        }
    }

    /** The same margins and letters on every page: those most pages of the book have. */
    private fun bookLooks(pdf: PdfRenderer): List<PageLook> {
        val looks = (0 until pdf.pageCount).map { i ->
            pdf.openPage(i).use { page ->
                val image = picture(page)
                look(image).also { image.recycle() }
            }
        }
        return shared(looks)
    }

    private fun picture(page: PdfRenderer.Page): Bitmap {
        val scale = minOf(1100f / page.width, 1600f / page.height)
        val image = createBitmap((page.width * scale).toInt(), (page.height * scale).toInt())
        image.eraseColor(Color.WHITE)
        page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        return image
    }

    /** The dots that are clearly darker than the paper. */
    private fun look(image: Bitmap): PageLook {
        val width = 400
        val height = maxOf(1, image.height * width / image.width)
        val small = image.scale(width, height)
        val dots = IntArray(width * height)
        small.getPixels(dots, 0, width, 0, 0, width, height)
        val light = IntArray(dots.size) {
            (Color.red(dots[it]) * 30 + Color.green(dots[it]) * 59 + Color.blue(dots[it]) * 11) / 100
        }
        // Scanned paper is rarely white
        val paper = light.sortedArray()[light.size * 9 / 10]
        return lookOf(width, height, BooleanArray(light.size) { light[it] < paper - 30 })
    }

    private class Sheet(
        private val document: PdfDocument,
        private val width: Int,
        private val height: Int,
        private val rightToLeft: Boolean,
        private val fonts: Fonts,
        private val image: Bitmap,
        private val look: PageLook,
        private var number: Int
    ) {
        private val unit = width / 595f
        private val leftMargin = width * look.left
        private val textWidth = (width * (1f - look.left - look.right)).toInt()
        private val top = height * look.top
        private val bottom = height * (1f - look.bottom)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 0.8f * unit }
        private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)

        private fun crop(area: Area): Bitmap? {
            val x = (area.left * image.width).toInt().coerceIn(0, image.width - 1)
            val y = (area.top * image.height).toInt().coerceIn(0, image.height - 1)
            val w = ((area.right - area.left) * image.width).toInt().coerceAtMost(image.width - x)
            val h = ((area.bottom - area.top) * image.height).toInt().coerceAtMost(image.height - y)
            return if (w > 10 && h > 10) Bitmap.createBitmap(image, x, y, w, h) else null
        }

        /**
         * The pictures found on the page, else where the translation says they are. Each goes where
         * the translation marks a picture; one it did not mark is put at its height on the page.
         */
        private fun withPictures(content: PageText): PageText {
            val marks = (content.body + content.notes).filter { it.kind == BlockKind.PHOTO }
            // Those the dots did not show, such as pale photographs, come from the translation
            val told = marks.filter { it.box.size == 4 }.map {
                Area(it.box[1] / 1000f, it.box[0] / 1000f, it.box[3] / 1000f, it.box[2] / 1000f)
            }
            val areas = (look.pictures + told.filter { area -> look.pictures.none { it.overlaps(area) } })
                .sortedBy { it.top }
            var used = 0
            val body = mutableListOf<Block>()
            for (block in content.body) {
                if (block.kind != BlockKind.PHOTO) body.add(block)
                else if (used < areas.size) body.add(block.copy(box = boxOf(areas[used++])))
            }
            for (area in areas.drop(used)) {
                val at = (area.top * body.size).roundToInt().coerceIn(0, body.size)
                body.add(at, Block(BlockKind.PHOTO, "", boxOf(area)))
            }
            return content.copy(body = body, notes = content.notes.filter { it.kind != BlockKind.PHOTO })
        }

        private fun boxOf(area: Area) =
            listOf(area.top, area.left, area.bottom, area.right).map { (it * 1000).roundToInt() }

        private fun item(block: Block, size: Float, shrink: Float): Item? {
            if (block.kind == BlockKind.RULE) return Item(block, height = size)
            if (block.kind == BlockKind.PHOTO) {
                val (t, l, b, r) = block.box.map { it / 1000f }
                val picture = crop(Area(l, t, r, b)) ?: return null
                var wide = minOf((r - l) * width, textWidth.toFloat()) * shrink
                var high = wide * picture.height / picture.width
                val limit = (bottom - top) * shrink
                if (high > limit) {
                    wide *= limit / high
                    high = limit
                }
                return Item(block, picture = picture, width = wide, height = high)
            }
            val heading = block.kind == BlockKind.TITLE || block.kind == BlockKind.SECTION
            val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
                textSize = size * when (block.kind) {
                    BlockKind.TITLE -> 1.5f
                    BlockKind.SECTION -> 1.2f
                    else -> 1f
                }
                typeface = if (heading) fonts.bold else fonts.plain
            }
            val layout = StaticLayout.Builder.obtain(block.text, 0, block.text.length, paint, textWidth)
                .setTextDirection(if (rightToLeft) TextDirectionHeuristics.RTL else TextDirectionHeuristics.LTR)
                .setAlignment(
                    if (block.centered) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
                )
                .setJustificationMode(
                    if (block.kind == BlockKind.TEXT && !block.centered) Layout.JUSTIFICATION_MODE_INTER_WORD
                    else Layout.JUSTIFICATION_MODE_NONE
                )
                // Amiri already leaves room between its lines
                .setLineSpacing(0f, if (rightToLeft) 0.95f else 1.2f)
                .build()
            return Item(block, text = layout, height = layout.height.toFloat())
        }

        private fun heightOf(items: List<Item>, size: Float) =
            items.sumOf { (it.height + size * 0.4f).toDouble() }.toFloat()

        /** Draws one page of the original and returns the number of the last sheet used. */
        fun draw(translated: PageText): Int {
            var page = open(translated)
            // A page without writing, or one that could not be translated, is shown as it is
            if (translated.body.none { it.text.isNotBlank() } && translated.notes.isEmpty()) {
                page.canvas.drawBitmap(image, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), smooth)
                document.finishPage(page)
                return number
            }
            val content = withPictures(translated)

            // Letters like those of the original, Arabic ones a little larger as printers set them
            val usual = look.line?.let { (it * height * 1.1f).coerceIn(width * 0.018f, width * 0.032f) }
                ?: (width * 0.022f)
            val start = usual * if (rightToLeft) 1.15f else 1f
            var size = start
            var shrink = 1f
            var body: List<Item> = emptyList()
            var notes: List<Item> = emptyList()
            fun needed(): Float {
                body = content.body.mapNotNull { item(it, size, shrink) }
                notes = content.notes.mapNotNull { item(it, size * 0.8f, shrink) }
                return heightOf(body, size) + heightOf(notes, size * 0.8f) +
                    if (content.notes.isEmpty()) 0f else size * 2
            }
            var total = needed()
            // Smaller letters first, then smaller pictures
            while (total > bottom - top && (size > usual * 0.55f || shrink > 0.6f)) {
                if (size > usual * 0.55f) size -= 0.3f * unit else shrink -= 0.1f
                total = needed()
            }
            var y = top
            fun turn() {
                document.finishPage(page)
                page = open(translated)
                y = top
            }

            fun place(item: Item, gap: Float) {
                val picture = item.picture
                val layout = item.text
                if (picture != null) {
                    if (y + item.height > bottom + 1 && y > top) turn()
                    val x = (width - item.width) / 2
                    page.canvas.drawBitmap(picture, null, RectF(x, y, x + item.width, y + item.height), smooth)
                    y += item.height + gap * 0.6f
                } else if (layout == null) {
                    rule(page.canvas, y + gap / 2, textWidth.toFloat())
                    y += gap
                } else {
                    var from = 0
                    while (from < layout.lineCount) {
                        val first = layout.getLineTop(from)
                        var end = from
                        while (end < layout.lineCount && y + layout.getLineBottom(end) - first <= bottom + 1) end++
                        if (end == from) {
                            if (y > top) {
                                turn()
                                continue
                            }
                            end = from + 1
                        }
                        val high = layout.getLineBottom(end - 1) - first
                        page.canvas.save()
                        page.canvas.translate(leftMargin, y - first)
                        page.canvas.clipRect(0, first, textWidth, first + high)
                        layout.draw(page.canvas)
                        page.canvas.restore()
                        y += high
                        from = end
                    }
                    y += gap * 0.4f
                }
            }

            body.forEach { place(it, size) }
            if (notes.isNotEmpty()) {
                // Footnotes sit at the foot of the page, as in a book
                y = maxOf(y + size * 0.5f, bottom - heightOf(notes, size * 0.8f) - size)
                rule(page.canvas, y, textWidth / 3f)
                y += size
                notes.forEach { place(it, size * 0.8f) }
            }
            document.finishPage(page)
            return number
        }

        private fun rule(canvas: Canvas, y: Float, length: Float) {
            val x = if (rightToLeft) leftMargin + textWidth - length else leftMargin
            canvas.drawLine(x, y, x + length, y, line)
        }

        private fun open(content: PageText): PdfDocument.Page {
            number++
            val page = document.startPage(PdfDocument.PageInfo.Builder(width, height, number).create())
            val small = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
                textSize = 9f * unit
                textAlign = Paint.Align.CENTER
                typeface = fonts.plain
            }
            if (content.header.isNotEmpty()) {
                page.canvas.drawText(content.header.take(90), width / 2f, height * 0.045f, small)
            }
            if (content.printedNumber.isNotEmpty()) {
                page.canvas.drawText(content.printedNumber, width / 2f, height * 0.962f, small)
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
