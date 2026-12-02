package com.noop.food

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.googlecode.tesseract.android.TessBaseAPI
import com.noop.ingest.FoodHealthConnect
import com.noop.prefs.NoopPrefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Neutral food-capture preferences backed by the shared iOS/Android `NoopPrefs` keys.
 *
 * Strictly defaults [mode] to [NONE] (100% offline BLS catalog) and [unknownBarcodesOnline]
 * to `false` so fresh installs make zero outbound network calls (`0 0 0 0`).
 */
class FoodDataPrefs(context: Context) {
    private val prefs = NoopPrefs.of(context)

    var mode: String
        get() = prefs.getString(KEY_MODE, NONE) ?: NONE
        set(value) {
            prefs.edit().putString(KEY_MODE, value).apply()
        }

    var countries: List<String>
        get() = (prefs.getString(KEY_COUNTRIES, "") ?: "")
            .split(',')
            .filter { it.isNotBlank() }
            .ifEmpty { listOf(countryTag(Locale.getDefault().country) ?: "germany") }
        set(value) {
            prefs.edit().putString(KEY_COUNTRIES, value.sorted().joinToString(",")).apply()
        }

    var unknownBarcodesOnline: Boolean
        get() = prefs.getBoolean(KEY_UNKNOWN_BARCODES_ONLINE, false)
        set(value) {
            prefs.edit().putBoolean(KEY_UNKNOWN_BARCODES_ONLINE, value).apply()
        }

    var estimateMissing: Boolean
        get() = prefs.getBoolean(KEY_ESTIMATE_MISSING, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ESTIMATE_MISSING, value).apply()
        }

    var writeHealth: Boolean
        get() = prefs.getBoolean(FoodHealthConnect.PREF_WRITE, true)
        set(value) {
            prefs.edit().putBoolean(FoodHealthConnect.PREF_WRITE, value).apply()
        }

    var pinnedNutrients: List<String>
        get() = (prefs.getString(KEY_PINNED_NUTRIENTS, "") ?: "")
            .split(',')
            .filter { it.isNotBlank() }
            .ifEmpty { DEFAULT_PINNED_NUTRIENTS }
            .take(MAX_PINNED_NUTRIENTS)
        set(value) {
            val cleaned = value.filter { it.isNotBlank() }.distinct().takeLast(MAX_PINNED_NUTRIENTS)
            prefs.edit().putString(KEY_PINNED_NUTRIENTS, cleaned.joinToString(",")).apply()
        }

    fun togglePinnedNutrient(key: String): List<String> {
        val list = pinnedNutrients.toMutableList()
        if (!list.remove(key)) list.add(key)
        val next = list.takeLast(MAX_PINNED_NUTRIENTS)
        pinnedNutrients = next
        return next
    }

    var scoreEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCORE_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SCORE_ENABLED, value).apply()
        }

    fun isHabitDismissed(dayKey: String): Boolean =
        prefs.getString(KEY_HABIT_DISMISSED, null)?.startsWith("$dayKey:") == true

    fun dismissHabit(dayKey: String) {
        prefs.edit().putString(KEY_HABIT_DISMISSED, "$dayKey:any").apply()
    }

    companion object {
        const val NONE = "none"
        const val ONLINE = "online"
        const val PACKS = "packs"

        const val KEY_MODE = "food.productData.mode"
        const val KEY_COUNTRIES = "food.productData.countries"
        const val KEY_UNKNOWN_BARCODES_ONLINE = "food.productData.unknownBarcodesOnline"
        const val KEY_ESTIMATE_MISSING = "food.estimateMissing"
        const val KEY_PINNED_NUTRIENTS = "food.pinnedNutrients"
        const val KEY_SCORE_ENABLED = "food.score.enabled"
        const val KEY_HABIT_DISMISSED = "food.repeat.dismissed"

        const val MAX_PINNED_NUTRIENTS = 4
        val DEFAULT_PINNED_NUTRIENTS: List<String> = listOf("fiber_g", "epa_g", "sat_fat_g", "salt_g")

        private val REGION_TO_TAG: Map<String, String> = mapOf(
            "DE" to "germany",
            "AT" to "austria",
            "CH" to "switzerland",
            "FR" to "france",
            "IT" to "italy",
            "ES" to "spain",
            "NL" to "netherlands",
            "BE" to "belgium",
            "GB" to "united-kingdom",
            "US" to "united-states",
            "PL" to "poland",
            "PT" to "portugal",
            "RU" to "russia",
            "CN" to "china",
        )

        private val TAG_TO_REGION: Map<String, String> = REGION_TO_TAG.entries.associate { (k, v) -> v to k }

        fun countryTag(region: String): String? = REGION_TO_TAG[region.uppercase(Locale.US)]

        fun countryName(tag: String): String {
            val region = TAG_TO_REGION[tag]
            return region?.let { Locale.Builder().setRegion(it).build().getDisplayCountry(Locale.getDefault()) }
                ?: tag.split('-').joinToString(" ") { part ->
                    part.replaceFirstChar { ch -> ch.titlecase(Locale.getDefault()) }
                }
        }
    }
}

