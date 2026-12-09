package com.noop.ui.nutrition

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.noop.core.CoreFood
import com.noop.core.runCatchingCancellable
import com.noop.food.FoodBarcodeAnalyzer
import com.noop.food.FoodDataPrefs
import com.noop.food.FoodLabelOcr
import com.noop.food.FoodPhotoEncoder
import com.noop.food.FoodVoiceIntent
import com.noop.ui.today.formatCompactDecimal
import com.noop.ui.designsystem.GooseGhostButton
import com.noop.ui.designsystem.GoosePageShell
import com.noop.ui.designsystem.GoosePrimaryButton
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSection
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseStatusStrip
import com.noop.ui.designsystem.GooseTextDoor
import com.noop.ui.designsystem.GooseTextField
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val LABEL_OCR_NUTRIENT_FIELDS = listOf(
    "energy_kcal" to "Energy (kcal / 100g)",
    "protein_g" to "Protein (g / 100g)",
    "carbs_g" to "Carbs (g / 100g)",
    "sugar_g" to "Sugars (g / 100g)",
    "fat_g" to "Fat (g / 100g)",
    "sat_fat_g" to "Sat fat (g / 100g)",
    "fiber_g" to "Fiber (g / 100g)",
    "salt_g" to "Salt (g / 100g)",
)

internal class FoodLabelOcrDraft(
    initialName: String = "",
    initialBrand: String = "",
    initialServingText: String = "",
    initialValues: Map<String, String> = emptyMap(),
) {
    var name by mutableStateOf(initialName)
    var brand by mutableStateOf(initialBrand)
    var servingText by mutableStateOf(initialServingText)
    var values by mutableStateOf(initialValues)

    companion object {
        val Saver: Saver<FoodLabelOcrDraft, String> = Saver(
            save = { draft ->
                JSONObject().apply {
                    put("name", draft.name)
                    put("brand", draft.brand)
                    put("servingText", draft.servingText)
                    put("values", JSONObject().apply { draft.values.forEach { (k, v) -> put(k, v) } })
                }.toString()
            },
            restore = { raw ->
                try {
                    val obj = JSONObject(raw)
                    val valsObj = obj.optJSONObject("values")
                    val restoredValues = buildMap {
                        if (valsObj != null) {
                            val keys = valsObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                put(k, valsObj.optString(k, ""))
                            }
                        }
                    }
                    FoodLabelOcrDraft(
                        initialName = obj.optString("name", ""),
                        initialBrand = obj.optString("brand", ""),
                        initialServingText = obj.optString("servingText", ""),
                        initialValues = restoredValues,
                    )
                } catch (_: Exception) {
                    FoodLabelOcrDraft()
                }
            },
        )
    }
}

internal class FoodQuickMacroDraft(
    initialName: String = "",
    initialKcalText: String = "",
    initialProteinText: String = "",
    initialCarbsText: String = "",
    initialFatText: String = "",
) {
    var name by mutableStateOf(initialName)
    var kcalText by mutableStateOf(initialKcalText)
    var proteinText by mutableStateOf(initialProteinText)
    var carbsText by mutableStateOf(initialCarbsText)
    var fatText by mutableStateOf(initialFatText)

    companion object {
        fun fromPrefill(prefill: FoodVoiceIntent.QuickMacroIntent?): FoodQuickMacroDraft = FoodQuickMacroDraft(
            initialName = prefill?.name.orEmpty(),
            initialKcalText = prefill?.kcal?.let { formatCompactDecimal(it, 1) }.orEmpty(),
            initialProteinText = prefill?.proteinG?.let { formatCompactDecimal(it, 1) }.orEmpty(),
            initialCarbsText = prefill?.carbsG?.let { formatCompactDecimal(it, 1) }.orEmpty(),
            initialFatText = prefill?.fatG?.let { formatCompactDecimal(it, 1) }.orEmpty(),
        )

        val Saver: Saver<FoodQuickMacroDraft, String> = Saver(
            save = { draft ->
                JSONObject().apply {
                    put("name", draft.name)
                    put("kcalText", draft.kcalText)
                    put("proteinText", draft.proteinText)
                    put("carbsText", draft.carbsText)
                    put("fatText", draft.fatText)
                }.toString()
            },
            restore = { raw ->
                try {
                    val obj = JSONObject(raw)
                    FoodQuickMacroDraft(
                        initialName = obj.optString("name", ""),
                        initialKcalText = obj.optString("kcalText", ""),
                        initialProteinText = obj.optString("proteinText", ""),
                        initialCarbsText = obj.optString("carbsText", ""),
                        initialFatText = obj.optString("fatText", ""),
                    )
                } catch (_: Exception) {
                    FoodQuickMacroDraft()
                }
            },
        )
    }
}

