package com.rousecontext.app.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.rousecontext.app.ui.theme.RouseContextTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A per-call notification tap (#816) lands on the audit screen with an
 * [AuditScrollRequest]; the list must scroll that call's row into view, and
 * must stay put when the row could not be resolved.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [33],
    qualifiers = "w400dp-h800dp-xxhdpi",
    application = com.rousecontext.app.TestApplication::class
)
class AuditHistoryScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    private var consumed = 0

    @Test
    fun scrollRequest_bringsTargetRowIntoView() {
        // Last row of the last day: far below the first screen.
        setContent(AuditScrollRequest(entryId = targetId, itemIndex = 2 * (GROUPS - 1) + 1))

        composeRule.onNodeWithText(toolName(GROUPS - 1, ROWS - 1)).assertIsDisplayed()
        assertEquals(1, consumed)
    }

    @Test
    fun unresolvedScrollRequest_staysAtTopAndIsConsumed() {
        setContent(AuditScrollRequest(entryId = targetId, itemIndex = null))

        composeRule.onNodeWithText(toolName(0, 0)).assertIsDisplayed()
        composeRule.onNodeWithText(toolName(GROUPS - 1, ROWS - 1)).assertDoesNotExist()
        assertEquals(1, consumed)
    }

    private fun setContent(request: AuditScrollRequest) {
        composeRule.setContent {
            RouseContextTheme(darkTheme = true) {
                AuditHistoryContent(
                    state = AuditHistoryState(groups = groups(), scrollRequest = request),
                    onScrollRequestConsumed = { consumed++ }
                )
            }
        }
        composeRule.waitForIdle()
    }

    private fun groups() = List(GROUPS) { g ->
        AuditHistoryGroup.ofEntries(
            "Day $g",
            List(ROWS) { r ->
                AuditHistoryEntry(
                    id = (g * ROWS + r).toLong(),
                    time = "10:0$r AM",
                    toolName = toolName(g, r),
                    durationMs = 10,
                    arguments = "{}"
                )
            }
        )
    }

    private fun toolName(group: Int, row: Int) = "tool-$group-$row"

    private companion object {
        const val GROUPS = 5
        const val ROWS = 6
        val targetId = (GROUPS * ROWS - 1).toLong()
    }
}