/**
 * Offline CameraX luminance-plane barcode analyzer using ZXing [MultiFormatReader]
 * (EAN-13, EAN-8, UPC-A, UPC-E, Code-128). Zero Google ML Kit, zero telemetry.
 */
class FoodBarcodeAnalyzer(
    private val callbackExecutor: Executor? = null,
    private val onBarcode: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    private val reported = AtomicBoolean(false)
    private var luminanceScratch = ByteArray(0)
    internal val scratchBufferIdentityForTest: ByteArray
        get() = luminanceScratch

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(
                    BarcodeFormat.EAN_13,
                    BarcodeFormat.EAN_8,
                    BarcodeFormat.UPC_A,
                    BarcodeFormat.UPC_E,
                    BarcodeFormat.CODE_128,
                ),
                DecodeHintType.TRY_HARDER to true,
            ),
        )
    }

    /** Re-arms detection after a lookup completes or is dismissed. */
    fun reset() {
        reported.set(false)
    }

    internal fun acquireLuminanceScratch(
        buffer: ByteBuffer,
        rowStride: Int,
        height: Int,
    ): Pair<ByteArray, Int> {
        val needed = buffer.remaining()
        if (needed <= 0) return luminanceScratch to 0
        val minCapacity = max(needed, max(0, rowStride) * max(0, height))
        if (luminanceScratch.size < minCapacity) {
            luminanceScratch = ByteArray(minCapacity)
        }
        buffer.get(luminanceScratch, 0, needed)
        return luminanceScratch to needed
    }

    override fun analyze(image: ImageProxy) {
        try {
            if (!reported.get() && image.planes.isNotEmpty()) {
                val plane = image.planes[0]
                val (scratch, copied) = acquireLuminanceScratch(plane.buffer, plane.rowStride, image.height)
                if (copied > 0) {
                    val source = PlanarYUVLuminanceSource(
                        scratch,
                        plane.rowStride,
                        image.height,
                        0,
                        0,
                        image.width,
                        image.height,
                        false,
                    )
                    val result = runCatching {
                        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
                    }.getOrNull()
                    if (result != null && reported.compareAndSet(false, true)) {
                        val code = result.text
                        if (callbackExecutor != null) {
                            callbackExecutor.execute { onBarcode(code) }
                        } else {
                            onBarcode(code)
                        }
                    }
                }
            }
        } finally {
            reader.reset()
            image.close()
        }
    }
}

/**
 * 100% offline nutrition-label OCR using Tesseract 5 with bundled `deu+eng` tessdata assets.
 * Blocking I/O + native OCR; callers must invoke on `Dispatchers.IO`.
 */
object FoodLabelOcr {
    const val MAX_OCR_SIDE_PX = 2_048
    private val BUNDLED_MODELS = listOf("deu.traineddata", "eng.traineddata")

    internal sealed interface OcrExifTransform {
        data class Rotate(val degrees: Float) : OcrExifTransform
        data class Scale(val sx: Float, val sy: Float) : OcrExifTransform
    }

