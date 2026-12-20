package com.ramitsuri.choresclient.viewmodel

import com.ramitsuri.choresclient.android.testutils.FakeKeyValueStore
import com.ramitsuri.choresclient.data.settings.PrefManager
import com.ramitsuri.choresclient.network.api.LoginApi
import com.ramitsuri.choresclient.repositories.LoginRepository
import com.ramitsuri.choresclient.utils.ContentDownloadRequestHandler
import com.ramitsuri.choresclient.utils.PushMessageTokenUploadHandler
import com.ramitsuri.choresclient.utils.SyncStatus
import com.ramitsuri.choresclient.utils.SyncWorkState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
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
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LoginViewModelTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var prefManager: PrefManager
    private lateinit var fakePushTokenUploader: FakePushMessageTokenUploadHandler
    private lateinit var fakeContentDownloadRequestHandler: FakeContentDownloadRequestHandler

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val keyValueStore = FakeKeyValueStore()
        prefManager = PrefManager(keyValueStore, keyValueStore)
        fakePushTokenUploader = FakePushMessageTokenUploadHandler()
        fakeContentDownloadRequestHandler = FakeContentDownloadRequestHandler()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun testLogin_success_callsPushTokenUpload_andLoggedInOnlyOnSucceeded() = runTest(testDispatcher) {
        val loginRepository = createLoginRepository(success = true)
        val viewModel = LoginViewModel(
            repository = loginRepository,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
            pushMessageTokenUploadHandler = fakePushTokenUploader,
            prefManager = prefManager,
            isDebug = false
        )

        backgroundScope.launch { viewModel.state.collect() }
        backgroundScope.launch { viewModel.isLoggedIn.collect() }

        viewModel.onIdUpdated("user1")
        viewModel.onKeyUpdated("key1")

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.ENQUEUED
        viewModel.login()
        testScheduler.advanceUntilIdle()

        assertTrue(fakePushTokenUploader.uploadCalled)
        assertTrue(fakeContentDownloadRequestHandler.lastForceDownload == true)
        assertFalse(viewModel.isLoggedIn.value)
        assertTrue(viewModel.state.value.loading)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.RUNNING
        testScheduler.advanceUntilIdle()
        assertFalse(viewModel.isLoggedIn.value)
        assertTrue(viewModel.state.value.loading)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.SUCCEEDED
        testScheduler.advanceUntilIdle()
        assertTrue(viewModel.isLoggedIn.value)
        assertFalse(viewModel.state.value.loading)
    }

    @Test
    fun testLogin_syncFailed_stopsLoading_setsError_isLoggedInStaysFalse() = runTest(testDispatcher) {
        val loginRepository = createLoginRepository(success = true)
        val viewModel = LoginViewModel(
            repository = loginRepository,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
            pushMessageTokenUploadHandler = fakePushTokenUploader,
            prefManager = prefManager,
            isDebug = false
        )

        backgroundScope.launch { viewModel.state.collect() }
        backgroundScope.launch { viewModel.isLoggedIn.collect() }

        viewModel.onIdUpdated("user1")
        viewModel.onKeyUpdated("key1")

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.ENQUEUED
        viewModel.login()
        testScheduler.advanceUntilIdle()

        assertTrue(fakePushTokenUploader.uploadCalled)
        assertTrue(fakeContentDownloadRequestHandler.lastForceDownload == true)
        assertFalse(viewModel.isLoggedIn.value)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.FAILED
        testScheduler.advanceUntilIdle()

        assertFalse(viewModel.isLoggedIn.value)
        assertFalse(viewModel.state.value.loading)
        assertNotNull(viewModel.state.value.error)
    }

    @Test
    fun testLogin_syncCancelled_stopsLoading_setsError_isLoggedInStaysFalse() = runTest(testDispatcher) {
        val loginRepository = createLoginRepository(success = true)
        val viewModel = LoginViewModel(
            repository = loginRepository,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
            pushMessageTokenUploadHandler = fakePushTokenUploader,
            prefManager = prefManager,
            isDebug = false
        )

        backgroundScope.launch { viewModel.state.collect() }
        backgroundScope.launch { viewModel.isLoggedIn.collect() }

        viewModel.onIdUpdated("user1")
        viewModel.onKeyUpdated("key1")

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.ENQUEUED
        viewModel.login()
        testScheduler.advanceUntilIdle()

        assertTrue(fakePushTokenUploader.uploadCalled)

        fakeContentDownloadRequestHandler.stateFlow.value = SyncWorkState.CANCELLED
        testScheduler.advanceUntilIdle()

        assertFalse(viewModel.isLoggedIn.value)
        assertFalse(viewModel.state.value.loading)
        assertNotNull(viewModel.state.value.error)
    }

    @Test
    fun testLogin_repositoryFailure_setsError_stopsLoading() = runTest(testDispatcher) {
        val loginRepository = createLoginRepository(success = false)
        val viewModel = LoginViewModel(
            repository = loginRepository,
            contentDownloadRequestHandler = fakeContentDownloadRequestHandler,
            pushMessageTokenUploadHandler = fakePushTokenUploader,
            prefManager = prefManager,
            isDebug = false
        )

        backgroundScope.launch { viewModel.state.collect() }
        backgroundScope.launch { viewModel.isLoggedIn.collect() }

        viewModel.onIdUpdated("user1")
        viewModel.onKeyUpdated("key1")

        viewModel.login()
        testScheduler.advanceUntilIdle()

        assertFalse(fakePushTokenUploader.uploadCalled)
        assertFalse(viewModel.isLoggedIn.value)
        assertFalse(viewModel.state.value.loading)
        assertNotNull(viewModel.state.value.error)
    }

    private fun createLoginRepository(success: Boolean): LoginRepository {
        val mockEngine = MockEngine(io.ktor.client.engine.mock.MockEngineConfig().apply {
            dispatcher = testDispatcher
            addHandler { _ ->
                if (success) {
                    respond(
                        content = """{"authToken":"token123"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    )
                } else {
                    respond(
                        content = "Unauthorized",
                        status = HttpStatusCode.Unauthorized,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString())
                    )
                }
            }
        })
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
            defaultRequest {
                contentType(ContentType.Application.Json)
            }
        }
        val loginApi = LoginApi(client, "http://localhost", testDispatcher)
        return LoginRepository(loginApi, prefManager)
    }

    private class FakePushMessageTokenUploadHandler : PushMessageTokenUploadHandler {
        var uploadCalled = false
        override fun upload() {
            uploadCalled = true
        }
    }

    private class FakeContentDownloadRequestHandler : ContentDownloadRequestHandler {
        val stateFlow = MutableStateFlow(SyncWorkState.UNKNOWN)
        var lastForceDownload: Boolean? = null

        override fun requestImmediateDownload(
            forceDownload: Boolean,
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ): Flow<SyncWorkState> {
            lastForceDownload = forceDownload
            return stateFlow
        }

        override fun requestDelayedDownload(
            forceRemindPastDue: Boolean,
            forceRemindFuture: Boolean
        ) {}

        override fun getSyncStatusFlow(): Flow<SyncStatus> = flowOf(SyncStatus())
    }
}
