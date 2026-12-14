package com.rousecontext.app.ui.viewmodels

import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import com.rousecontext.api.NotificationSettings
import com.rousecontext.api.NotificationSettingsProvider
import com.rousecontext.api.PostSessionMode
import com.rousecontext.app.testing.MainDispatcherRule
import com.rousecontext.app.ui.screens.AuditHistoryItem
import com.rousecontext.app.ui.screens.AuditHistoryState
import com.rousecontext.app.ui.screens.AuditScrollRequest
import com.rousecontext.app.ui.screens.DateFilterOption
import com.rousecontext.app.ui.screens.ProviderFilterOption
import com.rousecontext.notifications.FieldEncryptor
import com.rousecontext.notifications.audit.AuditDao
import com.rousecontext.notifications.audit.AuditEntry
import com.rousecontext.notifications.audit.McpRequestDao
import com.rousecontext.notifications.audit.McpRequestEntry
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuditHistoryViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(testDispatcher)

    @Test
    fun `initial state has empty groups and default filters`() = runTest(testDispatcher) {
        val auditDao = mockk<AuditDao> {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(emptyList())
        }
        val vm = AuditHistoryViewModel(auditDao)

        vm.state.test {
            // First emission is the Loading initial value
            val loading = awaitItem()
            assertTrue(loading.isLoading)
            // Second emission is the loaded empty state
            val loaded = awaitItem()
            assertFalse(loaded.isLoading)
            assertTrue(loaded.groups.isEmpty())
            assertEquals(ProviderFilterOption.All, loaded.providerFilter)
            // #370: default changed from TODAY to LAST_7_DAYS so that
            // "View all" from the dashboard's rolling-24h teaser always
            // lands on a filter that encloses what the user just saw.
            assertEquals(DateFilterOption.LAST_7_DAYS, loaded.dateFilter)
        }
    }

    @Test
    fun `state transitions to error when dao throws`() = runTest(testDispatcher) {
        val auditDao = mockk<AuditDao> {
            every { observeByDateRange(any(), any(), any()) } returns flow {
                error("db unavailable")
            }
        }
        val vm = AuditHistoryViewModel(auditDao)

        vm.state.test {
            val loading = awaitItem()
            assertTrue(loading.isLoading)
            val error = awaitItem()
            assertFalse(error.isLoading)
            assertNotNull(error.errorMessage)
            assertEquals("db unavailable", error.errorMessage)
        }
    }

    @Test
    fun `entries are grouped by date`() = runTest(testDispatcher) {
        val now = System.currentTimeMillis()
        val entries = listOf(
            createEntry(1, now - 1000, "get_steps"),
            createEntry(2, now - 2000, "get_heart_rate")
        )
        val auditDao = mockk<AuditDao> {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(entries)
        }

        val vm = AuditHistoryViewModel(auditDao)

        vm.state.test {
            awaitItem() // initial
            val state = awaitItem()
            assertEquals(1, state.groups.size)
            assertEquals(2, state.groups[0].entries.size)
        }
    }

    @Test
    fun `changing provider filter queries with correct provider`() = runTest(testDispatcher) {
        val auditDao = mockk<AuditDao> {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(emptyList())
        }

        val vm = AuditHistoryViewModel(auditDao)

        vm.state.test {
            awaitItem()
            vm.setProviderFilter(ProviderFilterOption.Specific("health"))
            val state = awaitItem()
            assertEquals(ProviderFilterOption.Specific("health"), state.providerFilter)
        }

        verify { auditDao.observeByDateRange(any(), any(), "health") }
    }

    @Test
    fun `clearHistory deletes all entries`() = runTest(testDispatcher) {
        val auditDao = mockk<AuditDao> {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(emptyList())
            coEvery { deleteOlderThan(any()) } returns 5
        }

        val vm = AuditHistoryViewModel(auditDao)
        vm.clearHistory()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify { auditDao.deleteOlderThan(any()) }
    }

    @Test
    fun `showAllMcpMessages off only surfaces tool call items`() = runTest(testDispatcher) {
        val now = System.currentTimeMillis()
        val auditDao = mockk<AuditDao> {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(
                listOf(createEntry(1, now - 1000, "get_steps"))
            )
        }
        val mcpDao = mockk<McpRequestDao> {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(
                listOf(createRequest(10, now - 500, "tools/list"))
            )
        }
        val provider = providerWithShowAll(false)

        val vm = AuditHistoryViewModel(
            auditDao = auditDao,
            mcpRequestDao = mcpDao,
            settingsProvider = provider
        )

        vm.state.test {
            awaitItem()
            val state = awaitItem()
            assertEquals(1, state.groups.size)
            assertEquals(1, state.groups[0].items.size)
            assertTrue(state.groups[0].items[0] is AuditHistoryItem.ToolCall)
            assertFalse(state.showAllMcpMessages)
        }
        // The request DAO is never queried when the toggle is off.
        verify(exactly = 0) { mcpDao.observeByDateRange(any(), any(), any()) }
    }

    @Test
    fun `showAllMcpMessages on interleaves requests with tool calls descending`() =
        runTest(testDispatcher) {
            val now = System.currentTimeMillis()
            val tool1 = createEntry(1, now - 3_000, "get_steps")
            val tool2 = createEntry(2, now - 1_000, "get_sleep")
            val req1 = createRequest(10, now - 2_000, "tools/list")
            val req2 = createRequest(11, now - 500, "initialize")

            val auditDao = mockk<AuditDao> {
                every {
                    observeByDateRange(any(), any(), any())
                } returns flowOf(listOf(tool1, tool2))
            }
            val mcpDao = mockk<McpRequestDao> {
                every {
                    observeByDateRange(any(), any(), any())
                } returns flowOf(listOf(req1, req2))
            }
            val provider = providerWithShowAll(true)

            val vm = AuditHistoryViewModel(
                auditDao = auditDao,
                mcpRequestDao = mcpDao,
                settingsProvider = provider
            )

            vm.state.test {
                awaitItem() // initial loading
                val state = awaitItem()
                assertTrue(state.showAllMcpMessages)
                assertEquals(1, state.groups.size)
                val items = state.groups[0].items
                assertEquals(4, items.size)
                // Expected timestamp-desc ordering: req2, tool2, req1, tool1
                assertTrue(items[0] is AuditHistoryItem.Request)
                assertEquals("initialize", (items[0] as AuditHistoryItem.Request).method)
                assertTrue(items[1] is AuditHistoryItem.ToolCall)
                assertEquals(
                    "get_sleep",
                    (items[1] as AuditHistoryItem.ToolCall).entry.toolName
                )
                assertTrue(items[2] is AuditHistoryItem.Request)
                assertEquals("tools/list", (items[2] as AuditHistoryItem.Request).method)
                assertTrue(items[3] is AuditHistoryItem.ToolCall)
                assertEquals(
                    "get_steps",
                    (items[3] as AuditHistoryItem.ToolCall).entry.toolName
                )
            }
        }

    @Test
    fun `clientLabel from AuditEntry surfaces through to the view entry`() =
        runTest(testDispatcher) {
            val now = System.currentTimeMillis()
            val labeled = createEntry(1, now - 1_000, "get_steps")
                .copy(clientLabel = "Claude Desktop")
            val unlabeled = createEntry(2, now - 2_000, "get_sleep")
                .copy(clientLabel = null)
            val auditDao = mockk<AuditDao> {
                every {
                    observeByDateRange(any(), any(), any())
                } returns flowOf(listOf(labeled, unlabeled))
            }

            val vm = AuditHistoryViewModel(auditDao)

            vm.state.test {
                awaitItem() // initial loading
                val state = awaitItem()
                val entries = state.groups.single().entries
                // Order is timestamp-desc: labeled row (newer) first.
                assertEquals("Claude Desktop", entries[0].clientLabel)
                assertEquals(null, entries[1].clientLabel)
            }
        }

    @Test
    fun `scrollRequest resolves the target row to its day card's list index (#816)`() =
        runTest(testDispatcher) {
            val vm = AuditHistoryViewModel(twoDayDao())
            vm.requestScrollTo(1L)

            vm.state.test {
                assertEquals(AuditScrollRequest(entryId = 1L, itemIndex = 3), awaitResolved())
            }
        }

    @Test
    fun `scrollRequest has no index when the row is not in the loaded set (#816)`() =
        runTest(testDispatcher) {
            val vm = AuditHistoryViewModel(twoDayDao())
            vm.requestScrollTo(99L)

            vm.state.test {
                assertEquals(AuditScrollRequest(entryId = 99L, itemIndex = null), awaitResolved())
            }
        }

    @Test
    fun `consumed scroll target is not re-armed by the same request (#816)`() =
        runTest(testDispatcher) {
            val vm = AuditHistoryViewModel(twoDayDao())
            vm.requestScrollTo(1L)

            vm.state.test {
                awaitResolved()
                vm.consumeScrollTarget()
                assertEquals(null, awaitItem().scrollRequest)
                // Rotation / back navigation re-runs the destination's
                // LaunchedEffect with the same nav arg.
                vm.requestScrollTo(1L)
                testDispatcher.scheduler.advanceUntilIdle()
                expectNoEvents()
            }
        }

    @Test
    fun `scrollItemIndexFor matches tool-call rows only (#816)`() {
        val now = System.currentTimeMillis()
        val groups = AuditHistoryViewModel.groupMixedByDate(
            toolCallEntries = listOf(createEntry(1, now, "a")),
            requestEntries = listOf(createRequest(7, now - 1, "tools/list"))
        )

        assertEquals(1, AuditHistoryViewModel.scrollItemIndexFor(groups, 1L))
        assertEquals(null, AuditHistoryViewModel.scrollItemIndexFor(groups, 7L))
    }

    /** Ids 3 and 2 today, id 1 two days ago: two day groups. */
    private fun twoDayDao(): AuditDao {
        val now = System.currentTimeMillis()
        val twoDaysAgo = now - 2 * 24 * 60 * 60 * 1000L
        val entries = listOf(
            createEntry(1, twoDaysAgo, "old"),
            createEntry(2, now - 1, "b"),
            createEntry(3, now, "c")
        )
        return mockk {
            every { observeByDateRange(any(), any(), any()) } returns flowOf(entries)
        }
    }

    private suspend fun ReceiveTurbine<AuditHistoryState>.awaitResolved(): AuditScrollRequest {
        var item = awaitItem()
        while (item.scrollRequest == null) item = awaitItem()
        return item.scrollRequest!!
    }

    @Test
    fun `groupByDate groups entries by calendar date`() {
        val dayOneMs = 1750032000000L // 2025-06-16 00:00 UTC
        val dayTwoMs = dayOneMs + 24 * 60 * 60 * 1000L
        val entries = listOf(
            createEntry(1, dayOneMs + 1000, "a"),
            createEntry(2, dayOneMs + 2000, "b"),
            createEntry(3, dayTwoMs + 1000, "c")
        )
        val groups = AuditHistoryViewModel.groupByDate(entries)
        assertEquals(2, groups.size)
    }

    @Test
    fun `dateRangeFor returns correct range for Today`() {
        val (start, end) = AuditHistoryViewModel.dateRangeFor(DateFilterOption.TODAY)
        assertTrue(start <= System.currentTimeMillis())
        assertTrue(end >= start)
    }

    @Test
    fun `toHistoryEntry carries the cap-hit mark (#844)`() {
        val entry = AuditEntry(
            id = 1,
            sessionId = "s",
            toolName = "get_steps",
            provider = "health",
            timestampMillis = 0,
            durationMillis = 30_000,
            success = true,
            capHit = "TIMEOUT"
        )
        assertEquals(
            com.rousecontext.mcp.core.CapHit.TIMEOUT,
            AuditHistoryViewModel.toHistoryEntry(entry).capHit
        )
        assertEquals(null, AuditHistoryViewModel.toHistoryEntry(entry.copy(capHit = null)).capHit)
    }

    @Test
    fun `toHistoryEntry returns empty arguments when fieldEncryptor is null`() {
        // Regression for #383: when no FieldEncryptor is provided (for example in
        // surfaces that haven't been wired yet), the raw argumentsJson column
        // contains ciphertext and MUST NOT be rendered as the plain-text args.
        val entry = AuditEntry(
            id = 1,
            sessionId = "s1",
            toolName = "get_steps",
            provider = "health",
            timestampMillis = 1_000L,
            durationMillis = 42,
            success = true,
            argumentsJson = "Base64EncryptedBlob==",
            resultJson = "AnotherCipherBlob=="
        )
        val view = AuditHistoryViewModel.toHistoryEntry(entry, fieldEncryptor = null)
        assertEquals("", view.arguments)
        assertEquals(null, view.argumentsJson)
        assertEquals(null, view.resultJson)
    }

    @Test
    fun `toHistoryEntry returns empty arguments when decrypt returns null`() {
        // Regression for #383: FieldEncryptor.decrypt returns null on malformed
        // ciphertext, key rotation, etc. The view MUST render "" rather than
        // the raw ciphertext from the DB row.
        val encryptor = mockk<FieldEncryptor> {
            every { decrypt(any()) } returns null
        }
        val entry = AuditEntry(
            id = 1,
            sessionId = "s1",
            toolName = "get_steps",
            provider = "health",
            timestampMillis = 1_000L,
            durationMillis = 42,
            success = true,
            argumentsJson = "Base64EncryptedBlob==",
            resultJson = "AnotherCipherBlob=="
        )
        val view = AuditHistoryViewModel.toHistoryEntry(entry, fieldEncryptor = encryptor)
        assertEquals("", view.arguments)
        assertEquals(null, view.argumentsJson)
        assertEquals(null, view.resultJson)
    }

    @Test
    fun `toHistoryEntry uses decrypted plaintext when available`() {
        val encryptor = mockk<FieldEncryptor> {
            every { decrypt("cipherArgs") } returns """{"days":7}"""
            every { decrypt("cipherResult") } returns """{"total":5}"""
        }
        val entry = AuditEntry(
            id = 1,
            sessionId = "s1",
            toolName = "get_steps",
            provider = "health",
            timestampMillis = 1_000L,
            durationMillis = 42,
            success = true,
            argumentsJson = "cipherArgs",
            resultJson = "cipherResult"
        )
        val view = AuditHistoryViewModel.toHistoryEntry(entry, fieldEncryptor = encryptor)
        assertEquals("""{"days":7}""", view.arguments)
        assertEquals("""{"days":7}""", view.argumentsJson)
        assertEquals("""{"total":5}""", view.resultJson)
    }

    private fun createEntry(id: Long, timestampMillis: Long, toolName: String): AuditEntry =
        AuditEntry(
            id = id,
            sessionId = "session1",
            toolName = toolName,
            provider = "health",
            timestampMillis = timestampMillis,
            durationMillis = 50,
            success = true
        )

    private fun createRequest(id: Long, timestampMillis: Long, method: String): McpRequestEntry =
        McpRequestEntry(
            id = id,
            sessionId = "session1",
            provider = "health",
            method = method,
            timestampMillis = timestampMillis,
            durationMillis = 12,
            resultBytes = 128
        )

    private fun providerWithShowAll(value: Boolean): NotificationSettingsProvider {
        val snapshot = NotificationSettings(
            postSessionMode = PostSessionMode.SUMMARY,
            notificationPermissionGranted = true,
            showAllMcpMessages = value
        )
        return mockk {
            coEvery { settings() } returns snapshot
            every { observeSettings() } returns flowOf(snapshot)
            coEvery { setPostSessionMode(any()) } returns Unit
            coEvery { setShowAllMcpMessages(any()) } returns Unit
        }
    }
}