    internal fun computeOcrSampleSize(
        width: Int,
        height: Int,
        maxSidePx: Int = MAX_OCR_SIDE_PX,
    ): Int {
        val safeMax = max(1, maxSidePx)
        val rawLongest = max(width, height)
        if (rawLongest <= 0) return 1
        val lowerTarget = max(1, (safeMax * 3) / 4)
        var sampleSize = 1
        while (rawLongest / (sampleSize * 2) >= lowerTarget) {
            sampleSize *= 2
        }
        return sampleSize
    }

    internal fun computeOcrScaleFactor(
        decodedWidth: Int,
        decodedHeight: Int,
        maxSidePx: Int = MAX_OCR_SIDE_PX,
    ): Float {
        val safeMax = max(1, maxSidePx)
        val longest = max(decodedWidth, decodedHeight)
        return if (longest > safeMax) safeMax.toFloat() / longest.toFloat() else 1f
    }

    internal fun exifTransformsForOrientation(orientation: Int): List<OcrExifTransform> = when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> listOf(OcrExifTransform.Scale(-1f, 1f))
        ExifInterface.ORIENTATION_ROTATE_180 -> listOf(OcrExifTransform.Rotate(180f))
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> listOf(OcrExifTransform.Scale(1f, -1f))
        ExifInterface.ORIENTATION_TRANSPOSE -> listOf(OcrExifTransform.Rotate(90f), OcrExifTransform.Scale(-1f, 1f))
        ExifInterface.ORIENTATION_ROTATE_90 -> listOf(OcrExifTransform.Rotate(90f))
        ExifInterface.ORIENTATION_TRANSVERSE -> listOf(OcrExifTransform.Rotate(270f), OcrExifTransform.Scale(-1f, 1f))
        ExifInterface.ORIENTATION_ROTATE_270 -> listOf(OcrExifTransform.Rotate(270f))
        else -> emptyList()
    }

    internal fun computeUprightDimensions(
        decodedWidth: Int,
        decodedHeight: Int,
        scaleFactor: Float,
        orientation: Int,
    ): Pair<Int, Int> {
        val scaledW = max(1, (decodedWidth * scaleFactor).roundToInt())
        val scaledH = max(1, (decodedHeight * scaleFactor).roundToInt())
        val swapsAxes = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE
        return if (swapsAxes) scaledH to scaledW else scaledW to scaledH
    }

    private fun decodeBoundedUprightBitmap(
        photo: File,
        maxSidePx: Int = MAX_OCR_SIDE_PX,
    ): Bitmap? {
        if (!photo.isFile || photo.length() <= 0L) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(photo.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val orientation = runCatching {
            ExifInterface(photo.path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val sampleSize = computeOcrSampleSize(bounds.outWidth, bounds.outHeight, maxSidePx)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeFile(photo.path, decodeOpts) ?: return null

        val scaleFactor = computeOcrScaleFactor(decoded.width, decoded.height, maxSidePx)
        val transforms = exifTransformsForOrientation(orientation)
        if (scaleFactor == 1f && transforms.isEmpty()) return decoded

        val matrix = Matrix().apply {
            if (scaleFactor != 1f) postScale(scaleFactor, scaleFactor)
            for (op in transforms) {
                when (op) {
                    is OcrExifTransform.Rotate -> postRotate(op.degrees)
                    is OcrExifTransform.Scale -> postScale(op.sx, op.sy)
                }
            }
        }
        return try {
            val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            if (upright !== decoded) decoded.recycle()
            upright
        } catch (t: Throwable) {
            decoded.recycle()
            throw t
        }
    }

    fun readLabelText(context: Context, photo: File): List<String>? = runCatching {
        val root = File(context.filesDir, "tesseract")
        val tessdata = File(root, "tessdata").apply { mkdirs() }
        for (model in BUNDLED_MODELS) {
            val target = File(tessdata, model)
            if (!target.isFile || target.length() == 0L) {
                context.assets.open("tessdata/$model").use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
            }
        }
        val bitmap = decodeBoundedUprightBitmap(photo) ?: return null
        val api = TessBaseAPI()
        try {
            if (!api.init(root.absolutePath, "deu+eng")) return null
            api.setImage(bitmap)
            api.getUTF8Text()
                .orEmpty()
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        } finally {
            api.recycle()
            bitmap.recycle()
        }
    }.getOrNull()
}

/**
 * Downscales a picked or captured meal photo to <=1280px longest side and encodes as 70% JPEG
 * (raw bytes for `<200ms` local queue persistence or base64 for optional opt-in Coach meal
 * parsing). Blocking; call on `Dispatchers.IO`.
 */
object FoodPhotoEncoder {
    private const val DEFAULT_MAX_SIDE_PX = 1_280
    private const val DEFAULT_JPEG_QUALITY = 70

    /**
     * Downscale a local photo [file] to <=[maxSidePx] longest side and encode as JPEG bytes
     * (`quality` clamped to 1..100). Returns `null` if the file is missing or undecodable.
     */
    fun encodeFile(
        file: File,
        maxSidePx: Int = DEFAULT_MAX_SIDE_PX,
        quality: Int = DEFAULT_JPEG_QUALITY,
    ): ByteArray? = runCatching {
        if (!file.isFile || file.length() <= 0L) return null
        val safeMaxSide = max(1, maxSidePx)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, safeMaxSide)
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val source = BitmapFactory.decodeFile(file.path, decodeOpts) ?: return null
        scaleAndCompressJpeg(source, safeMaxSide, quality)
    }.getOrNull()

    /**
     * Downscale a local photo [file] to <=[maxSidePx] longest side and return 70% JPEG base64
     * (NO_WRAP), or `null` if the file is missing or undecodable.
     */
    fun encodeJpegBase64(
        file: File,
        maxSidePx: Int = DEFAULT_MAX_SIDE_PX,
        quality: Int = DEFAULT_JPEG_QUALITY,
    ): String? {
        val bytes = encodeFile(file, maxSidePx, quality) ?: return null
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    fun encodeJpegBase64(
        context: Context,
        uri: Uri,
        maxSidePx: Int = DEFAULT_MAX_SIDE_PX,
        quality: Int = DEFAULT_JPEG_QUALITY,
    ): String? = runCatching {
        val safeMaxSide = max(1, maxSidePx)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val opened = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
            true
        } ?: false
        if (!opened || bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, safeMaxSide)

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val source = context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        } ?: return null
        val bytes = scaleAndCompressJpeg(source, safeMaxSide, quality) ?: return null
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    }.getOrNull()

    private fun computeSampleSize(width: Int, height: Int, maxSidePx: Int): Int {
        val rawLongest = max(width, height)
        var sampleSize = 1
        while (rawLongest / (sampleSize * 2) >= maxSidePx) {
            sampleSize *= 2
        }
        return sampleSize
    }

    private fun scaleAndCompressJpeg(source: Bitmap, maxSidePx: Int, quality: Int): ByteArray? {
        val longest = max(source.width, source.height)
        if (longest <= 0) {
            source.recycle()
            return null
        }
        val scale = min(1.0, maxSidePx.toDouble() / longest.toDouble())
        val targetW = max(1, (source.width * scale).roundToInt())
        val targetH = max(1, (source.height * scale).roundToInt())
        val bitmap = if (scale < 1.0) {
            Bitmap.createScaledBitmap(source, targetW, targetH, true).also {
                if (it !== source) source.recycle()
            }
        } else {
            source
        }
        return try {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}

/** Structured result produced by [FoodVoiceParser] from an on-device speech transcript. */
sealed interface FoodVoiceIntent {
    data class SearchIntent(
        val query: String,
        val grams: Double? = null,
    ) : FoodVoiceIntent

    data class QuickMacroIntent(
        val name: String,
        val kcal: Double,
        val proteinG: Double? = null,
        val carbsG: Double? = null,
        val fatG: Double? = null,
    ) : FoodVoiceIntent
}

/**
 * Pure JVM-testable deterministic parser turning spoken food transcripts into either:
 * - [FoodVoiceIntent.QuickMacroIntent] when explicit calories (and optional macros) are spoken, or
 * - [FoodVoiceIntent.SearchIntent] with an optional normalized gram quantity for catalog search.
 */
object FoodVoiceParser {
    private const val MAX_GRAMS = 10_000.0
    private const val MAX_KCAL = 19_999.0
    private const val MAX_MACRO_G = 2_000.0
    private const val DEFAULT_QUICK_NAME = "Quick meal"

    private val LEADING_FILLER_REGEX = Regex(
        """^(?:(?:please\s+)?(?:log|add|track|record)\s+|(?:i\s+)?(?:just\s+)?(?:ate|had)\s+)+""",
        RegexOption.IGNORE_CASE,
    )

    private val WORD_NUMBERS: Map<String, Double> = mapOf(
        "half" to 0.5,
        "quarter" to 0.25,
        "a" to 1.0,
        "an" to 1.0,
        "one" to 1.0,
        "two" to 2.0,
        "three" to 3.0,
        "four" to 4.0,
        "five" to 5.0,
        "six" to 6.0,
        "seven" to 7.0,
        "eight" to 8.0,
        "nine" to 9.0,
        "ten" to 10.0,
    )

    private val UNIT_TO_GRAMS: Map<String, Double> = mapOf(
        "g" to 1.0,
        "gr" to 1.0,
        "gram" to 1.0,
        "grams" to 1.0,
        "kg" to 1_000.0,
        "kilogram" to 1_000.0,
        "kilograms" to 1_000.0,
        "ml" to 1.0,
        "milliliter" to 1.0,
        "milliliters" to 1.0,
        "millilitre" to 1.0,
        "millilitres" to 1.0,
        "l" to 1_000.0,
        "liter" to 1_000.0,
        "liters" to 1_000.0,
        "litre" to 1_000.0,
        "litres" to 1_000.0,
        "oz" to 28.35,
        "ounce" to 28.35,
        "ounces" to 28.35,
        "lb" to 453.6,
        "lbs" to 453.6,
        "pound" to 453.6,
        "pounds" to 453.6,
        "scoop" to 30.0,
        "scoops" to 30.0,
        "tbsp" to 15.0,
        "tablespoon" to 15.0,
        "tablespoons" to 15.0,
        "tsp" to 5.0,
        "teaspoon" to 5.0,
        "teaspoons" to 5.0,
        "cup" to 240.0,
        "cups" to 240.0,
        "slice" to 35.0,
        "slices" to 35.0,
    )

    private val KCAL_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:kcal|kcals|kilocalories?|calories?|cals?)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PROTEIN_AFTER_NUM_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\s*(?:of\s+)?(?:protein|prot)\b|(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g\s*)?p\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PROTEIN_BEFORE_NUM_REGEX = Regex(
        """\b(?:protein|prot)\s*[:=]?\s*(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CARBS_AFTER_NUM_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\s*(?:of\s+)?(?:carbs?|carbohydrates?)\b|(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g\s*)?c\b""",
        RegexOption.IGNORE_CASE,
    )
    private val CARBS_BEFORE_NUM_REGEX = Regex(
        """\b(?:carbs?|carbohydrates?)\s*[:=]?\s*(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FAT_AFTER_NUM_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\s*(?:of\s+)?(?:fats?)\b|(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?)\s*(?:g\s*)?f\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FAT_BEFORE_NUM_REGEX = Regex(
        """\b(?:fats?)\s*[:=]?\s*(\d+(?:[.,]\d+)?)\s*(?:g|grams?)?\b""",
        RegexOption.IGNORE_CASE,
    )

    private val QTY_UNIT_REGEX = Regex(
        """(?<![A-Za-z0-9])(\d+(?:[.,]\d+)?|half|quarter|a|an|one|two|three|four|five|six|seven|eight|nine|ten)\s*(kilograms?|kg|grams?|gr|g|millilit(?:er|re)s?|ml|lit(?:er|re)s?|l|ounces?|oz|pounds?|lbs?|scoops?|tablespoons?|tbsp|teaspoons?|tsp|cups?|slices?)\b(?:\s+of\b)?""",
        RegexOption.IGNORE_CASE,
    )

    private val EDGE_CONNECTOR_REGEX = Regex(
        """^(?:with|and|of|,|·|-|:)+\s*|\s*(?:with|and|of|,|·|-|:)+$""",
        RegexOption.IGNORE_CASE,
    )
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    fun parse(transcript: String): FoodVoiceIntent? {
        val cleaned = transcript
            .trim()
            .replace(MULTI_SPACE_REGEX, " ")
            .replace(LEADING_FILLER_REGEX, "")
            .trim()
        if (cleaned.isEmpty()) return null

        val kcalMatch = KCAL_REGEX.find(cleaned)
        if (kcalMatch != null) {
            val kcal = parsePositiveNumber(kcalMatch.groupValues[1])?.takeIf { it <= MAX_KCAL }
            if (kcal != null) {
                val matchedRanges = mutableListOf(kcalMatch.range)
                val protein = extractMacro(cleaned, PROTEIN_AFTER_NUM_REGEX, PROTEIN_BEFORE_NUM_REGEX, matchedRanges)
                val carbs = extractMacro(cleaned, CARBS_AFTER_NUM_REGEX, CARBS_BEFORE_NUM_REGEX, matchedRanges)
                val fat = extractMacro(cleaned, FAT_AFTER_NUM_REGEX, FAT_BEFORE_NUM_REGEX, matchedRanges)
                val name = stripRanges(cleaned, matchedRanges).ifEmpty { DEFAULT_QUICK_NAME }
                return FoodVoiceIntent.QuickMacroIntent(
                    name = name,
                    kcal = kcal,
                    proteinG = protein,
                    carbsG = carbs,
                    fatG = fat,
                )
            }
        }

        val qtyMatch = QTY_UNIT_REGEX.find(cleaned)
        if (qtyMatch != null) {
            val rawAmount = qtyMatch.groupValues[1].lowercase(Locale.US)
            val rawUnit = qtyMatch.groupValues[2].lowercase(Locale.US)
            val amount = WORD_NUMBERS[rawAmount] ?: parsePositiveNumber(rawAmount)
            val unitFactor = UNIT_TO_GRAMS[rawUnit]
            // Avoid interpreting single-letter "a g" / "an l" as a valid gram quantity
            val isAmbiguousArticle = (rawAmount == "a" || rawAmount == "an") && rawUnit.length <= 2
            if (!isAmbiguousArticle && amount != null && unitFactor != null) {
                val grams = (amount * unitFactor).takeIf { it > 0.0 && it <= MAX_GRAMS }
                val remainder = stripRanges(cleaned, listOf(qtyMatch.range))
                if (remainder.isNotEmpty()) {
                    return FoodVoiceIntent.SearchIntent(query = remainder, grams = grams)
                }
            }
        }

        return FoodVoiceIntent.SearchIntent(query = cleaned, grams = null)
    }

    private fun extractMacro(
        source: String,
        afterRegex: Regex,
        beforeRegex: Regex,
        matchedRanges: MutableList<IntRange>,
    ): Double? {
        val m = afterRegex.find(source) ?: beforeRegex.find(source) ?: return null
        val raw = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return null
        val value = parsePositiveNumber(raw)?.takeIf { it <= MAX_MACRO_G } ?: return null
        matchedRanges += m.range
        return value
    }

    private fun stripRanges(source: String, ranges: List<IntRange>): String {
        val sorted = ranges.sortedBy { it.first }
        val sb = StringBuilder(source.length)
        var cursor = 0
        for (r in sorted) {
            if (r.first > cursor) {
                sb.append(source, cursor, r.first)
                sb.append(' ')
            }
            if (r.last + 1 > cursor) {
                cursor = r.last + 1
            }
        }
        if (cursor < source.length) {
            sb.append(source, cursor, source.length)
        }
        var out = sb.toString().replace(MULTI_SPACE_REGEX, " ").trim()
        while (true) {
            val next = out.replace(EDGE_CONNECTOR_REGEX, "").replace(MULTI_SPACE_REGEX, " ").trim()
            if (next == out) break
            out = next
        }
        return out
    }

    private fun parsePositiveNumber(raw: String): Double? =
        raw.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
}
