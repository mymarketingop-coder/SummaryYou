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
        val parts = android.os.ParcelFileDescriptor.open(input, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
            .use { file -> PdfRenderer(file).use { translateAll(app, it, name, input.length(), language, gemini) } }
        _state.value = TranslationState(true, app.getString(R.string.translate_writing), 0.98f)
        val result = BookWriter.write(app, "$name (${language.code})", parts, language.rightToLeft)
        _state.value = TranslationState(
            message = app.getString(R.string.translate_done), progress = 1f, result = result
        )
    }

    private suspend fun translateAll(
        app: Context,
        pdf: PdfRenderer,
        name: String,
        size: Long,
        language: TargetLanguage,
        gemini: Gemini
    ): List<String> = coroutineScope {
        val pages = pdf.pageCount
        val done = File(app.filesDir, "translations/${name.hashCode()}_${size}_${language.code}")
        done.mkdirs()
        val starts = (0 until pages step PAGES_PER_REQUEST).toList()
        fun part(first: Int) = File(done, "$first.txt")
        fun count() = starts.sumOf { if (part(it).exists()) minOf(PAGES_PER_REQUEST, pages - it) else 0 }
        fun report() {
            val ready = count()
            _state.value = TranslationState(
                true, app.getString(R.string.translate_progress, ready, pages), 0.95f * ready / pages
            )
        }
        report()
        val turns = Semaphore(PARALLEL)
        // Only one page can be drawn at a time
        val drawing = Mutex()
        var failure: Exception? = null
        starts.filter { !part(it).exists() }.map { first ->
            async {
                turns.withPermit {
                    if (failure != null) return@withPermit
                    try {
                        val images = drawing.withLock {
                            (first until minOf(first + PAGES_PER_REQUEST, pages)).map { render(pdf, it) }
                        }
                        val text = translate(app, gemini, images, first, language)
                        part(first).writeText(text)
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
        starts.map { part(it).readText() }
    }

    private fun render(pdf: PdfRenderer, number: Int): String = pdf.openPage(number).use { page ->
        val scale = minOf(1100f / page.width, 1600f / page.height)
        val image = createBitmap((page.width * scale).toInt(), (page.height * scale).toInt())
        image.eraseColor(Color.WHITE)
        page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        val jpeg = ByteArrayOutputStream()
        image.compress(Bitmap.CompressFormat.JPEG, 70, jpeg)
        image.recycle()
        Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)
    }

    /** Sends fewer pages at a time when the answer is cut off or refused. */
    private suspend fun translate(
        app: Context,
        gemini: Gemini,
        images: List<String>,
        firstPage: Int,
        language: TargetLanguage
    ): String {
        val prompt = "These are consecutive pages of one document. Translate ALL their text into " +
            "${language.promptName}. Translate completely: never summarize, skip or add anything. " +
            "Follow the natural reading order (columns, boxes, footnotes after their page). " +
            "Join lines into full paragraphs and join words cut at line ends. " +
            "Leave out running headers, footers and page numbers. " +
            "Format: '# ' for chapter titles, '## ' for section titles, '- ' for list items, " +
            "one '| cell | cell |' line per table row, and an empty line between paragraphs. " +
            "Return only the translation. " +
            "If the first page begins in the middle of a sentence, start your answer with [CONT]."
        val answer = gemini.ask(prompt, images)
        if (answer.complete) return answer.text
        if (images.size > 1) {
            val half = images.size / 2
            val start = translate(app, gemini, images.take(half), firstPage, language)
            val end = translate(app, gemini, images.drop(half), firstPage + half, language)
            return start + "\n\n" + end
        }
        return answer.text + "\n\n" + app.getString(R.string.translate_page_missing, firstPage + 1)
    }

    private data class Answer(val text: String, val complete: Boolean)

    private class Gemini(private val key: String) {
        @Volatile
        private var models = listOf(
            "gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemini-3.8-flash", "gemini-3.6-flash"
        )

        /** Tries each model in turn; waits a minute between rounds, for the limit per minute. */
        suspend fun ask(prompt: String, images: List<String>): Answer {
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
                for (model in models) {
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
                        // The model that works is asked first from now on
                        models = listOf(model) + (models - model)
                        return read(text)
                    }
                    val message = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                        .getOrDefault(if (code == 0) "timeout" else "")
                    reasons.add("$code ${message.take(80)}")
                    if (code == 401 || code == 403) throw IOException(reasons.last())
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