@Composable
internal fun FoodBarcodeCaptureSubView(
    prefs: FoodDataPrefs,
    onBack: () -> Unit,
    onFound: (CoreFood.Item) -> Unit,
    onOpenLabelOcr: (barcode: String?) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val tokens = GooseTheme.tokens

    var cameraGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { cameraGranted = it }
    var manualCode by remember { mutableStateOf("") }
    var lookingUpCode by remember { mutableStateOf<String?>(null) }
    var missedBarcode by remember { mutableStateOf<String?>(null) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    val analyzerHolder = remember { mutableStateOf<FoodBarcodeAnalyzer?>(null) }

    fun performLookup(rawCode: String) {
        val digits = rawCode.filter { it.isDigit() }
        if (digits.length < 6 || lookingUpCode != null) return
        lookingUpCode = digits
        missedBarcode = null
        scope.launch {
            val found = withContext(Dispatchers.IO) {
                CoreFood.barcode(digits) ?: if (
                    prefs.mode == FoodDataPrefs.ONLINE || (prefs.mode == FoodDataPrefs.PACKS && prefs.unknownBarcodesOnline)
                ) CoreFood.onlineBarcode(digits, Locale.getDefault().language) else null
            }
            lookingUpCode = null
            if (found != null) onFound(found) else {
                missedBarcode = digits
                analyzerHolder.value?.reset()
            }
        }
    }

    val analyzer = remember(context) {
        FoodBarcodeAnalyzer(callbackExecutor = ContextCompat.getMainExecutor(context)) { code -> performLookup(code) }
            .also { analyzerHolder.value = it }
    }

    DisposableEffect(owner, cameraGranted, previewView) {
        val view = previewView
        if (!cameraGranted || view == null) return@DisposableEffect onDispose {}
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        var boundPreview: Preview? = null
        var boundAnalysis: ImageAnalysis? = null
        val sessionExecutor = Executors.newSingleThreadExecutor()
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                if (disposed) return@addListener
                val provider = try { future.get() } catch (_: Exception) { null } ?: return@addListener
                if (disposed) return@addListener
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
                analysis.setAnalyzer(sessionExecutor, analyzer)
                val bound = try {
                    provider.unbindAll()
                    provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    true
                } catch (_: Exception) { false }
                if (disposed) {
                    analysis.clearAnalyzer()
                    try { provider.unbind(preview, analysis) } catch (_: Exception) {}
                } else if (bound) {
                    boundProvider = provider; boundPreview = preview; boundAnalysis = analysis
                } else analysis.clearAnalyzer()
            },
            ContextCompat.getMainExecutor(context),
        )
        onDispose {
            disposed = true
            boundAnalysis?.clearAnalyzer()
            try {
                if (boundPreview != null && boundAnalysis != null) boundProvider?.unbind(boundPreview, boundAnalysis)
                else boundProvider?.unbindAll()
            } catch (_: Exception) {}
            sessionExecutor.shutdown()
        }
    }

    GoosePageShell(title = "Barcode scan", subtitle = "On-device EAN · UPC · Code-128", onBack = onBack) {
        item(key = "barcode_body", contentType = "scanner") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                if (cameraGranted) {
                    AndroidView(
                        modifier = Modifier.fillMaxWidth().height(GooseSpacing.ChartSlabHeight),
                        factory = { ctx -> PreviewView(ctx).also { previewView = it } },
                        onRelease = { v -> if (previewView === v) previewView = null },
                    )
                } else {
                    GooseStatusStrip(title = "Camera permission needed", detail = "Grant camera access for on-device barcode decoding", dotColor = tokens.signalWarning)
                    GooseTextDoor("Allow camera", onClick = { askCamera.launch(Manifest.permission.CAMERA) })
                }
                lookingUpCode?.let { Text("Looking up $it…", style = GooseType.Caption.copy(color = tokens.signalLabActive)) }
                missedBarcode?.let { code ->
                    GooseSection(title = "Barcode $code not in catalog") {
                        GooseGhostButton(text = "Scan nutrition label", onClick = { onOpenLabelOcr(code) }, modifier = Modifier.fillMaxWidth())
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseTextField(value = manualCode, onValueChange = { manualCode = it }, placeholder = "Enter barcode digits", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                    GoosePrimaryButton(text = "Look up", enabled = manualCode.count { it.isDigit() } >= 6, onClick = { performLookup(manualCode) })
                }
            }
        }
    }
}

