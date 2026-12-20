package com.ramitsuri.choresclient.network

import com.ramitsuri.choresclient.model.Result
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test

@Serializable
private data class TestDto(val name: String)

class ApiRequestUtilTest {

    @Test
    fun testInvalidJsonReturnsFailure() = runTest {
        val mockEngine = MockEngine { _ ->
            respond(
                content = "{ invalid json }",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }
        val client = HttpClient(mockEngine) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }

        val result: Result<TestDto> = apiRequest(Dispatchers.Unconfined) {
            client.get("http://localhost/test")
        }

        assertTrue(result is Result.Failure)
    }

    @Test(expected = CancellationException::class)
    fun testCancellationExceptionIsRethrown() = runTest {
        apiRequest<TestDto>(Dispatchers.Unconfined) {
            throw CancellationException("Cancelled")
        }
    }
}
