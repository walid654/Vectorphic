package com.example.ai

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.example.data.firebase.isFirebaseConfigured
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ServerException
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Structured AI Vision analysis of a brush stroke or texture mark inside a user-selected image.
 */
data class AiBrushAnalysis(
  val brushName: String,
  val foundBrushMark: Boolean,
  val cropX1: Int,
  val cropY1: Int,
  val cropX2: Int,
  val cropY2: Int,
  val rotationDeg: Float,
  val renderMode: String,
  val backgroundType: String,
  val backgroundHex: String,
  val dominantColorHex: String,
  val isMonochrome: Boolean,
  val spacingPct: Float,
  val followPath: Boolean,
  val defaultWidthPx: Float,
  val edgeTolerance: Float,
)

sealed interface AiBrushAnalysisResult {
  data class Success(val analysis: AiBrushAnalysis) : AiBrushAnalysisResult
  data object FirebaseNotConfigured : AiBrushAnalysisResult
  data class Error(val message: String) : AiBrushAnalysisResult
}

/**
 * Uses Firebase AI Logic (Gemini Vision: `gemini-4-hydrogen` with automatic failover to
 * `gemini-3.5-flash-lite`) to pinpoint the exact brush stroke/mark in a user image and
 * extract exact crop, orientation, background type, and brush engine settings so the
 * generated brush matches the reference image 1:1.
 */
object AiBrushGenerator {
  private const val TAG = "AiBrushGenerator"
  private const val PRIMARY_MODEL = "gemini-4-hydrogen"
  private const val FALLBACK_MODEL = "gemini-3.5-flash-lite"
  private const val PRIMARY_TIMEOUT_MS = 25_000L
  private const val FALLBACK_TIMEOUT_MS = 35_000L
  private const val MAX_ANALYSIS_DIM = 768

  private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
  private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
  private val TRANSIENT_SERVER_ERROR_PHRASES = listOf(
    "unavailable",
    "overloaded",
    "high demand",
    "resource exhausted",
    "resource_exhausted",
    "quota",
    "rate limit",
    "too many requests",
    "deadline exceeded",
  )

  private val brushSchema = Schema.obj(
    properties = mapOf(
      "brushName" to Schema.string(description = "Short 2-3 word name matching the brush mark"),
      "foundBrushMark" to Schema.boolean(description = "True if the image contains a brush stroke, paint mark, splatter, ink line, or usable texture"),
      "cropX1" to Schema.integer(description = "Left edge of primary brush mark in 0..1000 normalized image coordinates"),
      "cropY1" to Schema.integer(description = "Top edge of primary brush mark in 0..1000 normalized image coordinates"),
      "cropX2" to Schema.integer(description = "Right edge of primary brush mark in 0..1000 normalized image coordinates"),
      "cropY2" to Schema.integer(description = "Bottom edge of primary brush mark in 0..1000 normalized image coordinates"),
      "rotationDeg" to Schema.double(description = "Degrees (-90 to 90) to rotate the cropped mark so its stroke axis is strictly horizontal left-to-right; 0 for round stamps or already horizontal strokes"),
      "renderMode" to Schema.enumeration(
        values = listOf("STRETCH", "STAMP"),
        description = "STRETCH for elongated strokes/ribbons/swashes; STAMP for round tips, dabs, bristles, splatters, or repeating motifs",
      ),
      "backgroundType" to Schema.enumeration(
        values = listOf("TRANSPARENT", "SOLID_LIGHT", "SOLID_DARK", "COMPLEX"),
        description = "Type of background surrounding the brush mark",
      ),
      "backgroundHex" to Schema.string(description = "Hex color (#RRGGBB) of the surrounding background"),
      "dominantColorHex" to Schema.string(description = "Primary hex color (#RRGGBB) of the brush mark itself"),
      "isMonochrome" to Schema.boolean(description = "True if the brush mark is essentially one flat/ink/greyscale color; false if multi-color, gradient, or rich painted texture"),
      "spacingPct" to Schema.integer(description = "Recommended stamp spacing percentage between 6 and 90 (lower = smooth continuous stroke)"),
      "followPath" to Schema.boolean(description = "True if the brush tip should rotate along the drawn path tangent"),
      "defaultWidthPx" to Schema.integer(description = "Recommended starting brush width in pixels between 18 and 72"),
      "edgeTolerance" to Schema.integer(description = "Background keying sensitivity from 12 (very delicate feather/watercolor) to 65 (strong solid/paper background)"),
    )
  )