@Composable
internal fun FoodLabelOcrSubView(
    barcode: String?,
    onBack: () -> Unit,
    onSaved: (CoreFood.Item) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tokens = GooseTheme.tokens
    val draft = rememberSaveable(saver = FoodLabelOcrDraft.Saver) { FoodLabelOcrDraft() }
    var scanning by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var captureFile by remember { mutableStateOf<File?>(null) }

    fun readImageFile(file: File) {
        scanning = true
        notice = null
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                try {
                    FoodLabelOcr.readLabelText(context, file)?.let { lines -> CoreFood.parseLabel(lines) }
                } catch (_: Exception) { null }
            }
            scanning = false
            if (parsed == null) {
                notice = "Couldn’t read nutrition numbers from photo. Enter values below."
            } else {
                parsed.servingAmount?.let { draft.servingText = formatCompactDecimal(it, 1) }
                val merged = draft.values.toMutableMap()
                parsed.per100.forEach { (k, v) -> merged[k] = formatCompactDecimal(v, 1) }
                draft.values = merged
                notice = "Label values extracted — verify before saving."
            }
        }
    }

    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = captureFile
        if (ok && f != null && f.exists()) readImageFile(f)
    }
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            scope.launch {
                val temp = withContext(Dispatchers.IO) {
                    val dst = File(context.cacheDir, "label_ocr_pick.jpg")
                    context.contentResolver.openInputStream(uri)?.use { inp -> dst.outputStream().use { out -> inp.copyTo(out) } }
                    dst.takeIf { it.exists() && it.length() > 0L }
                }
                if (temp != null) readImageFile(temp)
            }
        }
    }

    val kcalVal = draft.values["energy_kcal"]?.replace(',', '.')?.toDoubleOrNull()
    val canSave = draft.name.isNotBlank() && kcalVal != null && kcalVal >= 0.0

    GoosePageShell(title = "Nutrition label", subtitle = barcode?.let { "Barcode $it · per 100g" } ?: "On-device label reader · per 100g", onBack = onBack) {
        item(key = "ocr_body", contentType = "ocr") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseGhostButton(
                        text = if (scanning) "Reading…" else "Camera",
                        icon = Icons.Rounded.CameraAlt,
                        enabled = !scanning,
                        onClick = {
                            runCatchingCancellable {
                                val dir = File(context.cacheDir, "camera").apply { mkdirs() }
                                val f = File(dir, "label_${System.currentTimeMillis()}.jpg")
                                captureFile = f
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f)
                                takePicture.launch(uri)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    GooseGhostButton(
                        text = "Gallery",
                        enabled = !scanning,
                        onClick = { pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        modifier = Modifier.weight(1f),
                    )
                }
                notice?.let { Text(it, style = GooseType.Caption.copy(color = tokens.contentSecondary)) }
                GooseTextField(value = draft.name, onValueChange = { draft.name = it }, placeholder = "Food name", modifier = Modifier.fillMaxWidth())
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseTextField(value = draft.brand, onValueChange = { draft.brand = it }, placeholder = "Brand (optional)", modifier = Modifier.weight(1f))
                    GooseTextField(value = draft.servingText, onValueChange = { draft.servingText = it }, placeholder = "Serving (g)", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                }
                LABEL_OCR_NUTRIENT_FIELDS.forEach { (key, label) ->
                    GooseTextField(
                        value = draft.values[key].orEmpty(),
                        onValueChange = { v -> draft.values = draft.values.toMutableMap().apply { put(key, v) } },
                        placeholder = label,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                GoosePrimaryButton(
                    text = "Save & stage food",
                    enabled = canSave,
                    onClick = {
                        val per100 = buildMap {
                            draft.values.forEach { (k, raw) -> raw.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { put(k, it) } }
                        }
                        val servingG = draft.servingText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                        val candidate = CoreFood.itemJson(
                            id = "own:${System.currentTimeMillis()}",
                            source = "own",
                            name = draft.name.trim(),
                            brand = draft.brand.trim().ifEmpty { null },
                            servingG = servingG,
                            servingLabel = servingG?.let { "${formatCompactDecimal(it, 0)}g" },
                            per100g = per100,
                            barcode = barcode,
                        )
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) { CoreFood.saveOwn(candidate, "label") }
                            if (saved != null) onSaved(saved) else notice = "Unable to save food. Check nutrient values."
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun FoodQuickMacroSubView(
    prefill: FoodVoiceIntent.QuickMacroIntent?,
    onBack: () -> Unit,
    onStageQuick: (name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?) -> Unit,
) {
    val prefillKey = prefill?.let { "${it.name}|${it.kcal}|${it.proteinG}|${it.carbsG}|${it.fatG}" }.orEmpty()
    val draft = rememberSaveable(prefillKey, saver = FoodQuickMacroDraft.Saver) { FoodQuickMacroDraft.fromPrefill(prefill) }
    val kcal = draft.kcalText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }

    GoosePageShell(title = "Quick macros", subtitle = "Direct energy & macro entry", onBack = onBack) {
        item(key = "quick_body", contentType = "quick") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseTextField(value = draft.name, onValueChange = { draft.name = it }, placeholder = "Label (e.g. Restaurant lunch)", modifier = Modifier.fillMaxWidth())
                GooseTextField(value = draft.kcalText, onValueChange = { draft.kcalText = it }, placeholder = "Calories (kcal)", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.fillMaxWidth())
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
                    GooseTextField(value = draft.proteinText, onValueChange = { draft.proteinText = it }, placeholder = "Protein (g)", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                    GooseTextField(value = draft.carbsText, onValueChange = { draft.carbsText = it }, placeholder = "Carbs (g)", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                    GooseTextField(value = draft.fatText, onValueChange = { draft.fatText = it }, placeholder = "Fat (g)", keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = Modifier.weight(1f))
                }
                GoosePrimaryButton(
                    text = "Add to plate",
                    enabled = kcal != null,
                    onClick = {
                        val validKcal = kcal ?: return@GoosePrimaryButton
                        onStageQuick(
                            draft.name.trim().ifEmpty { "Quick meal" },
                            validKcal,
                            draft.proteinText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 },
                            draft.carbsText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 },
                            draft.fatText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 },
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun FoodCoachPhotoSubView(
    readsPhotos: Boolean,
    onBack: () -> Unit,
    onAddLines: (List<CoreFood.CartLine>) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var description by rememberSaveable { mutableStateOf("") }
    var photoBase64 by remember { mutableStateOf<String?>(null) }
    var encodingPhoto by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var parsedLines by remember { mutableStateOf<List<CoreFood.CartLine>>(emptyList()) }
    var unmatched by remember { mutableStateOf<List<String>>(emptyList()) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            encodingPhoto = true
            scope.launch {
                photoBase64 = withContext(Dispatchers.IO) { FoodPhotoEncoder.encodeJpegBase64(context, uri) }
                encodingPhoto = false
            }
        }
    }

    GoosePageShell(title = "Photo & description", subtitle = "Coach opt-in · local catalog match", onBack = onBack) {
        item(key = "photo_body", contentType = "photo") {
            Column(Modifier.fillMaxWidth().padding(horizontal = GooseSpacing.PageEdge), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S12)) {
                GooseTextField(value = description, onValueChange = { description = it }, placeholder = "Describe meal (e.g. 200g salmon, rice, olive oil)", modifier = Modifier.fillMaxWidth())
                if (readsPhotos) {
                    GooseGhostButton(
                        text = when {
                            encodingPhoto -> "Encoding photo…"
                            photoBase64 != null -> "Replace photo"
                            else -> "Attach meal photo"
                        },
                        onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                GoosePrimaryButton(
                    text = if (working) "Matching…" else "Estimate portions",
                    enabled = !working && (description.isNotBlank() || photoBase64 != null),
                    onClick = {
                        working = true; failed = false
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                try { CoreFood.coachCart(description.trim(), photoBase64) } catch (_: Exception) { null }
                            }
                            working = false
                            if (res == null) failed = true else {
                                parsedLines = res.first
                                unmatched = res.second
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (failed) GooseStatusStrip(title = "Could not match meal", detail = "Try searching foods or entering quick macros.", dotColor = tokens.signalWarning)
                if (unmatched.isNotEmpty()) Text("Unmatched: ${unmatched.joinToString(", ")}", style = GooseType.Caption.copy(color = tokens.contentSecondary))
                if (parsedLines.isNotEmpty()) {
                    GooseSection(title = "Matched items") {
                        parsedLines.forEach { line ->
                            val kcal = ((line.item.per100g["energy_kcal"] ?: 0.0) * line.grams / 100.0).roundToInt()
                            GooseRecordRow(title = line.item.name, subtitle = "${line.grams.roundToInt()} g", trailingText = "$kcal kcal", showChevron = false)
                        }
                        Spacer(Modifier.height(GooseSpacing.S8))
                        GoosePrimaryButton(text = "Stage ${parsedLines.size} items", onClick = { onAddLines(parsedLines) }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}
