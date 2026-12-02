package com.noop.concierge

import android.content.Context
import com.noop.ai.AiCoach
import com.noop.ai.AiKeyStore
import com.noop.ai.AiProvider
import com.noop.prefs.NoopPrefs

/**
 * Authoritative fail-closed denial reasons for Tier-1 (opt-in Local LAN / BYOK) Concierge calls.
 */
enum class GateDenialReason {
    COACH_DISABLED,
    MISSING_PROVIDER_KEY,
    CUSTOM_NOT_CONNECTED,
    CUSTOM_URL_DISALLOWED,
    CUSTOM_MODEL_MISSING,
    NO_CONSENT,
    MULTIMODAL_DISABLED,
}

/**
 * Result of evaluating the 4 fail-closed Tier-1 network gates.
 */
data class GateDecision(
    val allowed: Boolean,
    val reason: GateDenialReason? = null,
    val message: String? = null,
)

/**
 * Centralized fail-closed 4-gate predicate guarding every Tier-1 (Local LAN Ollama/LM Studio or
 * encrypted BYOK) Concierge text or vision call before any socket is opened:
 *
 * 1. Master switch: `NoopPrefs.coachEnabled(ctx)` (default `false`, `0 0 0 0` fresh install).
 * 2. Provider auth / LAN boundary:
 *    - Cloud (`OPENAI`, `ANTHROPIC`, `GEMINI`): owner-pinned `AiKeyStore.read(ctx, provider) != null`.
 *    - Local LAN (`CUSTOM`): `AiKeyStore.readCustomConnected(ctx)` + `AiCoach.isAllowedCustomUrl(url)`
 *      (`https://` or private LAN / loopback / link-local / `.local` `http://`) + non-blank model.
 * 3. Health data sharing consent: `AiKeyStore.readConsent(ctx)` (default `false`).
 * 4. Multimodal vision consent (when `requiresVision = true`): `NoopPrefs.coachMultimodal(ctx)`
 *    (`KEY_COACH_MULTIMODAL`, default `false`).
 */
object ConciergeTier1Gate {

    /**
     * Pure JVM-testable evaluator enforcing all 4 fail-closed gates without touching Android prefs.
     */
    fun evaluate(
        coachEnabled: Boolean,
        provider: AiProvider,
        hasProviderKey: Boolean,
        customConnected: Boolean,
        customBaseUrl: String,
        customModel: String,
        consentGranted: Boolean,
        coachMultimodal: Boolean,
        requiresVision: Boolean,
    ): GateDecision {
        // Gate 1: Master Private Coach switch (strictly default OFF)
        if (!coachEnabled) {
            return GateDecision(
                allowed = false,
                reason = GateDenialReason.COACH_DISABLED,
                message = "Private Coach is off.",
            )
        }

        // Gate 2: Provider authentication or Local LAN URL boundary
        if (provider == AiProvider.CUSTOM) {
            if (!customConnected || customBaseUrl.isBlank()) {
                return GateDecision(
                    allowed = false,
                    reason = GateDenialReason.CUSTOM_NOT_CONNECTED,
                    message = "Local / LAN server is not connected.",
                )
            }
            if (!AiCoach.isAllowedCustomUrl(customBaseUrl)) {
                return GateDecision(
                    allowed = false,
                    reason = GateDenialReason.CUSTOM_URL_DISALLOWED,
                    message = "Plain http:// is only allowed for localhost, private LAN IPs, link-local IPs, or .local hostnames.",
                )
            }
            if (customModel.isBlank()) {
                return GateDecision(
                    allowed = false,
                    reason = GateDenialReason.CUSTOM_MODEL_MISSING,
                    message = "No model selected.",
                )
            }
        } else {
            if (!hasProviderKey) {
                return GateDecision(
                    allowed = false,
                    reason = GateDenialReason.MISSING_PROVIDER_KEY,
                    message = "No API key set for ${provider.displayName}.",
                )
            }
        }

        // Gate 3: Explicit health data sharing consent (strictly default OFF)
        if (!consentGranted) {
            return GateDecision(
                allowed = false,
                reason = GateDenialReason.NO_CONSENT,
                message = "Data sharing consent is off.",
            )
        }

        // Gate 4: Explicit multimodal vision gate when sending images (strictly default OFF)
        if (requiresVision && !coachMultimodal) {
            return GateDecision(
                allowed = false,
                reason = GateDenialReason.MULTIMODAL_DISABLED,
                message = "Multimodal photo vision is off.",
            )
        }

        return GateDecision(allowed = true)
    }

    /**
     * Evaluate all 4 fail-closed gates from persisted [NoopPrefs] and [AiKeyStore] state.
     * Makes zero network calls and fails closed if any store read fails.
     */
    fun evaluate(ctx: Context, requiresVision: Boolean): GateDecision {
        val appCtx = ctx.applicationContext ?: ctx
        val coachEnabled = try {
            NoopPrefs.coachEnabled(appCtx)
        } catch (_: Exception) {
            false
        }
        if (!coachEnabled) {
            return GateDecision(
                allowed = false,
                reason = GateDenialReason.COACH_DISABLED,
                message = "Private Coach is off.",
            )
        }

        val provider = try {
            AiKeyStore.readProvider(appCtx)
        } catch (_: Exception) {
            return GateDecision(
                allowed = false,
                reason = GateDenialReason.COACH_DISABLED,
                message = "Private Coach configuration is unavailable.",
            )
        }

        val hasProviderKey = try {
            AiKeyStore.read(appCtx, provider) != null
        } catch (_: Exception) {
            false
        }
        val customConnected = try {
            AiKeyStore.readCustomConnected(appCtx)
        } catch (_: Exception) {
            false
        }
        val customBaseUrl = try {
            AiKeyStore.readCustomBaseUrl(appCtx)
        } catch (_: Exception) {
            ""
        }
        val customModel = try {
            AiKeyStore.readModel(appCtx, provider)
        } catch (_: Exception) {
            ""
        }
        val consentGranted = try {
            AiKeyStore.readConsent(appCtx)
        } catch (_: Exception) {
            false
        }
        val coachMultimodal = try {
            NoopPrefs.coachMultimodal(appCtx)
        } catch (_: Exception) {
            false
        }

        return evaluate(
            coachEnabled = coachEnabled,
            provider = provider,
            hasProviderKey = hasProviderKey,
            customConnected = customConnected,
            customBaseUrl = customBaseUrl,
            customModel = customModel,
            consentGranted = consentGranted,
            coachMultimodal = coachMultimodal,
            requiresVision = requiresVision,
        )
    }

    /** Convenience boolean predicate for all 4 fail-closed Tier-1 gates. */
    fun canCall(ctx: Context, requiresVision: Boolean): Boolean =
        evaluate(ctx, requiresVision).allowed

    /**
     * Throws [IllegalStateException] with a clear user-facing message if any fail-closed gate
     * denies the request. Must be called BEFORE opening any network socket.
     */
    fun requireAllowed(ctx: Context, requiresVision: Boolean) {
        val decision = evaluate(ctx, requiresVision)
        if (!decision.allowed) {
            throw IllegalStateException(decision.message ?: "Private Coach Tier 1 is unavailable.")
        }
    }
}