  private val systemInstruction by lazy {
    content {
      text(
        """
        You are an expert digital brush engineer analyzing a reference image to extract a 1:1 exact digital brush for a vector/paint studio app.
        Inspect the image carefully and locate the primary brush stroke, paint dab, ink mark, charcoal smudge, splatter, or artistic texture inside the image.
        Rules:
        - Return a tight bounding box (cropX1, cropY1, cropX2, cropY2 in 0..1000) around the single best/most representative brush mark, leaving no unnecessary empty margins or UI borders.
        - If the stroke is angled or vertical and elongated, set rotationDeg (-90..90) to rotate it cleanly horizontal so it stretches naturally along a drawn curve. Use 0 for round/square stamps or already horizontal strokes.
        - Choose STRETCH for continuous elongated brush strokes, ink slashes, paint smears, dry-brush ribbons, or calligraphy swashes.
        - Choose STAMP for splatters, dots, leaves, bristles, dabs, chalk tips, or repeating shapes.
        - Accurately classify backgroundType:
          * TRANSPARENT if checkerboard/transparent background is shown.
          * SOLID_LIGHT if white, cream, or very light flat background.
          * SOLID_DARK if black or very dark flat background.
          * COMPLEX if a photograph, gradient, busy pattern, or textured surface behind the mark.
        - Set edgeTolerance low (12..25) for soft watercolor/airbrush/faint edges so subtle wisps are preserved; higher (35..58) for crisp ink on slightly off-white paper.
        - Keep brushName short (2-3 words), clear, and descriptive.
        """.trimIndent()
      )
    }
  }

  private fun modelConfig(level: ThinkingLevel) = generationConfig {
    responseMimeType = "application/json"
    responseSchema = brushSchema
    maxOutputTokens = 4096
    thinkingConfig = com.google.firebase.ai.type.thinkingConfig {
      thinkingLevel = level
    }
  }

  private val primaryModel by lazy {
    Firebase.ai.generativeModel(
      modelName = PRIMARY_MODEL,
      generationConfig = modelConfig(ThinkingLevel.LOW),
      systemInstruction = systemInstruction,
    )
  }

  private val fallbackModel by lazy {
    Firebase.ai.generativeModel(
      modelName = FALLBACK_MODEL,
      generationConfig = modelConfig(ThinkingLevel.MINIMAL),
      systemInstruction = systemInstruction,
    )
  }

