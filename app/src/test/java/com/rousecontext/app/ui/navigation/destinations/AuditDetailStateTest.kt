package com.rousecontext.app.ui.navigation.destinations

import com.rousecontext.app.thirdparty.FakeThirdPartyDirectory
import com.rousecontext.app.thirdparty.ThirdPartyCondition
import com.rousecontext.app.thirdparty.ThirdPartyLabel
import com.rousecontext.app.thirdparty.ThirdPartyProvider
import com.rousecontext.notifications.audit.AuditEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The audit detail names third-party providers like the activity rows do (#880). */
class AuditDetailStateTest {

    private fun entry(provider: String) = AuditEntry(
        sessionId = "s",
        toolName = "search_recipes",
        provider = provider,
        timestampMillis = 0L,
        durationMillis = 1L,
        success = true
    )

    private fun state(provider: String, directory: FakeThirdPartyDirectory) = runBlocking {
        auditDetailState(entry(provider), { it }, directory)
    }

    @Test
    fun `a removed third-party provider is labelled removed, not by its id`() {
        val state = state(FakeThirdPartyDirectory.RECIPE_ID, FakeThirdPartyDirectory())
        assertNull(state.thirdParty)
        assertEquals(ThirdPartyLabel.Removed, state.thirdPartyLabel)
    }

    @Test
    fun `an enabled third-party provider carries its app and its name`() {
        val directory = FakeThirdPartyDirectory(
            providers = listOf(
                ThirdPartyProvider(
                    integrationId = FakeThirdPartyDirectory.RECIPE_ID,
                    app = FakeThirdPartyDirectory.recipeBox,
                    condition = ThirdPartyCondition.Ready,
                    shareClientName = false,
                    settingsActivity = null
                )
            )
        )
        val state = state(FakeThirdPartyDirectory.RECIPE_ID, directory)
        assertEquals(FakeThirdPartyDirectory.recipeBox, state.thirdParty)
        assertEquals(ThirdPartyLabel.Named("Recipe Box"), state.thirdPartyLabel)
    }

    @Test
    fun `a built-in provider has no third-party label`() {
        val state = state("health", FakeThirdPartyDirectory())
        assertNull(state.thirdParty)
        assertNull(state.thirdPartyLabel)
    }
}
