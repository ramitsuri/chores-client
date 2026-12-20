package com.ramitsuri.choresclient.viewmodel

import com.ramitsuri.choresclient.android.testutils.FakeKeyValueStore
import com.ramitsuri.choresclient.data.settings.PrefManager
import com.ramitsuri.choresclient.utils.ContentDownloadRequestHandler
import com.ramitsuri.choresclient.utils.DispatcherProvider
import com.ramitsuri.choresclient.utils.LogHelper
import com.ramitsuri.choresclient.utils.SyncStatus
import com.ramitsuri.choresclient.utils.SyncWorkState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var prefManager: PrefManager
    private lateinit var fakeContentDownloadRequestHandler: FakeContentDownloadRequestHandler
    private lateinit var dispatcherProvider: DispatcherProvider
    private lateinit var logHelper: LogHelper

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val keyValueStore = FakeKeyValueStore()
        prefManager = PrefManager(keyValueStore, keyValueStore)
        fakeContentDownloadRequestHandler = FakeContentDownloadRequestHandler()
        dispatcherProvider = DispatcherProvider(
            io = testDispatcher,
            default = testDispatcher,
            main = testDispatcher
        )
        logHelper = LogHelper(enableLocal = false, enableRemote = false, deviceDetails = "test")
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testSyncRequested_keepsLoadingTrueDuringEnqueuedAndRunning_stopsLoadingOnTerminalState() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
            prefManager = prefManager,
            dispatchers = dispatcherProvider,
            logger = logHelper
        )

        backgroundScope.launch { viewModel.state.collect() }

        val initialSyncTime = Instant.fromEpochMilliseconds(100L)
        prefManager.setLastSyncTime(initialSyncTime)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.ENQUEUED
        viewModel.syncRequested()
        testScheduler.runCurrent()

        assertTrue(viewModel.state.value.syncViewState.loading)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.RUNNING
        testScheduler.runCurrent()

        assertTrue(viewModel.state.value.syncViewState.loading)

        val newSyncTime = Instant.fromEpochMilliseconds(5000L)
        prefManager.setLastSyncTime(newSyncTime)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.SUCCEEDED
        testScheduler.runCurrent()

        assertFalse(viewModel.state.value.syncViewState.loading)
        assertEquals(newSyncTime, viewModel.state.value.syncViewState.lastSyncTime)
    }

    @Test
    fun testSyncRequested_stopsLoadingOnFailedState() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
            prefManager = prefManager,
            dispatchers = dispatcherProvider,
            logger = logHelper
        )

        backgroundScope.launch { viewModel.state.collect() }

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.ENQUEUED
        viewModel.syncRequested()
        testScheduler.runCurrent()

        assertTrue(viewModel.state.value.syncViewState.loading)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.FAILED
        testScheduler.runCurrent()

        assertFalse(viewModel.state.value.syncViewState.loading)
    }

    @Test
    fun testSyncRequested_stopsLoadingOnCancelledState() = runTest(testDispatcher) {
        val viewModel = SettingsViewModel(
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
            prefManager = prefManager,
            dispatchers = dispatcherProvider,
            logger = logHelper
        )

        backgroundScope.launch { viewModel.state.collect() }

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.ENQUEUED
        viewModel.syncRequested()
        testScheduler.runCurrent()

        assertTrue(viewModel.state.value.syncViewState.loading)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.CANCELLED
        testScheduler.runCurrent()

        assertFalse(viewModel.state.value.syncViewState.loading)
    }

    private class FakeContentDownloadRequestHandler : ContentDownloadRequestHandler {
        val stateFlow = MutableStateFlow(SyncWorkState.UNKNOWN)

        override fun requestImmediateDownload(
            forceDownload: Boolean,
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ): Flow<SyncWorkState> = stateFlow

        override fun requestDelayedDownload(
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ) {}

        override fun getSyncStatusFlow(): Flow<SyncStatus> = flowOf(SyncStatus())
    }
}
