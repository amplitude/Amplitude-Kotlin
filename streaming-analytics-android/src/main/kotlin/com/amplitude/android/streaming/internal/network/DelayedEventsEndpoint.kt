package com.amplitude.android.streaming.internal.network

import com.amplitude.android.streaming.internal.StreamingDiGraph
import com.amplitude.android.streaming.internal.util.DiGraph.Companion.weak
import com.amplitude.common.Logger
import com.amplitude.core.Configuration
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URISyntaxException

private const val HTTP_TOO_MANY_REQUESTS = 429
private const val CONNECT_TIMEOUT_MILLIS = 15_000
private const val READ_TIMEOUT_MILLIS = 20_000

internal val StreamingDiGraph.delayedEventsEndpoint: DelayedEventsEndpoint by weak {
    DelayedEventsEndpoint(
        configuration = configuration,
        delayedEventsBaseUrl = delayedEventsBaseUrl,
        logger = logger,
        ioDispatcher = ioDispatcher,
    )
}

internal class DelayedEventsEndpoint(
    private val configuration: Configuration,
    private val delayedEventsBaseUrl: DelayedEventsBaseUrl,
    private val logger: Logger,
    private val ioDispatcher: CoroutineDispatcher,
) {
    suspend fun send(request: DelayedEventsRequestDto): DelayedEventsResult =
        withContext(ioDispatcher) {
            if (configuration.offline == true) return@withContext DelayedEventsResult.Offline
            val requestBody =
                try {
                    request.toJson(configuration.apiKey)
                } catch (error: SerializationException) {
                    return@withContext serializationFailure(error)
                } catch (error: IllegalArgumentException) {
                    return@withContext serializationFailure(error)
                }

            val connection =
                try {
                    delayedEventsBaseUrl.url("delayed").openConnection() as? HttpURLConnection
                } catch (error: URISyntaxException) {
                    logger.error("Invalid delayed-events URI: ${error::class.java.name}")
                    return@withContext DelayedEventsResult.Failure(statusCode = null)
                } catch (error: IOException) {
                    logger.error("Failed to open delayed-events connection: ${error::class.java.name}")
                    return@withContext DelayedEventsResult.Failure(statusCode = null)
                } ?: run {
                    logger.error("Delayed-events URL is not HTTP")
                    return@withContext DelayedEventsResult.Failure(statusCode = null)
                }

            try {
                connection.requestMethod = "POST"
                connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
                connection.readTimeout = READ_TIMEOUT_MILLIS
                connection.doInput = true
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("Accept", "application/json")
                connection.outputStream.use {
                    it.write(requestBody.toByteArray(Charsets.UTF_8))
                }
                val statusCode = connection.responseCode
                when (statusCode) {
                    in 200..299 -> DelayedEventsResult.Success
                    HTTP_TOO_MANY_REQUESTS -> DelayedEventsResult.RateLimited
                    in 400..499 -> DelayedEventsResult.FailureNoRetry(statusCode)
                    else -> DelayedEventsResult.Failure(statusCode)
                }
            } catch (error: IOException) {
                logger.error("Delayed-events request failed: ${error::class.java.name}")
                DelayedEventsResult.Failure(statusCode = null)
            } finally {
                connection.disconnect()
            }
        }

    private fun serializationFailure(error: Exception): DelayedEventsResult.Failure {
        logger.error("Failed to serialize delayed-events request: ${error::class.java.name}")
        return DelayedEventsResult.Failure(statusCode = null)
    }
}
