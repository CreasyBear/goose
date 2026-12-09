package com.noop.ui.biohack

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.biohack.JournalProposal
import com.noop.core.runCatchingCancellable
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import com.noop.ui.BottomBarStyleStore
import com.noop.ui.JournalCatalogItem
import com.noop.ui.today.canOfferJournalCoachRefinement
import com.noop.ui.today.hasProviderKey
import com.noop.ui.today.isCoachConfigured
import com.noop.ui.today.parseCoachJournalRefinementJson
import com.noop.ui.normJournalKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Coach refinement hook for the confirm sheet: the caller's own, or the configured Coach when the owner has
 * switched it on, consented and set a key. Null when neither applies, which hides the door.
 */
@Composable
internal fun rememberJournalCoachRefinement(
    onRefineWithCoach: ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)?,
    structuredCatalog: List<JournalCatalogItem>,
    onError: (String?) -> Unit,
): ((String, List<String>, (List<JournalProposal>) -> Unit) -> Unit)? {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val displayNamesByNorm = remember(structuredCatalog) { structuredCatalog.associate { normJournalKey(it.canonical) to it.display } }
    @Suppress("UNUSED_VARIABLE")
    val barCoachFlag = BottomBarStyleStore.coachEnabled
    var eligible by remember { mutableStateOf(false) }
    LaunchedEffect(onRefineWithCoach, context, barCoachFlag) {
        eligible = onRefineWithCoach != null || withContext(Dispatchers.IO) {
            val provider = AiKeyStore.readProvider(context)
            canOfferJournalCoachRefinement(
                coachEnabled = NoopPrefs.coachEnabled(context),
                consentGranted = AiKeyStore.readConsent(context),
                configured = isCoachConfigured(
                    provider = provider,
                    hasKey = hasProviderKey(context, provider),
                    customConnected = AiKeyStore.readCustomConnected(context),
                ),
            )
        }
    }
    return remember(onRefineWithCoach, eligible, context, displayNamesByNorm) {
        when {
            onRefineWithCoach != null -> onRefineWithCoach
            !eligible -> null
            else -> { rawText: String, canonicals: List<String>, onResult: (List<JournalProposal>) -> Unit ->
                onError(null)
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatchingCancellable {
                            val appCtx = context.applicationContext
                            val systemPrompt = "Extract structured journal answers from one sentence. " +
                                "Return ONLY a JSON array of objects with keys canonical, yes, numeric, note. " +
                                "Only use canonical strings from the provided list. Never invent entries."
                            val userPrompt = buildString {
                                appendLine("Sentence: $rawText")
                                appendLine("Allowed canonicals:")
                                canonicals.forEach { appendLine("- $it") }
                            }
                            val reply = AiCoach(WhoopRepository.from(appCtx)).completeMinimal(appCtx, systemPrompt, userPrompt)
                            parseCoachJournalRefinementJson(reply, canonicals, displayNamesByNorm)
                        }
                    }
                    result.onFailure { err ->
                        onError(err.message?.takeIf { it.isNotBlank() } ?: "Couldn’t refine with Coach. Check key and connection.")
                    }
                    onResult(result.getOrDefault(emptyList()))
                }
                Unit
            }
        }
    }
}
