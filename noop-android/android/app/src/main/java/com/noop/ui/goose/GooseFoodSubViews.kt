package com.noop.ui.goose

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
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.noop.core.CoreFood
import com.noop.food.FoodBarcodeAnalyzer
import com.noop.food.FoodDataPrefs
import com.noop.food.FoodLabelOcr
import com.noop.food.FoodPhotoEncoder
import com.noop.food.FoodVoiceIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.roundToInt

@Composable
internal fun foodLoggerFieldColors(): TextFieldColors {
    val tokens = GooseTheme.tokens
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = tokens.contentPrimary,
        unfocusedTextColor = tokens.contentPrimary,
        focusedBorderColor = tokens.contentPrimary,
        unfocusedBorderColor = tokens.borderGridRule,
        focusedLabelColor = tokens.contentSecondary,
        unfocusedLabelColor = tokens.contentTertiary,
        cursorColor = tokens.contentPrimary,
        focusedContainerColor = tokens.surfaceSlab,
        unfocusedContainerColor = tokens.surfaceSlab,
    )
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

    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraGranted = granted
    }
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
                    prefs.mode == FoodDataPrefs.ONLINE ||
                    (prefs.mode == FoodDataPrefs.PACKS && prefs.unknownBarcodesOnline)
                ) {
                    CoreFood.onlineBarcode(digits, Locale.getDefault().language)
                } else {
                    null
                }
            }
            lookingUpCode = null
            if (found != null) {
                onFound(found)
            } else {
                missedBarcode = digits
                analyzerHolder.value?.reset()
            }
        }
    }

    val analyzer = remember(context) {
        FoodBarcodeAnalyzer(callbackExecutor = ContextCompat.getMainExecutor(context)) { code ->
            performLookup(code)
        }.also { analyzerHolder.value = it }
    }

    DisposableEffect(owner, cameraGranted, previewView) {
        val view = previewView
        if (!cameraGranted || view == null) {
            return@DisposableEffect onDispose {}
        }
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        var boundPreview: Preview? = null
        var boundAnalysis: ImageAnalysis? = null
        val sessionExecutor = Executors.newSingleThreadExecutor()
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener(
            {
                if (disposed) return@addListener
                val provider = try {
                    future.get()
                } catch (_: Exception) {
                    null
                } ?: return@addListener
                if (disposed) return@addListener
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(view.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(sessionExecutor, analyzer)
                val bound = try {
                    provider.unbindAll()
                    provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                    true
                } catch (_: Exception) {
                    false
                }
                if (disposed) {
                    analysis.clearAnalyzer()
                    try {
                        provider.unbind(preview, analysis)
                    } catch (_: Exception) {
                        // Best-effort camera unbind on rapid dispose
                    }
                } else if (bound) {
                    boundProvider = provider
                    boundPreview = preview
                    boundAnalysis = analysis
                } else {
                    analysis.clearAnalyzer()
                }
            },
            mainExecutor,
        )
        onDispose {
            disposed = true
            boundAnalysis?.clearAnalyzer()
            val preview = boundPreview
            val analysis = boundAnalysis
            try {
                if (preview != null && analysis != null) {
                    boundProvider?.unbind(preview, analysis)
                } else {
                    boundProvider?.unbindAll()
                }
            } catch (_: Exception) {
                // Best-effort camera teardown
            }
            boundProvider = null
            boundPreview = null
            boundAnalysis = null
            sessionExecutor.shutdown()
        }
    }

    FoodBarcodeScannerBody(
        cameraGranted = cameraGranted,
        lookingUpCode = lookingUpCode,
        missedBarcode = missedBarcode,
        manualCode = manualCode,
        onBack = onBack,
        onRequestCamera = { askCamera.launch(Manifest.permission.CAMERA) },
        onPreviewCreated = { previewView = it },
        onPreviewReleased = { view -> if (previewView === view) previewView = null },
        onManualCodeChange = { manualCode = it },
        onLookupManual = { performLookup(manualCode) },
        onOpenLabelOcr = onOpenLabelOcr,
    )
}

