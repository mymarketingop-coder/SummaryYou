package com.talosross.summaryyou.translate

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.util.Base64
import android.util.Log
import androidx.core.graphics.createBitmap
import com.talosross.summaryyou.R
import com.talosross.summaryyou.llm.tools.getFileName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

enum class TargetLanguage(val code: String, val promptName: String, val rightToLeft: Boolean) {
    FRENCH("fr", "French", false),
    ARABIC("ar", "Modern Standard Arabic (العربية الفصحى), with no dialect words", true)
}

data class TranslationState(
    val running: Boolean = false,
    val message: String = "",
    val progress: Float = 0f,
    val result: Uri? = null
)

private const val PAGES_PER_REQUEST = 4
private const val PARALLEL = 3
private const val TAG = "PdfTranslator"

/**
 * Translates a whole PDF with Gemini. The pages are sent as pictures, so scanned pages, columns
 * and any script are read in their natural order. Each finished part is kept on the phone, so a
 * translation stopped by the free quota goes on where it was.
 */
object PdfTranslator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val _state = MutableStateFlow(TranslationState())
    val state = _state.asStateFlow()

    fun start(context: Context, uri: Uri, language: TargetLanguage, apiKey: String) {
        if (job?.isCompleted == false) return
        val app = context.applicationContext
        _state.value = TranslationState(true, app.getString(R.string.translate_preparing))
        job = scope.launch {
            try {
                run(app, uri, language, Gemini(apiKey))
            } catch (e: CancellationException) {
                _state.value = TranslationState(message = app.getString(R.string.translate_cancelled))
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Translation failed", e)
                val reason = if (e is UnknownHostException) app.getString(R.string.translate_no_network)
                else e.message.orEmpty().take(200)
                _state.value = TranslationState(message = app.getString(R.string.translate_failed, reason))
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    private suspend fun run(app: Context, uri: Uri, language: TargetLanguage, gemini: Gemini) {
        val name = getFileName(app, uri).removeSuffix(".pdf").ifBlank { "document" }
        // A copy: the right to read the chosen file ends when the app is closed
        val input = File(app.cacheDir, "translate_input.pdf")
        app.contentResolver.openInputStream(uri)?.use { from -> input.outputStream().use { from.copyTo(it) } }
            ?: throw IOException(app.getString(R.string.translate_unreadable))
        val pages = android.os.ParcelFileDescriptor.open(input, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            .use { file ->
                PdfRenderer(file).use { pdf ->
                    translateAll(app, pdf, name, input.length(), language, gemini)
                }
            }
        _state.value = TranslationState(true, app.getString(R.string.translate_writing), 0.98f)
        val result = BookWriter.write(app, "$name (${language.code})", pages, input, language.rightToLeft)
        val failed = pages.indices.filter { pages[it] == null }.map { it + 1 }
        val message = if (failed.isEmpty()) app.getString(R.string.translate_done)
        else app.getString(R.string.translate_done_except, failed.joinToString(", "))
        _state.value = TranslationState(message = message, progress = 1f, result = result)
    }

    /** One text per page, null for those that could not be translated. */
    private suspend fun translateAll(
        app: Context,
        pdf: PdfRenderer,
        name: String,
        size: Long,
        language: TargetLanguage,
        gemini: Gemini
    ): List<String?> = coroutineScope {
        val pages = pdf.pageCount
        val done = File(app.filesDir, "translations/${name.hashCode()}_${size}_${language.code}_v4")
        done.mkdirs()
        fun kept(page: Int) = File(done, "$page.txt")
        fun report() {
            val ready = (0 until pages).count { kept(it).exists() }
            _state.value = TranslationState(
                true, app.getString(R.string.translate_progress, ready, pages), 0.95f * ready / pages
            )
        }
        report()
        // Groups of pages that follow each other
        val groups = mutableListOf<MutableList<Int>>()
        for (page in (0 until pages).filter { !kept(it).exists() }) {
            val group = groups.lastOrNull()
            if (group != null && group.size < PAGES_PER_REQUEST && group.last() == page - 1) group.add(page)
            else groups.add(mutableListOf(page))
        }
        val turns = Semaphore(PARALLEL)
        // Only one page can be drawn at a time
        val drawing = Mutex()
        var failure: Exception? = null
        groups.map { group ->
            async {
                turns.withPermit {
                    if (failure != null) return@withPermit
                    try {
                        val drawn = drawing.withLock { group.map { it to render(pdf, it) } }
                        // A cover or a plate stays as it is in the original: nothing is asked
                        val (plates, written) = drawn.partition { it.second.plate }
                        plates.forEach { kept(it.first).writeText("") }
                        // A page that failed is not kept: it is tried again the next time
                        if (written.isNotEmpty()) {
                            translate(gemini, written.map { it.second }, language).forEachIndexed { i, text ->
                                if (text != null) kept(written[i].first).writeText(text)
                            }
                        }
                        report()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        // The groups already on their way are still finished and kept
                        failure = e
                    }
                }
            }
        }.awaitAll()
        failure?.let { throw it }
        (0 until pages).map { page -> kept(page).takeIf { it.exists() }?.readText() }
    }

    /**
     * A page as sent to the service; [inked] says that something is on it, [plate] that it is mostly
     * dark, as a cover or a full-page photograph is and a page of writing never is.
     */
    private class Picture(val jpeg: String, val inked: Boolean, val plate: Boolean)

    private fun render(pdf: PdfRenderer, number: Int): Picture = pdf.openPage(number).use { page ->
        val scale = minOf(1100f / page.width, 1600f / page.height)
        val image = createBitmap((page.width * scale).toInt(), (page.height * scale).toInt())
        image.eraseColor(Color.WHITE)
        page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        val dots = IntArray(image.width * image.height)
        image.getPixels(dots, 0, image.width, 0, 0, image.width, image.height)
        val dark = dots.count { Color.red(it) < 140 }
        val inked = dark > dots.size / 200
        val plate = dark > dots.size * 0.35
        val jpeg = ByteArrayOutputStream()
        image.compress(Bitmap.CompressFormat.JPEG, 70, jpeg)
        image.recycle()
        Picture(Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP), inked, plate)
    }

    private fun prompt(count: Int, language: TargetLanguage) =
        "These are $count consecutive pages of a book, one picture per page. Translate ALL their text into " +
            "${language.promptName}. Translate like an experienced literary translator: understand each sentence " +
            "and give its real meaning as a native writer would write it, never word by word, with the natural " +
            "word order and idioms of that language, keeping the author's tone and using the same term for the " +
            "same thing. Stay faithful: never summarize, skip or add anything, and leave no sentence in the " +
            "original language. Keep the pages strictly apart: never move text from one page to another; a " +
            "sentence cut at the edge of a page must read naturally in its two parts. " +
            "Start every page, even a blank one, with a line '@@PAGE k', k being 1 to $count. " +
            "Then, if the page shows them, '@@NUMBER' and the printed page number, and '@@HEADER' and the " +
            "running header. Then the main text: '# ' for chapter titles and the large title of a title page only, '## ' for section titles, '- ' " +
            "for list items, one '| cell | cell |' line per table row, one line per paragraph, and '@@RULE' " +
            "where a horizontal line separates parts of the text. " +
            "Put '>> ' at the start of every line that is centred on the page. " +
            "Where a photograph, logo, drawing, map or chart stands, put a line '@@PHOTO ymin xmin ymax xmax' with " +
            "its box in thousandths of the page, in its place among the paragraphs. The writing that is part of " +
            "a picture or logo stays in the picture: do not write it again. " +
            "Use no other writing system than that of ${language.promptName}, except for names printed in " +
            "Latin letters. Never add notes, brackets, explanations or a second version of a sentence. " +
            "If the page has footnotes or annexes set apart at its foot, put a line '@@NOTES' and then them, " +
            "with the same reference marks. Write these markers exactly as shown, each alone on its line, never " +
            "translated. Return only this."

    /** One text per page, or null. A page that did not come back well is asked again alone. */
    private suspend fun translate(
        gemini: Gemini,
        pictures: List<Picture>,
        language: TargetLanguage
    ): List<String?> {
        val answer = gemini.ask(prompt(pictures.size, language), pictures.map { it.jpeg })
        var found = splitPages(answer.text)
        if (pictures.size == 1 && found.isEmpty()) found = mapOf(1 to answer.text)
        // The page being written when the answer was cut off is not whole
        if (!answer.complete && found.isNotEmpty()) found = found - found.keys.max()
        return pictures.mapIndexed { i, picture ->
            fun good(text: String) = isTranslated(text, language.rightToLeft, picture.inked)
            var text = found[i + 1]?.takeIf(::good)
            var attempt = 1
            while (text == null && attempt <= 2) {
                val again = gemini.ask(prompt(1, language), listOf(picture.jpeg), attempt++)
                val alone = splitPages(again.text)[1] ?: again.text
                if (again.complete && good(alone)) text = alone
            }
            text
        }
    }

    private data class Answer(val text: String, val complete: Boolean)

    private class Gemini(private val key: String) {
        // The best translator is asked first; a busy model rests a while
        @Volatile
        private var models = listOf(
            "gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite", "gemini-3.1-flash-lite"
        )
        private val resting = ConcurrentHashMap<String, Long>()

        /** Tries each model in turn; waits a minute between rounds, for the limit per minute. */
        suspend fun ask(prompt: String, images: List<String>, skip: Int = 0): Answer {
            val parts = JSONArray().put(JSONObject().put("text", prompt))
            images.forEach {
                parts.put(
                    JSONObject().put(
                        "inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", it)
                    )
                )
            }
            val request = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            val plain = request.toString().toByteArray()
            // Translating needs little reflection, and with little the answer comes much sooner
            val quick = request.put(
                "generationConfig",
                JSONObject().put("thinkingConfig", JSONObject().put("thinkingLevel", "low"))
            ).toString().toByteArray()
            val reasons = mutableListOf<String>()
            for (round in 0..2) {
                val usable = models.filter { (resting[it] ?: 0L) < System.currentTimeMillis() }.ifEmpty { models }
                // A second try on a page starts with another model
                for (model in usable.indices.map { usable[(it + skip) % usable.size] }) {
                    currentCoroutineContext().ensureActive()
                    val (code, text) = try {
                        val first = post(model, quick)
                        if (first.first == 400) post(model, plain) else first
                    } catch (e: UnknownHostException) {
                        throw e
                    } catch (e: IOException) {
                        0 to ""
                    }
                    if (code == 200) {
                        return read(text)
                    }
                    val message = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                        .getOrDefault(if (code == 0) "timeout" else "")
                    reasons.add("$code ${message.take(80)}")
                    if (code == 401 || code == 403) throw IOException(reasons.last())
                    if (code == 404 && models.size > 1) models = models - model
                    else resting[model] = System.currentTimeMillis() + 60_000
                }
                if (round < 2) delay(if (round == 0) 20_000L else 65_000L)
            }
            throw IOException(reasons.takeLast(models.size).joinToString(" | "))
        }

        private fun post(model: String, body: ByteArray): Pair<Int, String> {
            val connection = URL(
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            ).openConnection() as HttpURLConnection
            return try {
                connection.requestMethod = "POST"
                connection.connectTimeout = 30_000
                connection.readTimeout = 150_000
                connection.doOutput = true
                connection.setRequestProperty("x-goog-api-key", key)
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body) }
                val code = connection.responseCode
                val stream = if (code == 200) connection.inputStream else connection.errorStream
                code to (stream?.bufferedReader()?.use { it.readText() }.orEmpty())
            } finally {
                connection.disconnect()
            }
        }

        private fun read(response: String): Answer {
            val candidate = JSONObject(response).optJSONArray("candidates")?.optJSONObject(0)
                ?: return Answer("", false)
            val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
            val text = (0 until parts.length()).joinToString("") {
                val part = parts.getJSONObject(it)
                if (part.optBoolean("thought")) "" else part.optString("text")
            }
            return Answer(text.trim(), candidate.optString("finishReason") == "STOP")
        }
    }
}
