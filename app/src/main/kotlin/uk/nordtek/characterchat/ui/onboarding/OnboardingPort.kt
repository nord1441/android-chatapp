package uk.nordtek.characterchat.ui.onboarding

import kotlinx.coroutines.flow.Flow
import java.time.Instant

/** Live status of the checklist items. Notion is optional. */
data class OnboardingStatus(val character: Boolean, val llm: Boolean, val notion: Boolean)

/** What the onboarding checklist needs from the app (implemented by AppContainer, faked in tests). */
interface OnboardingPort {
    /** Epoch millis of the accepted data notice; null = not accepted yet. */
    val consentAcceptedAt: Flow<Long?>

    suspend fun acceptConsent(at: Instant)

    /** Persists `onboardingDone = true`. */
    suspend fun markDone()

    /** Reads the current state of each item (re-read when the user comes back from a settings screen). */
    suspend fun status(): OnboardingStatus
}