  private fun isTransientFailure(e: Exception): Boolean {
    if (e is RequestTimeoutException || e is QuotaExceededException) return true
    if (e is ServerException) {
      val msg = e.message.orEmpty().lowercase()
      if ("app check" in msg || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)) return false
      return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg) ||
        TRANSIENT_SERVER_ERROR_PHRASES.any { it in msg }
    }
    return false
  }

  private suspend fun <T> runWithFallback(block: suspend (GenerativeModel) -> T): T {
    try {
      return withTimeout(PRIMARY_TIMEOUT_MS) { block(primaryModel) }
    } catch (e: TimeoutCancellationException) {
      currentCoroutineContext().ensureActive()
      Log.w(TAG, "Primary AI model timed out after ${PRIMARY_TIMEOUT_MS}ms; falling back", e)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (!isTransientFailure(e)) throw e
      Log.w(TAG, "Primary AI model hit transient error; falling back", e)
    }
    return withTimeout(FALLBACK_TIMEOUT_MS) { block(fallbackModel) }
  }

  suspend fun analyzeBrushImage(
    context: Context,
    sourceBitmap: Bitmap,
  ): AiBrushAnalysisResult {
    if (!isFirebaseConfigured(context)) {
      return AiBrushAnalysisResult.FirebaseNotConfigured
    }

    val promptBitmap = downscaleIfNeeded(sourceBitmap, MAX_ANALYSIS_DIM)
    return try {
      val prompt = content {
        image(promptBitmap)
        text(
          "Analyze this image and return the exact bounding box, orientation, background type, color, and brush parameters to recreate this exact brush 1:1."
        )
      }

      val jsonText = runWithFallback { model ->
        val buffer = StringBuilder()
        model.generateContentStream(prompt).collect { chunk ->
          val delta = chunk.text
          if (!delta.isNullOrEmpty()) {
            buffer.append(delta)
          }
        }
        buffer.toString()
      }

      if (jsonText.isBlank()) {
        return AiBrushAnalysisResult.Error("AI returned an empty analysis response.")
      }

      val obj = JSONObject(jsonText)
      val x1 = obj.optInt("cropX1", 0).coerceIn(0, 990)
      val y1 = obj.optInt("cropY1", 0).coerceIn(0, 990)
      val x2 = obj.optInt("cropX2", 1000).coerceIn(x1 + 10, 1000)
      val y2 = obj.optInt("cropY2", 1000).coerceIn(y1 + 10, 1000)
      val rawMode = obj.optString("renderMode", "STAMP").uppercase()
      val mode = if (rawMode == "STRETCH") "STRETCH" else "STAMP"
      val rawBg = obj.optString("backgroundType", "SOLID_LIGHT").uppercase()
      val bgType =
        when (rawBg) {
          "TRANSPARENT", "SOLID_LIGHT", "SOLID_DARK", "COMPLEX" -> rawBg
          else -> "SOLID_LIGHT"
        }

      AiBrushAnalysisResult.Success(
        AiBrushAnalysis(
          brushName = obj.optString("brushName", "AI Brush").trim().ifBlank { "AI Brush" }.take(28),
          foundBrushMark = obj.optBoolean("foundBrushMark", true),
          cropX1 = x1,
          cropY1 = y1,
          cropX2 = x2,
          cropY2 = y2,
          rotationDeg = obj.optDouble("rotationDeg", 0.0).toFloat().coerceIn(-90f, 90f),
          renderMode = mode,
          backgroundType = bgType,
          backgroundHex = sanitizeHex(obj.optString("backgroundHex", "#FFFFFF"), "#FFFFFF"),
          dominantColorHex = sanitizeHex(obj.optString("dominantColorHex", "#0F172A"), "#0F172A"),
          isMonochrome = obj.optBoolean("isMonochrome", false),
          spacingPct = obj.optInt("spacingPct", if (mode == "STRETCH") 10 else 14).toFloat().coerceIn(6f, 120f),
          followPath = obj.optBoolean("followPath", true),
          defaultWidthPx = obj.optInt("defaultWidthPx", if (mode == "STRETCH") 38 else 32).toFloat().coerceIn(16f, 80f),
          edgeTolerance = obj.optInt("edgeTolerance", 28).toFloat().coerceIn(10f, 70f),
        )
      )
    } catch (e: TimeoutCancellationException) {
      Log.e(TAG, "AI brush analysis timed out", e)
      AiBrushAnalysisResult.Error("AI brush analysis timed out. Please try again.")
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Log.e(TAG, "AI brush analysis failed", e)
      val msg = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e::class.java.simpleName
      AiBrushAnalysisResult.Error("AI error: $msg")
    } finally {
      if (promptBitmap !== sourceBitmap && !promptBitmap.isRecycled) {
        promptBitmap.recycle()
      }
    }
  }

  private fun downscaleIfNeeded(src: Bitmap, maxDim: Int): Bitmap {
    val largest = max(src.width, src.height)
    if (largest <= maxDim) return src
    val ratio = maxDim.toFloat() / largest.toFloat()
    val tw = (src.width * ratio).roundToInt().coerceAtLeast(1)
    val th = (src.height * ratio).roundToInt().coerceAtLeast(1)
    return Bitmap.createScaledBitmap(src, tw, th, true)
  }

  private fun sanitizeHex(raw: String, fallback: String): String {
    val clean = raw.trim().uppercase()
    return if (Regex("^#[0-9A-F]{6}$").matches(clean)) clean else fallback
  }
}
