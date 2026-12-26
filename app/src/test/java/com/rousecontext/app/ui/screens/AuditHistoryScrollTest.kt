package com.rousecontext.app.ui.screens

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import com.rousecontext.app.ui.theme.RouseContextTheme
import com.rousecontext.app.ui.viewmodels.AuditHistoryViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        val groups = groups(days = 5, rows = 6)
        val target = idOf(day = 4, row = 5, rows = 6)
        setContent(
            groups,
            AuditScrollRequest(target, AuditHistoryViewModel.scrollItemIndexFor(groups, target))
        )

        composeRule.onNodeWithText(toolName(4, 5)).assertIsDisplayed()
        assertEquals(1, consumed)
    }

    @Test
    fun scrollRequest_bringsRowDeepInALongDayIntoView() {
        // Scrolling to day 1's card leaves its top rows on screen; row 19 is
        // far below them and only comes into view through bringIntoView (#934).
        val groups = groups(days = 3, rows = LONG_DAY)
        val target = idOf(day = 1, row = LONG_DAY - 1, rows = LONG_DAY)
        setContent(
            groups,
            AuditScrollRequest(target, AuditHistoryViewModel.scrollItemIndexFor(groups, target))
        )

        composeRule.onNodeWithText(toolName(1, LONG_DAY - 1)).assertIsDisplayed()
        assertEquals(1, consumed)
    }

    @Test
    fun scrollItemIndex_isTheRenderedDayCardOfTheTargetRow() {
        // Ties scrollItemIndexFor to the real LazyColumn (#934): scrolling the
        // list to that index must put day 1's card, not its header or any
        // other item, at the top of the viewport.
        val groups = groups(days = 3, rows = LONG_DAY)
        val target = idOf(day = 1, row = 0, rows = LONG_DAY)
        setContent(groups, request = null)

        val index = AuditHistoryViewModel.scrollItemIndexFor(groups, target)!!
        composeRule.onNode(hasScrollToIndexAction()).performScrollToIndex(index)
        composeRule.waitForIdle()

        composeRule.onNodeWithText(toolName(1, 0)).assertIsDisplayed()
        assertTrue("helper sees on-screen rows", isVisible(toolName(1, 0)))
        assertTrue("day 1 header must be above the viewport", !isVisible(dayLabel(1)))
        assertTrue("day 0 rows must be above the viewport", !isVisible(toolName(0, LONG_DAY - 1)))
    }

    @Test
    fun unresolvedScrollRequest_staysAtTopAndIsConsumed() {
        setContent(groups(days = 5, rows = 6), AuditScrollRequest(entryId = 29L, itemIndex = null))

        composeRule.onNodeWithText(toolName(0, 0)).assertIsDisplayed()
        composeRule.onNodeWithText(toolName(4, 5)).assertDoesNotExist()
        assertEquals(1, consumed)
    }

    private fun setContent(groups: List<AuditHistoryGroup>, request: AuditScrollRequest?) {
        composeRule.setContent {
            RouseContextTheme(darkTheme = true) {
                AuditHistoryContent(
                    state = AuditHistoryState(groups = groups, scrollRequest = request),
                    onScrollRequestConsumed = { consumed++ }
                )
            }
        }
        composeRule.waitForIdle()
    }

    /** True when some node with [text] has a non-empty, unclipped-by-viewport area. */
    private fun isVisible(text: String): Boolean = composeRule.onAllNodesWithText(text)
        .fetchSemanticsNodes()
        .any { it.boundsInRoot.height > 0f && it.boundsInRoot.width > 0f }

    private fun groups(days: Int, rows: Int) = List(days) { g ->
        AuditHistoryGroup.ofEntries(
            dayLabel(g),
            List(rows) { r ->
                AuditHistoryEntry(
                    id = idOf(g, r, rows),
                    time = "10:${r.toString().padStart(2, '0')} AM",
                    toolName = toolName(g, r),
                    durationMs = 10,
                    arguments = "{}"
                )
            }
        )
    }

    private fun idOf(day: Int, row: Int, rows: Int) = (day * rows + row).toLong()

    private fun dayLabel(day: Int) = "Day $day"

    private fun toolName(group: Int, row: Int) = "tool-$group-$row"

    private companion object {
        const val LONG_DAY = 20
    }
}
