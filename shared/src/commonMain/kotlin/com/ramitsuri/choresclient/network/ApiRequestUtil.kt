package com.ramitsuri.choresclient.network

import com.ramitsuri.choresclient.model.Result
import com.ramitsuri.choresclient.model.error.Error
import io.ktor.client.call.body
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.ServerResponseException
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.errors.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException

suspend inline fun <reified T> apiRequest(
    ioDispatcher: CoroutineDispatcher,
    crossinline call: suspend () -> HttpResponse
): Result<T> {
    return withContext(ioDispatcher) {
        try {
            val response = call()
            when {
                response.status == HttpStatusCode.OK -> {
                    val data: T = response.body()
                    Result.Success(data)
                }

                response.status == HttpStatusCode.Created && T::class == Unit::class -> {
                    val data: T = response.body()
                    Result.Success(data)
                }

                else -> {
                    Result.Failure(Error.Unknown(null))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ServerResponseException) {
            Result.Failure(Error.Server(throwable = e))
        } catch (e: IOException) {
            Result.Failure(Error.NoInternet(e))
        } catch (e: ClientRequestException) {
            Result.Failure(Error.Unknown(e))
        } catch (e: SerializationException) {
            Result.Failure(Error.Unknown(e))
        } catch (e: Exception) {
            Result.Failure(Error.Unknown(e))
        }
    }
}