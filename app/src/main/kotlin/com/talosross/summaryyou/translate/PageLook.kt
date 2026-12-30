package com.talosross.summaryyou.translate

/** A part of a page, each side as a share of the page's width or height. */
internal data class Area(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    fun overlaps(other: Area) =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom
}

/**
 * What the original page looks like: its margins, the height of its lines of writing (share of the
 * page height, or null), how far down its text goes, and its pictures.
 */
internal data class PageLook(
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
    val line: Float?,
    val fill: Float,
    val pictures: List<Area>
)

/** Reads the look of a page from the dots that are not paper: ink[y * width + x]. */
internal fun lookOf(width: Int, height: Int, ink: BooleanArray): PageLook {
    // Unbroken bands of rows that hold something
    val bands = mutableListOf<IntRange>()
    var start = -1
    for (y in 0..height) {
        val used = y < height && (0 until width).any { ink[y * width + it] }
        if (used && start < 0) start = y
        if (!used && start >= 0) {
            bands.add(start until y)
            start = -1
        }
    }
    val heights = bands.map { it.count() }.filter { it in 3..height / 20 }.sorted()
    val line = if (heights.size >= 5) heights[heights.size / 2] else null

    fun columns(rows: IntRange): IntRange? {
        var first = width
        var last = -1
        for (y in rows) for (x in 0 until width) if (ink[y * width + x]) {
            first = minOf(first, x)
            last = maxOf(last, x)
        }
        return if (last < 0) null else first..last
    }

    // A picture is much taller than a line of writing, and mostly covered: a table is not
    val pictures = mutableListOf<IntRange>()
    val areas = mutableListOf<Area>()
    for (band in bands) {
        if (band.count() < maxOf((line ?: 0) * 4, height / 14)) continue
        val across = columns(band) ?: continue
        if (across.count() < width / 8) continue
        var covered = 0
        for (y in band) for (x in across) if (ink[y * width + x]) covered++
        if (covered < 0.4f * band.count() * across.count()) continue
        pictures.add(band)
        areas.add(
            Area(
                across.first.toFloat() / width, band.first.toFloat() / height,
                (across.last + 1f) / width, (band.last + 1f) / height
            )
        )
    }

    // The running header and the page number, at the very edges, do not set the margins
    val text = bands.filter {
        it !in pictures && it.first > height * 0.07f && it.last < height * 0.93f
    }
    val spans = text.mapNotNull { columns(it) }
    if (spans.size < 5) {
        // A title page or a dedication starts where it does in the original
        val first = listOfNotNull(text.firstOrNull()?.first, pictures.firstOrNull()?.first).minOrNull()
        val start = first?.let { (it.toFloat() / height).coerceIn(0.06f, 0.6f) } ?: 0.085f
        return PageLook(0.1f, 0.1f, start, 0.085f, line?.let { it.toFloat() / height }, 0f, areas)
    }
    val left = (spans.minOf { it.first }.toFloat() / width).coerceIn(0.05f, 0.2f)
    val right = (1f - (spans.maxOf { it.last } + 1f) / width).coerceIn(0.05f, 0.2f)
    val top = (text.first().first.toFloat() / height).coerceIn(0.06f, 0.3f)
    val fill = ((text.last().last.toFloat() / height - top) / (1f - 2 * 0.085f)).coerceIn(0f, 1f)
    return PageLook(left, right, top, 0.085f, line?.let { it.toFloat() / height }, fill, areas)
}

/** Gives every page the margins and letters that most pages with enough writing have. */
internal fun shared(looks: List<PageLook>): List<PageLook> {
    val written = looks.filter { it.line != null && it.fill > 0f }
    if (written.isEmpty()) return looks
    fun usual(value: (PageLook) -> Float) = written.map(value).sorted()[written.size / 2]
    val left = usual { it.left }
    val right = usual { it.right }
    val top = usual { it.top }
    val line = usual { it.line ?: 0f }
    return looks.map {
        // A chapter that opens low on its page keeps its blank head
        val head = if (it.top > top + 0.08f) it.top else top
        it.copy(left = left, right = right, top = head, line = line)
    }
}
