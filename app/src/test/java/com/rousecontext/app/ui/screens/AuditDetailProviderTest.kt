package com.rousecontext.app.ui.screens

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.rousecontext.app.thirdparty.ThirdPartyLabel
import com.rousecontext.app.ui.theme.RouseContextTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The audit detail's Provider section never shows a third-party id (#880). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [33],
    qualifiers = "w400dp-h800dp-xxhdpi",
    application = com.rousecontext.app.TestApplication::class
)
class AuditDetailProviderTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val extId = "ext-0123456789ab"

    private fun show(label: ThirdPartyLabel?, provider: String = extId) {
        composeRule.setContent {
            RouseContextTheme(darkTheme = true) {
                AuditDetailContent(
                    uiState = AuditDetailUiState.Loaded(
                        AuditDetailState(
                            toolName = "search_recipes",
                            provider = provider,
                            thirdPartyLabel = label
                        )
                    )
                )
            }
        }
    }

    @Test
    fun removedProvider_showsRemovedAppNotId() {
        show(ThirdPartyLabel.Removed)
        composeRule.onNodeWithText("Removed app").assertIsDisplayed()
        composeRule.onAllNodesWithText(extId).assertCountEquals(0)
    }

    @Test
    fun disabledButNamedProvider_showsName() {
        show(ThirdPartyLabel.Named("Recipe Box"))
        composeRule.onNodeWithText("Recipe Box").assertIsDisplayed()
        composeRule.onAllNodesWithText(extId).assertCountEquals(0)
    }

    @Test
    fun builtInProvider_showsItsId() {
        show(label = null, provider = "health")
        composeRule.onNodeWithText("health").assertIsDisplayed()
    }
}
