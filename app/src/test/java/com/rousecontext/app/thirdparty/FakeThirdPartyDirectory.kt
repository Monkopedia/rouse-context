package com.rousecontext.app.thirdparty

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/** In-memory [ThirdPartyDirectory] for view-model tests (#851). */
class FakeThirdPartyDirectory(
    var picker: List<ThirdPartyPickerEntry> = emptyList(),
    var details: Map<String, ThirdPartyEnableDetails> = emptyMap(),
    providers: List<ThirdPartyProvider> = emptyList(),
    var enableOutcome: ThirdPartyEnableOutcome = ThirdPartyEnableOutcome.NotFound,
    var descriptions: Map<Pair<String, String>, String> = emptyMap()
) : ThirdPartyDirectory {

    val enabled = MutableStateFlow(providers)
    val enableCalls = mutableListOf<Pair<String, Boolean>>()
    val disabled = mutableListOf<String>()
    val shareCalls = mutableListOf<Pair<String, Boolean>>()

    override val changes: Flow<Unit> = enabled.map { }

    override fun appName(integrationId: String): String? = appNow(integrationId)?.name

    override suspend fun app(integrationId: String): ThirdPartyApp? = appNow(integrationId)

    private fun appNow(integrationId: String): ThirdPartyApp? =
        enabled.value.firstOrNull { it.integrationId == integrationId }?.app

    override suspend fun pickerEntries(): List<ThirdPartyPickerEntry> = picker

    override suspend fun enableDetails(packageName: String): ThirdPartyEnableDetails? =
        details[packageName]

    override suspend fun enabledProviders(): List<ThirdPartyProvider> = enabled.value

    override fun toolDescription(integrationId: String, toolName: String): String? =
        descriptions[integrationId to toolName]

    override suspend fun enable(
        packageName: String,
        shareClientName: Boolean
    ): ThirdPartyEnableOutcome {
        enableCalls += packageName to shareClientName
        return enableOutcome
    }

    override suspend fun disable(integrationId: String) {
        disabled += integrationId
        enabled.value = enabled.value.filterNot { it.integrationId == integrationId }
    }

    override suspend fun setShareClientName(integrationId: String, share: Boolean) {
        shareCalls += integrationId to share
        enabled.value = enabled.value.map {
            if (it.integrationId == integrationId) it.copy(shareClientName = share) else it
        }
    }

    companion object {
        const val RECIPE_ID = "ext-0123456789ab"
        val recipeBox = ThirdPartyApp(
            name = "Recipe Box",
            packageName = "com.example.recipebox",
            installSource = InstallSource.F_DROID
        )
    }
}
