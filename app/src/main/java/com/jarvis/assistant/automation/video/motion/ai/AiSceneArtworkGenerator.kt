package com.jarvis.assistant.automation.video.motion.ai

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min

/**
 * Generates bespoke, prompt-specific scene vector compositions (.svg + .png) directly
 * from OpenRouter AI responses. Contains zero hardcoded template fallbacks: if AI returns
 * no key, network error, or empty/invalid artwork JSON, generation fails cleanly.
 */
object AiSceneArtworkGenerator {

    data class ArtworkBackground(
        val topHex: String,
        val bottomHex: String,
        val accentGlowHex: String,
        val glowX: Float = 0.72f,
        val glowY: Float = 0.28f
    )

    data class ArtworkElement(
        val type: String,
        val x: Float = 0f,
        val y: Float = 0f,
        val w: Float = 0f,
        val h: Float = 0f,
        val cx: Float = 0f,
        val cy: Float = 0f,
        val r: Float = 0f,
        val x1: Float = 0f,
        val y1: Float = 0f,
        val x2: Float = 0f,
        val y2: Float = 0f,
        val rx: Float = 0.02f,
        val progress: Float = 0.75f,
        val size: Float = 0.036f,
        val strokeWidth: Float = 3f,
        val alpha: Float = 1f,
        val closed: Boolean = false,
        val fillHex: String = "",
        val strokeHex: String = "",
        val label: String = "",
        val valueLabel: String = "",
        val align: String = "center",
        val points: List<Pair<Float, Float>> = emptyList()
    )

    data class AiArtworkSpec(
        val background: ArtworkBackground,
        val elements: List<ArtworkElement>,
        val modelUsed: String = ""
    )

    suspend fun generateAiArtworkFiles(
        client: OpenRouterClient,
        modelRepository: OpenRouterModelRepository,
        item: AssetManifestItem,
        scene: StoryboardScene?,
        direction: CreativeDirection,
        outputSvgFile: File,
        outputPngFile: File
    ): Result<String> {
        val candidates = modelRepository.getFailoverCandidates(OpenRouterStageRole.ASSET_PLANNER, maxAttempts = 2)
        if (candidates.isEmpty()) {
            return Result.failure(IllegalStateException("No OpenRouter model available for AI visual composition"))
        }

        val systemPrompt = """
            You are a Senior Motion Graphics Vector Illustrator & Data Visualizer.
            Design bespoke SVG-style composition primitives on a normalized 0.0..1.0 canvas tailored strictly to the scene content and user prompt.
            Output STRICT JSON only (no markdown fences, no commentary).

            Required JSON schema:
            {
              "background": {
                "topHex": "#090D16",
                "bottomHex": "#131C31",
                "accentGlowHex": "#00E5FF",
                "glowX": 0.72,
                "glowY": 0.28
              },
              "elements": [
                {
                  "type": "rect | circle | line | path | bar | ring | badge | text",
                  "x": 0.12, "y": 0.16, "w": 0.76, "h": 0.68, "rx": 0.03,
                  "cx": 0.5, "cy": 0.48, "r": 0.16,
                  "x1": 0.15, "y1": 0.5, "x2": 0.85, "y2": 0.5,
                  "points": [[0.18,0.72],[0.38,0.52],[0.62,0.60],[0.84,0.28]],
                  "closed": false,
                  "progress": 0.82,
                  "size": 0.04,
                  "strokeWidth": 4.0,
                  "alpha": 0.9,
                  "fillHex": "#111A2E",
                  "strokeHex": "#00E5FF",
                  "label": "Short domain label or metric",
                  "valueLabel": "Optional value like +340%",
                  "align": "center | left | right"
                }
              ]
            }

            Rules:
            - Create 7 to 16 rich, layered visual elements (frames, glow nodes, charts/rings with actual prompt numbers, connection paths, badges, and concise labels).
            - Never return an empty elements list.
            - Use exact domain metrics, words, and visual metaphors from the scene brief and creative direction palette.
            - Keep coordinates safely inside 0.05..0.95 so artwork has generous margins.
        """.trimIndent()

        val userPrompt = buildString {
            appendLine("ASSET CATEGORY: ${item.category.name}")
            appendLine("ASSET TITLE: ${item.title}")
            appendLine("ASPECT RATIO: ${item.aspectRatio}")
            appendLine("VISUAL PROMPT: ${item.prompt}")
            if (scene != null) {
                appendLine("SCENE SECTION: ${scene.sectionType}")
                appendLine("HEADLINE: ${scene.onScreenHeadline}")
                appendLine("SUBTEXT: ${scene.onScreenSubtext}")
                appendLine("VOICEOVER CONTEXT: ${scene.voiceoverText.take(360)}")
            }
            appendLine("BRAND PALETTE: primary=${direction.palettePrimaryHex}, secondary=${direction.paletteSecondaryHex}, accent=${direction.paletteAccentHex}, bg=${direction.paletteBgHex}")
            appendLine("VISUAL IDENTITY: ${direction.visualIdentity} | Tone: ${direction.tone}")
        }

        var lastError: Throwable? = null
        for (modelId in candidates) {
            val rawRes = client.completeJson(
                modelId = modelId,
                systemPrompt = systemPrompt,
                userPrompt = userPrompt,
                temperature = 0.72,
                maxTokens = 2200
            )
            if (rawRes.isFailure) {
                lastError = rawRes.exceptionOrNull()
                continue
            }
            val parsed = parseArtworkSpec(rawRes.getOrThrow(), modelId)
            if (parsed.isFailure) {
                lastError = parsed.exceptionOrNull()
                continue
            }
            val spec = parsed.getOrThrow()
            val (w, h) = parseDimensions(item.targetResolution, item.aspectRatio)
            val svgText = buildSvgDocument(spec, w, h)
            val written = writeSvgAndPng(spec, svgText, w, h, outputSvgFile, outputPngFile)
            if (written) {
                return Result.success(modelId)
            }
            lastError = IllegalStateException("Failed to rasterize AI composition for ${item.assetId}")
        }

        return Result.failure(lastError ?: IllegalStateException("OpenRouter AI artwork generation failed"))
    }