@Composable
private fun FoodBarcodeScannerBody(
    cameraGranted: Boolean,
    lookingUpCode: String?,
    missedBarcode: String?,
    manualCode: String,
    onBack: () -> Unit,
    onRequestCamera: () -> Unit,
    onPreviewCreated: (PreviewView) -> Unit,
    onPreviewReleased: (PreviewView) -> Unit,
    onManualCodeChange: (String) -> Unit,
    onLookupManual: () -> Unit,
    onOpenLabelOcr: (barcode: String?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val fieldColors = foodLoggerFieldColors()
    Column(modifier = Modifier.fillMaxSize()) {
        GooseSubpageHeader(
            title = "Barcode Scan",
            subtitle = "OFFLINE ZXING · EAN / UPC / CODE-128",
            onBack = onBack,
            instrumentMode = true,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (cameraGranted) {
                AndroidView(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                        .clip(GooseShapes.Card)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card),
                    factory = { ctx -> PreviewView(ctx).also(onPreviewCreated) },
                    onRelease = onPreviewReleased,
                )
            } else {
                GooseStatusStrip(
                    title = "Camera permission needed",
                    detail = "Grant camera access for on-device barcode decoding",
                    dotColor = tokens.signalWarning,
                    actionLabel = "ALLOW",
                    onAction = onRequestCamera,
                )
            }

            lookingUpCode?.let { code ->
                Text(
                    text = "LOOKING UP $code...",
                    style = GooseType.MonoLabel.copy(color = tokens.signalLabActive),
                )
            }

            missedBarcode?.let { code ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(GooseShapes.Card)
                        .background(tokens.surfaceSlab)
                        .border(0.5.dp, tokens.borderGridRule, GooseShapes.Card)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "BARCODE NOT IN LOCAL CATALOG · $code",
                        style = GooseType.MonoLabel.copy(color = tokens.signalWarning),
                    )
                    GoosePrimaryButton(
                        text = "Scan Nutrition Label",
                        icon = Icons.Rounded.CameraAlt,
                        onClick = { onOpenLabelOcr(code) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = manualCode,
                    onValueChange = onManualCodeChange,
                    singleLine = true,
                    label = { Text("Barcode Number", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.weight(1f),
                )
                GooseGhostButton(
                    text = "Lookup",
                    enabled = manualCode.count { it.isDigit() } >= 6 && lookingUpCode == null,
                    onClick = onLookupManual,
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceSlab,
                    borderColor = tokens.borderGridRule,
                )
            }

            GooseGhostButton(
                text = "Scan Nutrition Label Without Barcode",
                onClick = { onOpenLabelOcr(null) },
                accent = tokens.contentPrimary,
                containerColor = tokens.surfaceSlab,
                borderColor = tokens.borderGridRule,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

private val LABEL_NUTRIENT_FIELDS: List<Pair<String, String>> = listOf(
    "energy_kcal" to "Energy (kcal / 100g)",
    "protein_g" to "Protein (g / 100g)",
    "carbs_g" to "Carbs (g / 100g)",
    "fat_g" to "Fat (g / 100g)",
    "sat_fat_g" to "Sat. Fat (g / 100g)",
    "sugar_g" to "Sugar (g / 100g)",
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
                    put(
                        "values",
                        JSONObject().apply {
                            draft.values.forEach { (k, v) -> put(k, v) }
                        },
                    )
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
internal fun FoodLabelOcrSubView(
    barcode: String?,
    onBack: () -> Unit,
    onSaved: (CoreFood.Item) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val fieldColors = foodLoggerFieldColors()

    val draft = rememberSaveable(saver = FoodLabelOcrDraft.Saver) { FoodLabelOcrDraft() }
    var reading by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }

    val photoFile = remember(context) {
        val dir = File(context.cacheDir, "food").apply { mkdirs() }
        File(dir, "label.jpg")
    }

    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken ->
        if (!taken) return@rememberLauncherForActivityResult
        reading = true
        scope.launch {
            val parsed = withContext(Dispatchers.IO) {
                try {
                    FoodLabelOcr.readLabelText(context, photoFile)?.let { lines -> CoreFood.parseLabel(lines) }
                } finally {
                    photoFile.delete()
                }
            }
            reading = false
            parsed?.let { label ->
                draft.values = draft.values + label.per100.mapValues { (_, v) -> formatCompactDecimal(v, 1) }
                label.servingAmount?.let { draft.servingText = formatCompactDecimal(it, 1) }
            }
        }
    }

    fun launchCamera() {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", photoFile)
        takePhoto.launch(uri)
    }

    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) launchCamera()
    }

    fun parseNum(raw: String?): Double? =
        raw?.replace(',', '.')?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }

    val requiredComplete = draft.name.isNotBlank() &&
        listOf("energy_kcal", "protein_g", "carbs_g", "fat_g").all { parseNum(draft.values[it]) != null }

    Column(modifier = Modifier.fillMaxSize()) {
        GooseSubpageHeader(
            title = "Nutrition Label",
            subtitle = barcode?.let { "BARCODE $it · TESSERACT OCR" } ?: "CUSTOM FOOD · TESSERACT OCR",
            onBack = onBack,
            instrumentMode = true,
        )
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item(key = "ocr_btn") {
                GooseGhostButton(
                    text = if (reading) "Reading Label..." else "Photograph Nutrition Label",
                    icon = Icons.Rounded.CameraAlt,
                    enabled = !reading,
                    onClick = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                            PackageManager.PERMISSION_GRANTED
                        ) {
                            launchCamera()
                        } else {
                            askCamera.launch(Manifest.permission.CAMERA)
                        }
                    },
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceSlab,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item(key = "ocr_name") {
                OutlinedTextField(
                    value = draft.name,
                    onValueChange = { draft.name = it },
                    singleLine = true,
                    label = { Text("Food Name", style = GooseType.MonoCaption) },
                    textStyle = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item(key = "ocr_brand") {
                OutlinedTextField(
                    value = draft.brand,
                    onValueChange = { draft.brand = it },
                    singleLine = true,
                    label = { Text("Brand (optional)", style = GooseType.MonoCaption) },
                    textStyle = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            items(items = LABEL_NUTRIENT_FIELDS, key = { it.first }) { (key, label) ->
                OutlinedTextField(
                    value = draft.values[key].orEmpty(),
                    onValueChange = { next -> draft.values = draft.values + (key to next) },
                    singleLine = true,
                    label = { Text(label, style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item(key = "ocr_serving") {
                OutlinedTextField(
                    value = draft.servingText,
                    onValueChange = { draft.servingText = it },
                    singleLine = true,
                    label = { Text("Serving Size (g, optional)", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (saveError != null) {
                item(key = "ocr_err") {
                    Text(
                        text = saveError!!,
                        style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                    )
                }
            }
            item(key = "ocr_save") {
                GoosePrimaryButton(
                    text = if (saving) "Saving..." else "Save & Stage Food",
                    enabled = requiredComplete && !saving,
                    onClick = {
                        val per100 = draft.values.mapNotNull { (k, v) -> parseNum(v)?.let { k to it } }.toMap().toMutableMap()
                        per100["salt_g"]?.let { salt ->
                            if ("sodium_mg" !in per100) per100["sodium_mg"] = salt / 2.5 * 1_000.0
                        }
                        val item = CoreFood.itemJson(
                            id = "own:new",
                            source = "online",
                            name = draft.name.trim(),
                            brand = draft.brand.trim().ifBlank { null },
                            servingG = parseNum(draft.servingText)?.takeIf { it > 0.0 },
                            servingLabel = null,
                            per100g = per100,
                            barcode = barcode,
                        )
                        saving = true
                        saveError = null
                        scope.launch {
                            val saved = withContext(Dispatchers.IO) { CoreFood.saveOwn(item, "label") }
                            saving = false
                            if (saved != null) {
                                onSaved(saved)
                            } else {
                                saveError = "Unable to save food. Check nutrient values."
                            }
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
    mealSlot: String?,
    formattedTime: String,
    submitting: Boolean,
    onBack: () -> Unit,
    onStageToPlate: (StagedIntakeItem.Food) -> Unit,
    onLogImmediate: (name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?) -> Unit,
) {
    val tokens = GooseTheme.tokens
    val fieldColors = foodLoggerFieldColors()
    val prefillKey = prefill?.let { "${it.name}|${it.kcal}|${it.proteinG}|${it.carbsG}|${it.fatG}" }.orEmpty()
    val draft = rememberSaveable(prefillKey, saver = FoodQuickMacroDraft.Saver) {
        FoodQuickMacroDraft.fromPrefill(prefill)
    }

    fun parseNum(raw: String): Double? =
        raw.replace(',', '.')?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
    val validKcal = parseNum(draft.kcalText)?.takeIf { it in 1.0..19_999.0 }
    val origin = if (prefill != null) "voice" else "quick"

    Column(modifier = Modifier.fillMaxSize()) {
        GooseSubpageHeader(
            title = "Quick Calories & Macros",
            subtitle = "${mealSlot?.uppercase(Locale.US) ?: "AUTO"} · $formattedTime",
            onBack = onBack,
            instrumentMode = true,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = draft.name,
                onValueChange = { draft.name = it },
                singleLine = true,
                label = { Text("Meal Name", style = GooseType.MonoCaption) },
                placeholder = { Text("Quick meal", style = GooseType.Body.copy(color = tokens.contentTertiary)) },
                textStyle = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                shape = GooseShapes.Control,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = draft.kcalText,
                onValueChange = { draft.kcalText = it },
                singleLine = true,
                label = { Text("Energy (kcal)", style = GooseType.MonoCaption) },
                textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                shape = GooseShapes.Control,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = draft.proteinText,
                    onValueChange = { draft.proteinText = it },
                    singleLine = true,
                    label = { Text("Protein (g)", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = draft.carbsText,
                    onValueChange = { draft.carbsText = it },
                    singleLine = true,
                    label = { Text("Carbs (g)", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = draft.fatText,
                    onValueChange = { draft.fatText = it },
                    singleLine = true,
                    label = { Text("Fat (g)", style = GooseType.MonoCaption) },
                    textStyle = GooseType.MonoValue.copy(color = tokens.contentPrimary),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    shape = GooseShapes.Control,
                    colors = fieldColors,
                    modifier = Modifier.weight(1f),
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GooseGhostButton(
                    text = "Stage on Plate",
                    enabled = validKcal != null && !submitting,
                    onClick = {
                        val kcal = validKcal ?: return@GooseGhostButton
                        val resolvedName = draft.name.trim().ifEmpty { "Quick meal" }
                        onStageToPlate(
                            StagedIntakeItem.Food(
                                key = "food:quick:${resolvedName.lowercase(Locale.US)}:${kcal.roundToInt()}:${System.nanoTime()}",
                                label = resolvedName,
                                origin = origin,
                                quickKcal = kcal,
                                quickProteinG = parseNum(draft.proteinText),
                                quickCarbsG = parseNum(draft.carbsText),
                                quickFatG = parseNum(draft.fatText),
                            ),
                        )
                    },
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceSlab,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.weight(1f),
                )
                GoosePrimaryButton(
                    text = if (submitting) "Saving..." else "Log Quick Meal",
                    enabled = validKcal != null && !submitting,
                    onClick = {
                        val kcal = validKcal ?: return@GoosePrimaryButton
                        onLogImmediate(
                            draft.name.trim().ifEmpty { "Quick meal" },
                            kcal,
                            parseNum(draft.proteinText),
                            parseNum(draft.carbsText),
                            parseNum(draft.fatText),
                        )
                    },
                    modifier = Modifier.weight(1f),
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
    val fieldColors = foodLoggerFieldColors()

    var description by rememberSaveable { mutableStateOf("") }
    var photoBase64 by remember { mutableStateOf<String?>(null) }
    var encodingPhoto by remember { mutableStateOf(false) }
    var photoEncodeFailed by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var parsedLines by remember { mutableStateOf<List<CoreFood.CartLine>>(emptyList()) }
    var unmatched by remember { mutableStateOf<List<String>>(emptyList()) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            encodingPhoto = true
            photoEncodeFailed = false
            scope.launch {
                val encoded = withContext(Dispatchers.IO) { FoodPhotoEncoder.encodeJpegBase64(context, uri) }
                photoBase64 = encoded
                photoEncodeFailed = encoded == null
                encodingPhoto = false
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        GooseSubpageHeader(
            title = "Meal Photo & AI Parse",
            subtitle = "COACH OPT-IN · LOCAL CATALOG MATCH",
            onBack = onBack,
            instrumentMode = true,
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                minLines = 2,
                maxLines = 4,
                label = { Text("Describe Meal", style = GooseType.MonoCaption) },
                placeholder = {
                    Text(
                        text = "200g grilled salmon, 150g jasmine rice, broccoli",
                        style = GooseType.Body.copy(color = tokens.contentTertiary),
                    )
                },
                textStyle = GooseType.Body.copy(color = tokens.contentPrimary),
                shape = GooseShapes.Control,
                colors = fieldColors,
                modifier = Modifier.fillMaxWidth(),
            )

            if (readsPhotos) {
                GooseGhostButton(
                    text = when {
                        encodingPhoto -> "Encoding Photo..."
                        photoBase64 == null -> "Attach Meal Photo"
                        else -> "Photo Attached (Replace)"
                    },
                    icon = Icons.Rounded.CameraAlt,
                    enabled = !encodingPhoto && !working,
                    onClick = {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    accent = tokens.contentPrimary,
                    containerColor = tokens.surfaceSlab,
                    borderColor = tokens.borderGridRule,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (photoEncodeFailed) {
                Text(
                    text = "Unable to decode selected photo",
                    style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                )
            }

            GooseGhostButton(
                text = when {
                    encodingPhoto -> "Encoding Photo..."
                    working -> "Parsing..."
                    else -> "Find Matching Foods"
                },
                enabled = !working && !encodingPhoto && (description.isNotBlank() || photoBase64 != null),
                onClick = {
                    working = true
                    failed = false
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            CoreFood.coachCart(description.trim(), photoBase64)
                        }
                        working = false
                        if (result == null) {
                            failed = true
                        } else {
                            parsedLines = result.first
                            unmatched = result.second
                        }
                    }
                },
                accent = tokens.contentPrimary,
                containerColor = tokens.surfaceSlab,
                borderColor = tokens.borderGridRule,
                modifier = Modifier.fillMaxWidth(),
            )

            if (failed) {
                Text(
                    text = "Coach meal parsing failed",
                    style = GooseType.MonoCaption.copy(color = tokens.signalWarning),
                )
            }

            if (parsedLines.isNotEmpty()) {
                GooseHairlineDivider(color = tokens.borderGridRule)
                parsedLines.forEach { line ->
                    val kcal = (line.item.scaled(line.grams)["energy_kcal"] ?: 0.0).roundToInt()
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = line.item.name,
                            style = GooseType.TabularSmall.copy(color = tokens.contentPrimary),
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "${formatCompactDecimal(line.grams, 1)} g · $kcal kcal",
                            style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                        )
                    }
                }
                GoosePrimaryButton(
                    text = "Stage ${parsedLines.size} Matched on Plate",
                    onClick = {
                        val lineOrigin = if (photoBase64 != null) "photo" else "coach"
                        onAddLines(parsedLines.map { it.copy(origin = lineOrigin) })
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (unmatched.isNotEmpty()) {
                Text(
                    text = "Unmatched: ${unmatched.joinToString(", ")}",
                    style = GooseType.MonoCaption.copy(color = tokens.contentTertiary),
                )
            }
        }
    }
}
