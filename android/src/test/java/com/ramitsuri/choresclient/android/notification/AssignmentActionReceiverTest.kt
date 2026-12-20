package com.ramitsuri.choresclient.android.notification

import android.content.Intent
import com.ramitsuri.choresclient.android.utils.NotificationAction
import com.ramitsuri.choresclient.model.Result
import com.ramitsuri.choresclient.model.entities.TaskAssignment
import com.ramitsuri.choresclient.model.enums.SnoozeType
import com.ramitsuri.choresclient.model.view.TaskAssignmentDetails
import com.ramitsuri.choresclient.repositories.TaskAssignmentsRepository
import com.ramitsuri.choresclient.utils.LogHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class AssignmentActionReceiverTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var fakeRepository: TestTaskAssignmentsRepository
    private lateinit var testReceiver: TestAssignmentActionReceiver

    @Before
    fun setUp() {
        stopKoin()
        fakeRepository = TestTaskAssignmentsRepository()
        testReceiver = TestAssignmentActionReceiver()

        startKoin {
            modules(module {
                single<CoroutineScope> { CoroutineScope(testDispatcher) }
                single<TaskAssignmentsRepository> { fakeRepository }
                single {
                    LogHelper(
                        enableLocal = false,
                        enableRemote = false,
                        deviceDetails = "test"
                    )
                }
            })
        }
    }

    @After
    fun tearDown() {
        stopKoin()
    }

    @Test
    fun testNullAssignmentIdReturnsEarlyWithoutGoAsyncOrRepositoryCall() = runTest {
        testReceiver.action = NotificationAction.COMPLETE.action
        testReceiver.assignmentId = null

        testReceiver.onReceive(null, null)

        assertFalse(testReceiver.goAsyncCalled)
        assertFalse(fakeRepository.markDoneCalled)
    }

    @Test
    fun testBlankAssignmentIdReturnsEarlyWithoutGoAsyncOrRepositoryCall() = runTest {
        testReceiver.action = NotificationAction.COMPLETE.action
        testReceiver.assignmentId = "   "

        testReceiver.onReceive(null, null)

        assertFalse(testReceiver.goAsyncCalled)
        assertFalse(fakeRepository.markDoneCalled)
    }

    @Test
    fun testCompleteActionCallsRepositoryAndFinishesPendingResult() = runTest {
        testReceiver.action = NotificationAction.COMPLETE.action
        testReceiver.assignmentId = "assignment-123"

        testReceiver.onReceive(null, null)

        assertTrue(testReceiver.goAsyncCalled)
        assertTrue(fakeRepository.markDoneCalled)
        assertEquals("assignment-123", fakeRepository.lastMarkedDoneId)
        assertEquals(1, testReceiver.fakePendingResult.finishCalledCount)
    }

    @Test
    fun testWontDoActionCallsRepositoryAndFinishesPendingResult() = runTest {
        testReceiver.action = NotificationAction.WONT_DO.action
        testReceiver.assignmentId = "assignment-123"

        testReceiver.onReceive(null, null)

        assertTrue(testReceiver.goAsyncCalled)
        assertTrue(fakeRepository.markWontDoCalled)
        assertEquals("assignment-123", fakeRepository.lastMarkedWontDoId)
        assertEquals(1, testReceiver.fakePendingResult.finishCalledCount)
    }

    @Test
    fun testSnoozeActionCallsRepositoryAndFinishesPendingResult() = runTest {
        testReceiver.action = NotificationAction.SNOOZE.action
        testReceiver.assignmentId = "assignment-123"

        testReceiver.onReceive(null, null)

        assertTrue(testReceiver.goAsyncCalled)
        assertTrue(fakeRepository.snoozeRequested)
        assertEquals("assignment-123", fakeRepository.lastSnoozeId)
        assertEquals(1, testReceiver.fakePendingResult.finishCalledCount)
    }

    @Test
    fun testFinishesPendingResultEvenWhenRepositoryThrowsException() = runTest {
        fakeRepository.shouldThrow = true
        testReceiver.action = NotificationAction.COMPLETE.action
        testReceiver.assignmentId = "assignment-123"

        testReceiver.onReceive(null, null)

        assertTrue(testReceiver.goAsyncCalled)
        assertTrue(fakeRepository.markDoneCalled)
        assertEquals(1, testReceiver.fakePendingResult.finishCalledCount)
    }
}

private class TestAssignmentActionReceiver : AssignmentActionReceiver() {
    var action: String? = null
    var assignmentId: String? = null
    var goAsyncCalled = false
    val fakePendingResult = FakePendingResultWrapper()

    override fun getAction(intent: Intent?): String? = action ?: super.getAction(intent)

    override fun getAssignmentId(intent: Intent?): String? = assignmentId ?: super.getAssignmentId(intent)

    override fun callGoAsync(): PendingResultWrapper {
        goAsyncCalled = true
        return fakePendingResult
    }
}

private class FakePendingResultWrapper : AssignmentActionReceiver.PendingResultWrapper {
    var finishCalledCount = 0

    override fun finish() {
        finishCalledCount++
    }
}

private class TestTaskAssignmentsRepository : TaskAssignmentsRepository {
    var markDoneCalled = false
    var lastMarkedDoneId: String? = null
    var markWontDoCalled = false
    var lastMarkedWontDoId: String? = null
    var snoozeRequested = false
    var lastSnoozeId: String? = null
    var shouldThrow = false

    override suspend fun refresh(forceRemindPastDue: Boolean, forceRemindFuture: Boolean) {}
    override suspend fun fetchAndSaveCompleted(): Result<Unit> = Result.Success(Unit)
    override suspend fun deleteOldCompleted(now: Instant) {}
    override fun getLocalFlow(loggedInMemberId: String): Flow<List<TaskAssignmentDetails>> = flowOf(emptyList())
    override fun getCompletedLocalFlow(loggedInMemberId: String): Flow<List<TaskAssignmentDetails>> = flowOf(emptyList())
    override suspend fun getLocal(id: String): TaskAssignment? = null
    override suspend fun transfer(taskAssignmentId: String) {}

    override suspend fun markTaskAssignmentDone(taskAssignmentId: String, doneTime: Instant) {
        markDoneCalled = true
        lastMarkedDoneId = taskAssignmentId
        if (shouldThrow) {
            throw RuntimeException("Network error")
        }
    }

    override suspend fun markTaskAssignmentWontDo(taskAssignmentId: String, wontDoTime: Instant) {
        markWontDoCalled = true
        lastMarkedWontDoId = taskAssignmentId
        if (shouldThrow) {
            throw RuntimeException("Network error")
        }
    }

    override suspend fun onSnoozeRequested(assignmentId: String, snoozeType: SnoozeType) {
        snoozeRequested = true
        lastSnoozeId = assignmentId
        if (shouldThrow) {
            throw RuntimeException("Network error")
        }
    }
}