    fun parseArtworkSpec(rawJson: String, modelUsed: String = ""): Result<AiArtworkSpec> {
        return try {
            val clean = OpenRouterClient.extractJsonBlock(rawJson)
            val root = JsonParser.parseString(clean).asJsonObject
            val bgObj = root.get("background")?.takeIf { it.isJsonObject }?.asJsonObject ?: JsonObject()
            val background = ArtworkBackground(
                topHex = sanitizeHex(bgObj.optStr("topHex"), "#090D16"),
                bottomHex = sanitizeHex(bgObj.optStr("bottomHex"), "#131C31"),
                accentGlowHex = sanitizeHex(bgObj.optStr("accentGlowHex"), "#00E5FF"),
                glowX = bgObj.optFloat("glowX", 0.72f).coerceIn(0f, 1f),
                glowY = bgObj.optFloat("glowY", 0.28f).coerceIn(0f, 1f)
            )

            val arr = root.get("elements")?.takeIf { it.isJsonArray }?.asJsonArray
                ?: return Result.failure(IllegalArgumentException("AI artwork JSON missing 'elements' array"))

            val parsedElements = mutableListOf<ArtworkElement>()
            for (elElem in arr) {
                if (!elElem.isJsonObject) continue
                val el = elElem.asJsonObject
                val type = el.optStr("type").trim().lowercase()
                if (type !in setOf("rect", "circle", "line", "path", "bar", "ring", "badge", "text")) continue

                val ptsList = mutableListOf<Pair<Float, Float>>()
                val ptsArr: JsonArray? = el.get("points")?.takeIf { it.isJsonArray }?.asJsonArray
                if (ptsArr != null) {
                    for (ptElem in ptsArr) {
                        if (ptElem.isJsonArray && ptElem.asJsonArray.size() >= 2) {
                            val pt = ptElem.asJsonArray
                            val px = runCatching { pt[0].asFloat }.getOrDefault(0.5f).coerceIn(0f, 1f)
                            val py = runCatching { pt[1].asFloat }.getOrDefault(0.5f).coerceIn(0f, 1f)
                            ptsList.add(px to py)
                        } else if (ptElem.isJsonObject) {
                            val ptObj = ptElem.asJsonObject
                            ptsList.add(
                                ptObj.optFloat("x", 0.5f).coerceIn(0f, 1f) to
                                    ptObj.optFloat("y", 0.5f).coerceIn(0f, 1f)
                            )
                        }
                    }
                }

                parsedElements.add(
                    ArtworkElement(
                        type = type,
                        x = el.optFloat("x", 0.1f).coerceIn(0f, 1f),
                        y = el.optFloat("y", 0.1f).coerceIn(0f, 1f),
                        w = el.optFloat("w", 0.25f).coerceIn(0.01f, 1f),
                        h = el.optFloat("h", 0.20f).coerceIn(0.01f, 1f),
                        cx = el.optFloat("cx", 0.5f).coerceIn(0f, 1f),
                        cy = el.optFloat("cy", 0.5f).coerceIn(0f, 1f),
                        r = el.optFloat("r", 0.14f).coerceIn(0.005f, 0.5f),
                        x1 = el.optFloat("x1", 0.1f).coerceIn(0f, 1f),
                        y1 = el.optFloat("y1", 0.5f).coerceIn(0f, 1f),
                        x2 = el.optFloat("x2", 0.9f).coerceIn(0f, 1f),
                        y2 = el.optFloat("y2", 0.5f).coerceIn(0f, 1f),
                        rx = el.optFloat("rx", 0.025f).coerceIn(0f, 0.25f),
                        progress = el.optFloat("progress", 0.78f).coerceIn(0.05f, 1f),
                        size = el.optFloat("size", 0.036f).coerceIn(0.015f, 0.14f),
                        strokeWidth = el.optFloat("strokeWidth", 3.0f).coerceIn(1f, 28f),
                        alpha = el.optFloat("alpha", 1.0f).coerceIn(0.05f, 1f),
                        closed = el.optBool("closed", false),
                        fillHex = sanitizeHexOptional(el.optStr("fillHex")),
                        strokeHex = sanitizeHexOptional(el.optStr("strokeHex")),
                        label = el.optStr("label").trim().take(64),
                        valueLabel = el.optStr("valueLabel").trim().take(24),
                        align = el.optStr("align", "center").trim().lowercase(),
                        points = ptsList
                    )
                )
            }

            if (parsedElements.isEmpty()) {
                return Result.failure(IllegalArgumentException("AI artwork JSON contained zero drawable elements"))
            }

            Result.success(AiArtworkSpec(background = background, elements = parsedElements, modelUsed = modelUsed))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun JsonObject.optStr(key: String, fallback: String = ""): String {
        val elem = get(key) ?: return fallback
        if (elem.isJsonNull) return fallback
        return runCatching { elem.asString }.getOrDefault(fallback)
    }

    private fun JsonObject.optFloat(key: String, fallback: Float): Float {
        val elem = get(key) ?: return fallback
        if (elem.isJsonNull) return fallback
        return runCatching { elem.asFloat }.getOrDefault(fallback)
    }

    private fun JsonObject.optBool(key: String, fallback: Boolean): Boolean {
        val elem = get(key) ?: return fallback
        if (elem.isJsonNull) return fallback
        return runCatching { elem.asBoolean }.getOrDefault(fallback)
    }

    fun buildSvgDocument(spec: AiArtworkSpec, width: Int, height: Int): String {
        val sb = StringBuilder()
        sb.appendLine("""<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height">""")
        sb.appendLine("""  <defs>""")
        sb.appendLine("""    <linearGradient id="aiBg" x1="0%" y1="0%" x2="100%" y2="100%">""")
        sb.appendLine("""      <stop offset="0%" stop-color="${spec.background.topHex}"/>""")
        sb.appendLine("""      <stop offset="100%" stop-color="${spec.background.bottomHex}"/>""")
        sb.appendLine("""    </linearGradient>""")
        sb.appendLine("""    <radialGradient id="aiGlow" cx="${(spec.background.glowX * 100).toInt()}%" cy="${(spec.background.glowY * 100).toInt()}%" r="55%">""")
        sb.appendLine("""      <stop offset="0%" stop-color="${spec.background.accentGlowHex}" stop-opacity="0.32"/>""")
        sb.appendLine("""      <stop offset="100%" stop-color="${spec.background.accentGlowHex}" stop-opacity="0"/>""")
        sb.appendLine("""    </radialGradient>""")
        sb.appendLine("""  </defs>""")
        sb.appendLine("""  <rect width="$width" height="$height" fill="url(#aiBg)"/>""")
        sb.appendLine("""  <rect width="$width" height="$height" fill="url(#aiGlow)"/>""")

        val minDim = min(width, height).toFloat()
        for (el in spec.elements) {
            val fill = el.fillHex.ifBlank { "none" }
            val stroke = el.strokeHex.ifBlank { "none" }
            when (el.type) {
                "rect", "badge" -> {
                    val left = if (el.type == "badge") (el.x - el.w / 2f) * width else el.x * width
                    val top = if (el.type == "badge") (el.y - el.h / 2f) * height else el.y * height
                    val rw = el.w * width
                    val rh = el.h * height
                    val corner = if (el.type == "badge") rh / 2f else el.rx * minDim
                    sb.appendLine("""  <rect x="$left" y="$top" width="$rw" height="$rh" rx="$corner" fill="$fill" stroke="$stroke" stroke-width="${el.strokeWidth}" opacity="${el.alpha}"/>""")
                    if (el.label.isNotBlank()) {
                        val tx = left + rw / 2f
                        val ty = top + rh * 0.62f
                        val fSize = (rh * 0.42f).coerceIn(14f, 34f)
                        sb.appendLine("""  <text x="$tx" y="$ty" text-anchor="middle" fill="#F8FAFC" font-family="sans-serif" font-weight="bold" font-size="$fSize">${escapeXml(el.label)}</text>""")
                    }
                }
                "circle" -> {
                    val cx = el.cx * width
                    val cy = el.cy * height
                    val rad = el.r * minDim
                    sb.appendLine("""  <circle cx="$cx" cy="$cy" r="$rad" fill="$fill" stroke="$stroke" stroke-width="${el.strokeWidth}" opacity="${el.alpha}"/>""")
                }
                "line" -> {
                    val sx = stroke.takeIf { it != "none" } ?: fill.takeIf { it != "none" } ?: "#38BDF8"
                    sb.appendLine("""  <line x1="${el.x1 * width}" y1="${el.y1 * height}" x2="${el.x2 * width}" y2="${el.y2 * height}" stroke="$sx" stroke-width="${el.strokeWidth}" stroke-linecap="round" opacity="${el.alpha}"/>""")
                }
                "path" -> if (el.points.size >= 2) {
                    val d = buildString {
                        el.points.forEachIndexed { idx, (px, py) ->
                            append(if (idx == 0) "M " else " L ")
                            append("${px * width} ${py * height}")
                        }
                        if (el.closed) append(" Z")
                    }
                    val sx = stroke.takeIf { it != "none" } ?: "#38BDF8"
                    sb.appendLine("""  <path d="$d" fill="$fill" stroke="$sx" stroke-width="${el.strokeWidth}" stroke-linecap="round" stroke-linejoin="round" opacity="${el.alpha}"/>""")
                }
                "bar" -> {
                    val bx = el.x * width
                    val bw = el.w * width
                    val bh = el.h * height
                    val top = el.y * height - bh
                    val bf = fill.takeIf { it != "none" } ?: spec.background.accentGlowHex
                    sb.appendLine("""  <rect x="$bx" y="$top" width="$bw" height="$bh" rx="10" fill="$bf" opacity="${el.alpha}"/>""")
                    if (el.valueLabel.isNotBlank()) {
                        sb.appendLine("""  <text x="${bx + bw / 2f}" y="${top - 10f}" text-anchor="middle" fill="#F8FAFC" font-family="sans-serif" font-weight="bold" font-size="22">${escapeXml(el.valueLabel)}</text>""")
                    }
                    if (el.label.isNotBlank()) {
                        sb.appendLine("""  <text x="${bx + bw / 2f}" y="${el.y * height + 26f}" text-anchor="middle" fill="#CBD5E1" font-family="sans-serif" font-size="18">${escapeXml(el.label)}</text>""")
                    }
                }
                "ring" -> {
                    val cx = el.cx * width
                    val cy = el.cy * height
                    val rad = el.r * minDim
                    val ringTrack = fill.takeIf { it != "none" } ?: "#1E293B"
                    val ringStroke = stroke.takeIf { it != "none" } ?: spec.background.accentGlowHex
                    sb.appendLine("""  <circle cx="$cx" cy="$cy" r="$rad" fill="none" stroke="$ringTrack" stroke-width="${el.strokeWidth}"/>""")
                    val circ = 2.0 * Math.PI * rad
                    val dash = circ * el.progress
                    sb.appendLine("""  <circle cx="$cx" cy="$cy" r="$rad" fill="none" stroke="$ringStroke" stroke-width="${el.strokeWidth}" stroke-dasharray="$dash $circ" stroke-linecap="round" transform="rotate(-90 $cx $cy)" opacity="${el.alpha}"/>""")
                    if (el.label.isNotBlank()) {
                        sb.appendLine("""  <text x="$cx" y="${cy + 10f}" text-anchor="middle" fill="#F8FAFC" font-family="sans-serif" font-weight="bold" font-size="${(rad * 0.34f).coerceIn(18f, 44f)}">${escapeXml(el.label)}</text>""")
                    }
                }
                "text" -> if (el.label.isNotBlank()) {
                    val anchor = when (el.align) {
                        "left" -> "start"
                        "right" -> "end"
                        else -> "middle"
                    }
                    val color = fill.takeIf { it != "none" } ?: "#F8FAFC"
                    val fSize = (el.size * minDim).coerceIn(14f, 64f)
                    sb.appendLine("""  <text x="${el.x * width}" y="${el.y * height}" text-anchor="$anchor" fill="$color" font-family="sans-serif" font-weight="bold" font-size="$fSize" opacity="${el.alpha}">${escapeXml(el.label)}</text>""")
                }
            }
        }
        sb.appendLine("</svg>")
        return sb.toString()
    }

    private fun writeSvgAndPng(
        spec: AiArtworkSpec,
        svgText: String,
        width: Int,
        height: Int,
        outputSvgFile: File,
        outputPngFile: File
    ): Boolean {
        return try {
            outputSvgFile.parentFile?.mkdirs()
            outputPngFile.parentFile?.mkdirs()
            outputSvgFile.writeText(svgText)

            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawArtworkToCanvas(canvas, spec, width.toFloat(), height.toFloat())
            FileOutputStream(outputPngFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
            }
            bitmap.recycle()
            outputPngFile.exists() && outputPngFile.length() > 128L
        } catch (_: Exception) {
            false
        }
    }

    private fun drawArtworkToCanvas(canvas: Canvas, spec: AiArtworkSpec, w: Float, h: Float) {
        val topColor = parseColorSafe(spec.background.topHex, Color.parseColor("#090D16"))
        val bottomColor = parseColorSafe(spec.background.bottomHex, Color.parseColor("#131C31"))
        val glowColor = parseColorSafe(spec.background.accentGlowHex, Color.parseColor("#00E5FF"))

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, w, h, topColor, bottomColor, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val gx = spec.background.glowX * w
        val gy = spec.background.glowY * h
        val gr = maxOf(w, h) * 0.55f
        val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                gx, gy, gr,
                intArrayOf(
                    Color.argb(92, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor)),
                    Color.TRANSPARENT
                ),
                null,
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(gx, gy, gr, glowPaint)

        val minDim = min(w, h)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        for (el in spec.elements) {
            val alphaInt = (el.alpha * 255f).toInt().coerceIn(10, 255)
            when (el.type) {
                "rect", "badge" -> {
                    val left = if (el.type == "badge") (el.x - el.w / 2f) * w else el.x * w
                    val top = if (el.type == "badge") (el.y - el.h / 2f) * h else el.y * h
                    val rw = el.w * w
                    val rh = el.h * h
                    val rect = RectF(left, top, left + rw, top + rh)
                    val corner = if (el.type == "badge") rh / 2f else el.rx * minDim
                    if (el.fillHex.isNotBlank()) {
                        fillPaint.color = withAlpha(parseColorSafe(el.fillHex, glowColor), alphaInt)
                        canvas.drawRoundRect(rect, corner, corner, fillPaint)
                    }
                    if (el.strokeHex.isNotBlank()) {
                        strokePaint.color = withAlpha(parseColorSafe(el.strokeHex, glowColor), alphaInt)
                        strokePaint.strokeWidth = el.strokeWidth
                        canvas.drawRoundRect(rect, corner, corner, strokePaint)
                    }
                    if (el.label.isNotBlank()) {
                        textPaint.color = Color.WHITE
                        textPaint.textAlign = Paint.Align.CENTER
                        textPaint.textSize = (rh * 0.42f).coerceIn(14f, 36f)
                        canvas.drawText(el.label, rect.centerX(), rect.centerY() + textPaint.textSize * 0.35f, textPaint)
                    }
                }
                "circle" -> {
                    val cx = el.cx * w
                    val cy = el.cy * h
                    val rad = el.r * minDim
                    if (el.fillHex.isNotBlank()) {
                        fillPaint.color = withAlpha(parseColorSafe(el.fillHex, glowColor), alphaInt)
                        canvas.drawCircle(cx, cy, rad, fillPaint)
                    }
                    if (el.strokeHex.isNotBlank()) {
                        strokePaint.color = withAlpha(parseColorSafe(el.strokeHex, glowColor), alphaInt)
                        strokePaint.strokeWidth = el.strokeWidth
                        canvas.drawCircle(cx, cy, rad, strokePaint)
                    }
                }
                "line" -> {
                    val colHex = el.strokeHex.ifBlank { el.fillHex }
                    strokePaint.color = withAlpha(parseColorSafe(colHex, glowColor), alphaInt)
                    strokePaint.strokeWidth = el.strokeWidth
                    canvas.drawLine(el.x1 * w, el.y1 * h, el.x2 * w, el.y2 * h, strokePaint)
                }
                "path" -> if (el.points.size >= 2) {
                    val path = Path()
                    el.points.forEachIndexed { idx, (px, py) ->
                        if (idx == 0) path.moveTo(px * w, py * h) else path.lineTo(px * w, py * h)
                    }
                    if (el.closed) path.close()
                    if (el.fillHex.isNotBlank()) {
                        fillPaint.color = withAlpha(parseColorSafe(el.fillHex, glowColor), alphaInt)
                        canvas.drawPath(path, fillPaint)
                    }
                    val strokeHex = el.strokeHex.ifBlank { if (el.fillHex.isBlank()) spec.background.accentGlowHex else "" }
                    if (strokeHex.isNotBlank()) {
                        strokePaint.color = withAlpha(parseColorSafe(strokeHex, glowColor), alphaInt)
                        strokePaint.strokeWidth = el.strokeWidth
                        canvas.drawPath(path, strokePaint)
                    }
                }
                "bar" -> {
                    val bx = el.x * w
                    val bw = el.w * w
                    val bh = el.h * h
                    val baseLineY = el.y * h
                    val barRect = RectF(bx, baseLineY - bh, bx + bw, baseLineY)
                    fillPaint.color = withAlpha(parseColorSafe(el.fillHex, glowColor), alphaInt)
                    canvas.drawRoundRect(barRect, 12f, 12f, fillPaint)
                    if (el.valueLabel.isNotBlank()) {
                        textPaint.color = Color.WHITE
                        textPaint.textAlign = Paint.Align.CENTER
                        textPaint.textSize = (minDim * 0.028f).coerceIn(15f, 30f)
                        canvas.drawText(el.valueLabel, barRect.centerX(), barRect.top - 10f, textPaint)
                    }
                    if (el.label.isNotBlank()) {
                        textPaint.color = Color.parseColor("#CBD5E1")
                        textPaint.textAlign = Paint.Align.CENTER
                        textPaint.textSize = (minDim * 0.022f).coerceIn(13f, 24f)
                        canvas.drawText(el.label, barRect.centerX(), baseLineY + textPaint.textSize + 6f, textPaint)
                    }
                }
                "ring" -> {
                    val cx = el.cx * w
                    val cy = el.cy * h
                    val rad = el.r * minDim
                    val oval = RectF(cx - rad, cy - rad, cx + rad, cy + rad)
                    strokePaint.strokeWidth = el.strokeWidth.coerceAtLeast(8f)
                    strokePaint.color = parseColorSafe(el.fillHex, Color.parseColor("#1E293B"))
                    canvas.drawArc(oval, 0f, 360f, false, strokePaint)
                    strokePaint.color = withAlpha(parseColorSafe(el.strokeHex, glowColor), alphaInt)
                    canvas.drawArc(oval, -90f, 360f * el.progress, false, strokePaint)
                    if (el.label.isNotBlank()) {
                        textPaint.color = Color.WHITE
                        textPaint.textAlign = Paint.Align.CENTER
                        textPaint.textSize = (rad * 0.34f).coerceIn(18f, 44f)
                        canvas.drawText(el.label, cx, cy + textPaint.textSize * 0.35f, textPaint)
                    }
                }
                "text" -> if (el.label.isNotBlank()) {
                    textPaint.color = withAlpha(parseColorSafe(el.fillHex, Color.WHITE), alphaInt)
                    textPaint.textSize = (el.size * minDim).coerceIn(14f, 64f)
                    textPaint.textAlign = when (el.align) {
                        "left" -> Paint.Align.LEFT
                        "right" -> Paint.Align.RIGHT
                        else -> Paint.Align.CENTER
                    }
                    canvas.drawText(el.label, el.x * w, el.y * h, textPaint)
                }
            }
        }
    }

    private fun parseDimensions(targetResolution: String, aspectRatio: String): Pair<Int, Int> {
        val parts = targetResolution.lowercase().split("x")
        if (parts.size == 2) {
            val w = parts[0].trim().toIntOrNull()
            val h = parts[1].trim().toIntOrNull()
            if (w != null && h != null && w >= 256 && h >= 256) {
                return w.coerceAtMost(1280) to h.coerceAtMost(1280)
            }
        }
        return when (aspectRatio.trim()) {
            "9:16" -> 720 to 1280
            "1:1" -> 960 to 960
            else -> 1280 to 720
        }
    }

    private fun sanitizeHex(raw: String, fallback: String): String {
        val clean = raw.trim().let { if (it.startsWith("#")) it else "#$it" }
        return if (Regex("^#[0-9A-Fa-f]{6}$").matches(clean)) clean else fallback
    }

    private fun sanitizeHexOptional(raw: String): String {
        val clean = raw.trim()
        if (clean.isBlank() || clean.equals("none", ignoreCase = true)) return ""
        val withHash = if (clean.startsWith("#")) clean else "#$clean"
        return if (Regex("^#[0-9A-Fa-f]{6}$").matches(withHash)) withHash else ""
    }

    private fun parseColorSafe(hex: String, fallback: Int): Int {
        if (hex.isBlank()) return fallback
        return try {
            Color.parseColor(hex.trim())
        } catch (_: Exception) {
            fallback
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
