package com.talosross.summaryyou.llm

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

private const val HOST = "https://generativelanguage.googleapis.com"
private const val LARGEST = 2_000_000_000L

/**
 * Summarizes a video or a recording kept on the phone: the file is sent to Gemini's file store,
 * summarized, then deleted there.
 */
internal suspend fun summarizeVideo(
    context: Context,
    uri: Uri,
    apiKey: String,
    models: List<String?>,
    prompt: String
): String = withContext(Dispatchers.IO) {
    val type = context.contentResolver.getType(uri) ?: "video/mp4"
    val size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
    if (size <= 0) throw IOException("Cannot read this file")
    if (size > LARGEST) throw IOException("The video is larger than 2 GB")
    var file = upload(context, uri, type, size, apiKey)
    val name = file.getString("name")
    try {
        while (file.optString("state") == "PROCESSING") {
            delay(5_000)
            file = JSONObject(call("GET", "$HOST/v1beta/$name", apiKey))
        }
        if (file.optString("state") != "ACTIVE") throw IOException("Google could not read this video")
        val parts = JSONArray()
            .put(JSONObject().put("fileData", JSONObject().put("fileUri", file.getString("uri")).put("mimeType", type)))
            .put(JSONObject().put("text", prompt))
        val request = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            // Low resolution: three times fewer tokens of the free quota
            .put("generationConfig", JSONObject().put("mediaResolution", "MEDIA_RESOLUTION_LOW"))
            .toString()
        withModelFallback(models) { model ->
            ensureActive()
            text(call("POST", "$HOST/v1beta/models/$model:generateContent", apiKey, request))
        }
    } finally {
        runCatching { call("DELETE", "$HOST/v1beta/$name", apiKey) }
    }
}

private fun open(method: String, address: String, apiKey: String) =
    (URL(address).openConnection() as HttpURLConnection).apply {
        requestMethod = method
        connectTimeout = 30_000
        readTimeout = 600_000
        setRequestProperty("x-goog-api-key", apiKey)
    }

private fun HttpURLConnection.answer(): String {
    val code = responseCode
    if (code != 200) {
        val reason = errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
        throw IOException("Status code: $code ${reason.take(200)}")
    }
    return inputStream.bufferedReader().use { it.readText() }
}

private fun call(method: String, address: String, apiKey: String, body: String? = null): String {
    val connection = open(method, address, apiKey)
    return try {
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray()) }
        }
        connection.answer()
    } finally {
        connection.disconnect()
    }
}

private fun upload(context: Context, uri: Uri, type: String, size: Long, apiKey: String): JSONObject {
    val start = open("POST", "$HOST/upload/v1beta/files", apiKey)
    val address = try {
        start.doOutput = true
        start.setRequestProperty("X-Goog-Upload-Protocol", "resumable")
        start.setRequestProperty("X-Goog-Upload-Command", "start")
        start.setRequestProperty("X-Goog-Upload-Header-Content-Length", size.toString())
        start.setRequestProperty("X-Goog-Upload-Header-Content-Type", type)
        start.setRequestProperty("Content-Type", "application/json")
        start.outputStream.use { it.write("""{"file":{"display_name":"video"}}""".toByteArray()) }
        start.answer()
        start.getHeaderField("X-Goog-Upload-URL") ?: throw IOException("Google did not accept the video")
    } finally {
        start.disconnect()
    }
    val send = open("POST", address, apiKey)
    return try {
        send.doOutput = true
        send.setFixedLengthStreamingMode(size)
        send.setRequestProperty("X-Goog-Upload-Offset", "0")
        send.setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
        context.contentResolver.openInputStream(uri)?.use { from ->
            send.outputStream.use { from.copyTo(it) }
        } ?: throw IOException("Cannot read this file")
        JSONObject(send.answer()).getJSONObject("file")
    } finally {
        send.disconnect()
    }
}

private fun text(response: String): String {
    val parts = JSONObject(response).optJSONArray("candidates")?.optJSONObject(0)
        ?.optJSONObject("content")?.optJSONArray("parts") ?: JSONArray()
    val text = (0 until parts.length()).joinToString("") {
        val part = parts.getJSONObject(it)
        if (part.optBoolean("thought")) "" else part.optString("text")
    }.trim()
    if (text.isEmpty()) throw IOException("Google did not summarize this video")
    return text
}
