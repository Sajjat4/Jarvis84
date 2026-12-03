package com.jarvis.assistant.vision.camera

import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class VisionRestAnalysisResult(
    val marks: List<VisionMark>,
    val mathSteps: List<MathStep>,
    val summary: String
)

/**
 * Gemini Vision REST fallback client used when Live WebSocket is inactive or on explicit capture.
 * Returns normalized 0..1 bounding boxes with typed object classifications and math steps.
 */
object GeminiVisionRestClient {

    private const val TAG = "GeminiVisionRest"
    private const val ENDPOINT =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"

    private val visionPool = okhttp3.ConnectionPool(4, 3, TimeUnit.MINUTES)

    private val client: OkHttpClient by lazy {
        com.jarvis.assistant.automation.network.NetworkRecoveryManager.registerConnectionPoolReset(
            "GeminiVisionRestClient"
        ) {
            runCatching { visionPool.evictAll() }
        }
        com.jarvis.assistant.network.HttpClientProvider.newBuilder()
            .connectionPool(visionPool)
            .retryOnConnectionFailure(true)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(24, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    suspend fun analyzeFrame(
        jpegBytes: ByteArray,
        apiKey: String,
        focusHint: String = "",
        yellowCircle: YellowCircleAnnotation? = null
    ): VisionRestAnalysisResult? = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty() || jpegBytes.isEmpty()) return@withContext null

        val startedMs = System.currentTimeMillis()
        val prompt = buildString {
            append(
                "Analyze this camera image in Unified ALL-Target Real-Time Mode and simultaneously detect ALL prominent visible People, Hands, Pens/handheld tools, General Objects, and key Text with tight shape-hugging geometry. " +
                    "Return strict JSON only with schema: " +
                    "{\"summary\":\"short natural Bengali summary\",\"objects\":[{\"id\":\"obj_1\",\"label\":\"short 1-2 word name\",\"category\":\"pen|phone|keys|book|plant|hand|person|text|object\"," +
                    "\"type\":\"hand|person|finger_tip|small_object|elongated_object|book|table|object_box|page_number|line|word|digit|math_expression\"," +
                    "\"shape\":\"dot_with_ring|rounded_rect|circle|line_highlight|capsule|polygon\"," +
                    "\"confidence\":0.92,\"angle_deg\":0.0,\"points\":[[0.0,0.0]],\"landmarks\":[{\"name\":\"wrist\",\"x\":0.0,\"y\":0.0}],\"correction_of_id\":\"\"," +
                    "\"left\":0.0,\"top\":0.0,\"right\":0.0,\"bottom\":0.0}], " +
                    "\"math_steps\":[{\"step\":1,\"expression\":\"...\",\"explanation\":\"...\"}]}. " +
                    "Strict shape-accurate & compact rules: " +
                    "(1) Person/Body -> type='person', shape='polygon' with 6-12 tight body silhouette 'points' tracing head, shoulders, arms, and torso AND anatomical 'landmarks' (nose, left_shoulder, right_shoulder, left_elbow, right_elbow, left_wrist, right_wrist, left_hip, right_hip) positioned directly on the person's actual body, NEVER a loose offset square box! " +
                    "(2) Hand -> type='hand', shape='polygon' with tight hand silhouette 'points' AND finger joint 'landmarks' (wrist, thumb_mcp, thumb_tip, index_mcp, index_pip, index_tip, middle_mcp, middle_pip, middle_tip, ring_mcp, ring_pip, ring_tip, pinky_mcp, pinky_pip, pinky_tip). Individual fingertips/pins -> type='finger_tip'/'small_object', shape='dot_with_ring'. " +
                    "(3) Pens, pencils, markers, styluses, rulers, cables -> type='elongated_object', shape='capsule' with accurate 'angle_deg' (-180..180) and tight 'points' contour. " +
                    "(4) General Objects (phones, books, notebooks, keys, cups, plants, boxes, bags) -> keep markers compact and clean: shape='polygon' with tight 4-8 edge 'points' OR tight 'rounded_rect', and ultra-short 1-2 word 'label' ('Pen', 'Phone', 'Book', 'Keys', 'Cup', 'Hand', 'Person'). " +
                    "(5) Text words/digits -> 'circle'; lines -> 'line_highlight'; equations -> 'math_expression' with math_steps. " +
                    "(6) STRICT ZERO-HALLUCINATION RULE: Mark ONLY physical objects, people, hands, or text that are genuinely and clearly visible in the image. If the camera shows an empty wall, blank desk, dark frame, or uniform empty surface, you MUST return \"objects\": [] and state honestly that nothing is visible. NEVER guess, invent, or place phantom marks! " +
                    "All coordinates MUST be exact 0.0..1.0 normalized positions on the image."
            )
            if (yellowCircle != null) {
                append(" ")
                append(yellowCircle.focusHintPrompt())
            }
            if (focusHint.isNotBlank()) {
                append(" User instruction: $focusHint")
            }
        }

        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply {
                            put("text", prompt)
                        })
                        put(JSONObject().apply {
                            put("inline_data", JSONObject().apply {
                                put("mime_type", "image/jpeg")
                                put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                            })
                        })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.12)
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingBudget", 0)
                })
            })
        }

        val req = Request.Builder()
            .url("$ENDPOINT?key=$cleanKey")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val result = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Vision REST failed HTTP ${resp.code}")
                    return@runCatching null
                }
                val body = resp.body?.string().orEmpty()
                parseGeminiVisionResponse(body)
            }
        }.onFailure {
            Log.w(TAG, "Vision REST exception: ${it.message}")
        }.getOrNull()

        val durationMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)
        com.jarvis.assistant.diagnostics.JarvisDiagnosticsLogger.logProcessingStage(
            stage = "vision_rest_analyze",
            waitReason = if (result == null) "network_or_parse_failed" else "gemini_vision_rest_rtt",
            action = "analyze_camera_frame",
            durationMs = durationMs,
            modelOrProvider = "gemini-2.5-flash",
            verified = result != null,
            detail = "bytes=${jpegBytes.size}, marks=${result?.marks?.size ?: 0}, focus='${focusHint.take(40)}'"
        )
        result
    }

    /**
     * Visually grounds one or more targets directly on a clean Screen Share screenshot using
     * gemini-2.5-flash (when Accessibility bounds are unavailable or visual calibration is needed).
     */
    suspend fun groundScreenTargets(
        jpegBytes: ByteArray,
        apiKey: String,
        targetQueries: List<String>,
        categories: List<com.jarvis.assistant.teaching.HighlightCategory> = emptyList()
    ): List<com.jarvis.assistant.teaching.ExternalHighlightBox> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        val queries = targetQueries.map { it.trim() }.filter { it.isNotBlank() }
        if (cleanKey.isEmpty() || jpegBytes.isEmpty() || queries.isEmpty()) return@withContext emptyList()

        val prompt = buildString {
            append(
                "Locate each requested UI element, word, sentence, digit, icon, or visual object on this phone screenshot with tight normalized 0.0..1.0 coordinates. " +
                    "Return strict JSON only: " +
                    "{\"targets\":[{\"index\":0,\"label\":\"...\",\"shape\":\"rounded_box|circle|focused_dot|capsule|polygon\"," +
                    "\"angle_deg\":0.0,\"points\":[[0.0,0.0]],\"left\":0.0,\"top\":0.0,\"right\":0.0,\"bottom\":0.0}]}. " +
                    "Coordinates MUST hug only the exact target text/icon/object cleanly (never the full card or entire paragraph unless requested). " +
                    "Targets to locate: "
            )
            queries.forEachIndexed { idx, q ->
                if (idx > 0) append("; ")
                append("[$idx] \"$q\"")
            }
        }

        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply { put("text", prompt) })
                        put(JSONObject().apply {
                            put("inline_data", JSONObject().apply {
                                put("mime_type", "image/jpeg")
                                put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                            })
                        })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.08)
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingBudget", 0)
                })
            })
        }

        val req = Request.Builder()
            .url("$ENDPOINT?key=$cleanKey")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val raw = runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching ""
                val body = resp.body?.string().orEmpty()
                val root = JSONObject(body)
                val parts = root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                val sb = StringBuilder()
                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        sb.append(parts.optJSONObject(i)?.optString("text", "").orEmpty())
                    }
                }
                sb.toString()
            }
        }.getOrDefault("")

        val cleaned = raw.replace("```json", "").replace("```", "").trim()
        if (cleaned.isBlank()) return@withContext emptyList()
        val obj = runCatching { JSONObject(cleaned) }.getOrNull() ?: return@withContext emptyList()
        val arr = obj.optJSONArray("targets") ?: return@withContext emptyList()
        val out = mutableListOf<com.jarvis.assistant.teaching.ExternalHighlightBox>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val norm = com.jarvis.assistant.teaching.TeachingCoordinateParser.parseNormalizedBox(
                item,
                treatMissingSizeAsPoint = true
            ) ?: continue
            val idx = item.optInt("index", i).coerceIn(0, (queries.size - 1).coerceAtLeast(0))
            val cat = categories.getOrElse(idx) { com.jarvis.assistant.teaching.HighlightCategory.IMPORTANT }
            val shape = com.jarvis.assistant.teaching.SelectionShapeKind.fromWire(item.optString("shape"))
            val pts = com.jarvis.assistant.teaching.TeachingCoordinateParser.parsePointsNorm01(item)
            val angle = com.jarvis.assistant.teaching.TeachingCoordinateParser.parseAngleDeg(item)
            out += com.jarvis.assistant.teaching.ExternalHighlightBox(
                id = "vg_$idx",
                normBounds = norm,
                category = cat,
                label = item.optString("label").ifBlank { queries.getOrElse(idx) { "" } },
                preferredShape = shape,
                pointsNorm = pts,
                angleDeg = angle
            )
        }
        out
    }

    /**
     * Multi-target visual scene analyzer for Screen Share ("Aladdin Mode"): detects and marks
     * all relevant visible objects, hands/fingertips, text lines, or icons in serial order
     * using cleanScreenCapture snapshots (no Accessibility required).
     */
    suspend fun analyzeScreenScene(
        jpegBytes: ByteArray,
        apiKey: String,
        instruction: String = ""
    ): VisionRestAnalysisResult? = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty() || jpegBytes.isEmpty()) return@withContext null
        val prompt = com.jarvis.assistant.teaching.VisualMarkingIntentPolicy.buildScreenAutoMarkPrompt(instruction)
        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().apply { put("text", prompt) })
                        put(JSONObject().apply {
                            put("inline_data", JSONObject().apply {
                                put("mime_type", "image/jpeg")
                                put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                            })
                        })
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("responseMimeType", "application/json")
                put("temperature", 0.10)
                put("thinkingConfig", JSONObject().apply {
                    put("thinkingBudget", 0)
                })
            })
        }
        val req = Request.Builder()
            .url("$ENDPOINT?key=$cleanKey")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching null
                parseGeminiVisionResponse(resp.body?.string().orEmpty())
            }
        }.getOrNull()
    }

    internal fun parseGeminiVisionResponse(rawBody: String): VisionRestAnalysisResult? {
        if (rawBody.isBlank()) return null
        val root = runCatching { JSONObject(rawBody) }.getOrNull() ?: return null
        val candidates = root.optJSONArray("candidates") ?: return parseStructuredJsonText(rawBody)
        val firstCand = candidates.optJSONObject(0) ?: return null
        val content = firstCand.optJSONObject("content") ?: return null
        val parts = content.optJSONArray("parts") ?: return null
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val t = parts.optJSONObject(i)?.optString("text", "").orEmpty()
            if (t.isNotBlank()) sb.append(t)
        }
        return parseStructuredJsonText(sb.toString())
    }

    internal fun parseStructuredJsonText(jsonText: String): VisionRestAnalysisResult? {
        val cleaned = jsonText
            .replace("```json", "")
            .replace("```", "")
            .trim()
        if (cleaned.isBlank()) return null
        val obj = runCatching { JSONObject(cleaned) }.getOrNull() ?: return null
        val objectsArr = obj.optJSONArray("objects") ?: JSONArray()
        val marks = mutableListOf<VisionMark>()
        for (i in 0 until objectsArr.length()) {
            val item = objectsArr.optJSONObject(i) ?: continue
            val norm = com.jarvis.assistant.teaching.TeachingCoordinateParser.parseNormalizedBox(
                item,
                treatMissingSizeAsPoint = true
            ) ?: continue
            val type = VisionObjectType.fromWire(item.optString("type"))
            val pointsNorm = com.jarvis.assistant.teaching.TeachingCoordinateParser.parsePointsNorm01(item)
            val landmarks = com.jarvis.assistant.teaching.TeachingCoordinateParser.parseLandmarks01(item)
            val landmarkEdges = com.jarvis.assistant.teaching.TeachingCoordinateParser.inferLandmarkEdges(landmarks, type)
            val angleDeg = com.jarvis.assistant.teaching.TeachingCoordinateParser.parseAngleDeg(item)
            val conf = item.optDouble("confidence", 0.9).toFloat().coerceIn(0.1f, 1f)
            val catTag = item.optString("category", "").trim()
            val explicitShape = VisionShapeKind.fromWire(item.optString("shape")) ?: when {
                pointsNorm.size >= 3 -> VisionShapeKind.POLYGON
                kotlin.math.abs(angleDeg) > 6f -> VisionShapeKind.CAPSULE
                else -> type.defaultShape()
            }
            val id = item.optString("id").ifBlank { "vision_$i" }
            val label = item.optString("label").trim()
            val correctionOfId = item.optString("correction_of_id", "").trim()
            marks += VisionMark(
                id = id,
                leftNorm = norm.left,
                topNorm = norm.top,
                rightNorm = norm.right,
                bottomNorm = norm.bottom,
                label = label,
                type = type,
                shape = explicitShape,
                confidence = conf,
                correctionOfId = correctionOfId,
                pointsNorm = pointsNorm,
                angleDeg = angleDeg,
                stableId = id,
                categoryTag = catTag,
                landmarks = landmarks,
                landmarkEdges = landmarkEdges
            )
        }
        val mathArr = obj.optJSONArray("math_steps") ?: JSONArray()
        val steps = mutableListOf<MathStep>()
        for (i in 0 until mathArr.length()) {
            val stepObj = mathArr.optJSONObject(i) ?: continue
            val expr = stepObj.optString("expression").trim()
            val expl = stepObj.optString("explanation").trim()
            if (expr.isNotBlank() || expl.isNotBlank()) {
                steps += MathStep(
                    stepNumber = stepObj.optInt("step", i + 1),
                    expression = expr,
                    explanation = expl
                )
            }
        }
        return VisionRestAnalysisResult(
            marks = marks,
            mathSteps = steps,
            summary = obj.optString("summary", "").trim()
        )
    }
}
