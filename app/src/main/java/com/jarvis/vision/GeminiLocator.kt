package com.jarvis.vision

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class Det(
    val label: String,
    val cx: Float, val cy: Float,
    val w: Float, val h: Float,
    val shape: HlShape,
    val outline: List<Pt>
)

object GeminiLocator {
    private const val BASE = "https://generativelanguage.googleapis.com/v1beta/models/"

    private fun prompt(q: String) = """
You are a precise visual locator for a study and cooking assistant.
Find: "$q" in the image.
Return ONLY a JSON array. Each item:
{"label": string, "box_2d": [ymin, xmin, ymax, xmax], "shape": "dot"|"circle"|"round_rect"|"capsule"|"polygon", "outline": [[x,y], ...]}
Rules:
- All coordinates are integers 0-1000 relative to the full image.
- The box must be TIGHT around the visible object.
- shape: dot for tiny things (a word, a digit, a small item); circle for round things; capsule for long thin things; polygon only for clearly irregular silhouettes (then give 10-16 outline points clockwise, otherwise omit outline).
- If the request says all or is plural, mark every instance. Max 6 items, most important first.
- If nothing is visible return [].
""".trimIndent()

    suspend fun locate(jpeg: ByteArray, query: String, keys: List<String>, model: String): List<Det> =
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray()
                    .put(JSONObject().put("text", prompt(query)))
                    .put(JSONObject().put("inline_data", JSONObject()
                        .put("mime_type", "image/jpeg")
                        .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP)))))))
                .put("generationConfig", JSONObject()
                    .put("temperature", 0.1)
                    .put("responseMimeType", "application/json"))
                .toString()
            for (k in keys) {
                try {
                    return@withContext parse(post(model, k, body))
                } catch (e: Exception) {
                }
            }
            emptyList()
        }

    private fun post(model: String, key: String, body: String): String {
        val c = URL("$BASE$model:generateContent").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 8000
        c.readTimeout = 12000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("x-goog-api-key", key)
        c.outputStream.use { it.write(body.toByteArray()) }
        if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun parse(raw: String): List<Det> {
        val text = JSONObject(raw).getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0).getString("text")
        val arr = JSONArray(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
        val out = ArrayList<Det>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val b = o.getJSONArray("box_2d")
            val y0 = b.getDouble(0).toFloat() / 1000f
            val x0 = b.getDouble(1).toFloat() / 1000f
            val y1 = b.getDouble(2).toFloat() / 1000f
            val x1 = b.getDouble(3).toFloat() / 1000f
            val w = (x1 - x0).coerceAtLeast(0.01f)
            val h = (y1 - y0).coerceAtLeast(0.01f)
            var shape = runCatching { HlShape.valueOf(o.optString("shape", "round_rect").uppercase()) }
                .getOrDefault(HlShape.ROUND_RECT)
            val ol = ArrayList<Pt>()
            o.optJSONArray("outline")?.let { a ->
                for (j in 0 until a.length()) {
                    val p = a.getJSONArray(j)
                    ol.add(Pt(
                        ((p.getDouble(0).toFloat() / 1000f - x0) / w).coerceIn(0f, 1f),
                        ((p.getDouble(1).toFloat() / 1000f - y0) / h).coerceIn(0f, 1f)
                    ))
                }
            }
            if (shape == HlShape.POLYGON && ol.size < 6) shape = HlShape.ROUND_RECT
            out.add(Det(o.optString("label"), x0 + w / 2f, y0 + h / 2f, w, h, shape, ol))
        }
        return out
    }
}
