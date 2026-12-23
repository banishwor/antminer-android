package com.example.antminerconnectiontest.data

import com.burgstaller.okhttp.AuthenticationCacheInterceptor
import com.burgstaller.okhttp.CachingAuthenticatorDecorator
import com.burgstaller.okhttp.digest.CachingAuthenticator
import com.burgstaller.okhttp.digest.Credentials
import com.burgstaller.okhttp.digest.DigestAuthenticator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Result representing the outcome of testing the connection to an Antminer.
 */
sealed interface ConnectionResult {
    data class Success(
        val statusCode: Int,
        val responseBody: String,
        val executionTimeMs: Long
    ) : ConnectionResult

    data class Failure(
        val errorType: ErrorType,
        val message: String,
        val statusCode: Int? = null,
        val details: String? = null
    ) : ConnectionResult
}

enum class ErrorType {
    INVALID_IP,
    AUTHENTICATION_FAILED,
    TIMEOUT,
    UNREACHABLE,
    HTTP_ERROR,
    UNEXPECTED_ERROR
}

/**
 * Networking client for communicating with Antminer hardware using HTTP Digest Authentication.
 *
 * Antminer S19 uses RFC 2617 Digest Authentication on /cgi-bin/ endpoints.
 * This client utilizes okhttp-digest (io.github.rburgst:okhttp-digest) to handle the
 * standard 401 challenge-response handshake without hardcoding any nonce, cnonce, or hashes.
 */
class AntminerClient {

    companion object {
        private const val CONNECT_TIMEOUT_SECONDS = 3L
        private const val READ_TIMEOUT_SECONDS = 5L
        const val STATS_ENDPOINT_PATH = "/cgi-bin/stats.cgi"

        val STANDARD_ENDPOINTS = listOf(
            "/cgi-bin/get_system_info.cgi",
            "/cgi-bin/summary.cgi",
            "/cgi-bin/stats.cgi",
            "/cgi-bin/pools.cgi",
            "/cgi-bin/warning.cgi",
            "/cgi-bin/chart.cgi"
        )

        private val SHARED_CONNECTION_POOL = okhttp3.ConnectionPool(4, 30L, TimeUnit.SECONDS)
        private val SHARED_DISPATCHER = okhttp3.Dispatcher()

        // Bounded LRU cache sharing one ConnectionPool + Dispatcher so >32 miners
        // never thrash Digest auth or leak executor thread pools.
        private const val MAX_CACHED_CLIENTS = 64
        private val CLIENT_CACHE = object : LinkedHashMap<String, OkHttpClient>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OkHttpClient>?): Boolean {
                return size > MAX_CACHED_CLIENTS
            }
        }
        private val CACHE_LOCK = Any()

        private fun cacheKey(
            cleanIp: String,
            username: String,
            password: String,
            readTimeoutSeconds: Long
        ): String = "${cleanIp.length}:$cleanIp|${username.length}:$username|${password.length}:$password|$readTimeoutSeconds"

        internal fun invalidateClient(
            cleanIp: String,
            username: String,
            password: String,
            readTimeoutSeconds: Long = READ_TIMEOUT_SECONDS,
            expectedClient: OkHttpClient? = null
        ): Boolean = synchronized(CACHE_LOCK) {
            val key = cacheKey(cleanIp, username, password, readTimeoutSeconds)
            val current = CLIENT_CACHE[key] ?: return@synchronized false
            if (expectedClient != null && current !== expectedClient) return@synchronized false
            CLIENT_CACHE.remove(key) != null
        }
    }

    internal fun clientFor(
        cleanIp: String,
        username: String,
        password: String,
        readTimeoutSeconds: Long = READ_TIMEOUT_SECONDS
    ): OkHttpClient {
        val key = cacheKey(cleanIp, username, password, readTimeoutSeconds)
        synchronized(CACHE_LOCK) {
            CLIENT_CACHE[key]?.let { return it }
        }

        val authCache = ConcurrentHashMap<String, CachingAuthenticator>()
        val credentials = Credentials(username, password)
        val digestAuthenticator = DigestAuthenticator(credentials)
        val cachingDecorator = CachingAuthenticatorDecorator(digestAuthenticator, authCache)

        val client = OkHttpClient.Builder()
            .connectionPool(SHARED_CONNECTION_POOL)
            .dispatcher(SHARED_DISPATCHER)
            .authenticator(cachingDecorator)
            .addInterceptor(AuthenticationCacheInterceptor(authCache))
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(readTimeoutSeconds, TimeUnit.SECONDS)
            .writeTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        synchronized(CACHE_LOCK) {
            return CLIENT_CACHE.getOrPut(key) { client }
        }
    }

    /**
     * Tests the connection and authentication against the default stats.cgi endpoint.
     */
    suspend fun testConnection(
        rawIp: String,
        username: String,
        password: String
    ): ConnectionResult = fetchEndpoint(
        rawIp = rawIp,
        username = username,
        password = password,
        endpointPath = STATS_ENDPOINT_PATH
    )

    /**
     * Fetches a specific CGI endpoint from the Antminer using HTTP Digest Authentication.
     * Reuses the exact working OkHttpClient and DigestAuthenticator flow.
     *
     * @param rawIp The IP address or hostname of the Antminer.
     * @param username Digest auth username (typically "root").
     * @param password Digest auth password.
     * @param endpointPath The relative path (e.g. "/cgi-bin/summary.cgi").
     * @return [ConnectionResult] indicating success with payload or failure with descriptive message.
     */
    suspend fun fetchEndpoint(
        rawIp: String,
        username: String,
        password: String,
        endpointPath: String
    ): ConnectionResult = withContext(Dispatchers.IO) {
        val cleanIp = rawIp.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        
        if (cleanIp.isBlank() || !isValidHostOrIp(cleanIp)) {
            return@withContext ConnectionResult.Failure(
                errorType = ErrorType.INVALID_IP,
                message = "Invalid IP address: '$rawIp'. Please enter a valid IPv4 address (e.g. 192.168.1.2) or local hostname."
            )
        }

        val cleanPath = if (endpointPath.startsWith("/")) endpointPath else "/$endpointPath"
        val targetUrl = "http://$cleanIp$cleanPath"
        val startTime = System.currentTimeMillis()


        try {
            val client = clientFor(cleanIp, username, password)

            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "AntminerConnectionTest/1.0 (Android)")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                val duration = System.currentTimeMillis() - startTime
                val statusCode = response.code
                val responseBody = response.body?.string().orEmpty()

                when (statusCode) {
                    200 -> {
                        ConnectionResult.Success(
                            statusCode = statusCode,
                            responseBody = responseBody,
                            executionTimeMs = duration
                        )
                    }
                    401 -> {
                        // Final 401 (after the authenticator's retry):
                        // evict this credential set's client so the
                        // next attempt runs a clean digest challenge —
                        // the cached preemptive digest may simply be
                        // stale after a miner reboot (v0.1.2).
                        invalidateClient(cleanIp, username, password)
                        ConnectionResult.Failure(
                            errorType = ErrorType.AUTHENTICATION_FAILED,
                            statusCode = statusCode,
                            message = "Authentication failed (HTTP 401 Unauthorized). Please check your username and password.",
                            details = "The miner rejected the Digest credentials provided."
                        )
                    }
                    403 -> {
                        ConnectionResult.Failure(
                            errorType = ErrorType.HTTP_ERROR,
                            statusCode = statusCode,
                            message = "Access forbidden (HTTP 403).",
                            details = responseBody.take(300)
                        )
                    }
                    404 -> {
                        ConnectionResult.Failure(
                            errorType = ErrorType.HTTP_ERROR,
                            statusCode = statusCode,
                            message = "Endpoint not found (HTTP 404). Endpoint '$cleanPath' may not be supported by this firmware.",
                            details = responseBody.take(300)
                        )
                    }
                    else -> {
                        ConnectionResult.Failure(
                            errorType = ErrorType.HTTP_ERROR,
                            statusCode = statusCode,
                            message = "HTTP error code: $statusCode (${response.message.ifBlank { "Error" }}).",
                            details = responseBody.take(300)
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            // Never convert coroutine cancellation into a ConnectionResult:
            // callers cancel fetches on purpose (e.g. a miner switch).
            throw e
        } catch (e: SocketTimeoutException) {
            ConnectionResult.Failure(
                errorType = ErrorType.TIMEOUT,
                message = "Connection timed out. The miner at $cleanIp did not respond within ${CONNECT_TIMEOUT_SECONDS}s.",
                details = e.localizedMessage
            )
        } catch (e: ConnectException) {
            ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "Cannot reach miner at $cleanIp. Ensure your Android device is on the same local Wi-Fi / subnet and the miner is powered on.",
                details = e.localizedMessage
            )
        } catch (e: NoRouteToHostException) {
            ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "No route to host ($cleanIp). The device is unreachable on this network.",
                details = e.localizedMessage
            )
        } catch (e: UnknownHostException) {
            ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "Unknown host ($cleanIp). Check the IP address or DNS resolution.",
                details = e.localizedMessage
            )
        } catch (e: IOException) {
            ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "Network I/O error: ${e.message ?: "Failed to connect"}",
                details = e.localizedMessage
            )
        } catch (e: Exception) {
            ConnectionResult.Failure(
                errorType = ErrorType.UNEXPECTED_ERROR,
                message = "Unexpected error: ${e.message ?: e.javaClass.simpleName}",
                details = e.stackTraceToString().take(500)
            )
        }
    }

    /**
     * Sends an authenticated POST request with a JSON body to the Antminer.
     * Used for write/action endpoints such as /cgi-bin/create_log_backup.cgi.
     */
    suspend fun postJsonEndpoint(
        rawIp: String,
        username: String,
        password: String,
        endpointPath: String,
        jsonBody: String
    ): ConnectionResult = withContext(Dispatchers.IO) {
        val cleanIp = rawIp.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

        if (cleanIp.isBlank() || !isValidHostOrIp(cleanIp)) {
            return@withContext ConnectionResult.Failure(
                errorType = ErrorType.INVALID_IP,
                message = "Invalid IP address: '$rawIp'."
            )
        }

        val cleanPath = if (endpointPath.startsWith("/")) endpointPath else "/$endpointPath"
        val targetUrl = "http://$cleanIp$cleanPath"
        val startTime = System.currentTimeMillis()

        try {
            val client = clientFor(cleanIp, username, password)

            val mediaType = "application/json; charset=utf-8".toMediaType()
            val requestBody = jsonBody.toRequestBody(mediaType)

            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "AntminerConnectionTest/1.0 (Android)")
                .post(requestBody)
                .build()

            client.newCall(request).execute().use { response ->
                val duration = System.currentTimeMillis() - startTime
                val statusCode = response.code
                val responseBody = response.body?.string().orEmpty()

                when (statusCode) {
                    200 -> ConnectionResult.Success(statusCode, responseBody, duration)
                    401 -> {
                        // Same stale-digest eviction as fetchEndpoint.
                        invalidateClient(cleanIp, username, password)
                        ConnectionResult.Failure(
                            errorType = ErrorType.AUTHENTICATION_FAILED,
                            statusCode = statusCode,
                            message = "Authentication failed (HTTP 401 Unauthorized)."
                        )
                    }
                    else -> ConnectionResult.Failure(
                        errorType = ErrorType.HTTP_ERROR,
                        statusCode = statusCode,
                        message = "HTTP error $statusCode: $responseBody"
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleException(e, targetUrl, startTime)
        }
    }

    /**
     * Downloads a file/archive from the Antminer using Digest Authentication,
     * streaming directly to a local destination file.
     */
    suspend fun downloadFileEndpoint(
        rawIp: String,
        username: String,
        password: String,
        endpointPath: String,
        destinationFile: File,
        onProgress: (bytesRead: Long, totalBytes: Long) -> Unit = { _, _ -> }
    ): Result<File> = withContext(Dispatchers.IO) {
        val cleanIp = rawIp.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')

        if (cleanIp.isBlank() || !isValidHostOrIp(cleanIp)) {
            return@withContext Result.failure(IllegalArgumentException("Invalid IP address: '$rawIp'"))
        }

        val cleanPath = if (endpointPath.startsWith("/")) endpointPath else "/$endpointPath"
        val targetUrl = "http://$cleanIp$cleanPath"

        try {
            destinationFile.parentFile?.mkdirs()
            if (destinationFile.exists()) destinationFile.delete()

            // Large archive download: 120s read timeout variant of the cached client
            val client = clientFor(cleanIp, username, password, readTimeoutSeconds = 120)

            val request = Request.Builder()
                .url(targetUrl)
                .header("User-Agent", "AntminerConnectionTest/1.0 (Android)")
                .get()
                .build()

            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code == 401) {
                        invalidateClient(cleanIp, username, password, readTimeoutSeconds = 120, expectedClient = client)
                    }
                    return@withContext Result.failure(Exception("HTTP ${response.code}: Failed to download $cleanPath"))
                }

                val body = response.body ?: return@withContext Result.failure(Exception("Empty response body from $cleanPath"))
                val contentLength = body.contentLength()

                body.byteStream().use { inputStream ->
                    destinationFile.outputStream().use { outputStream ->
                        val buffer = ByteArray(8192)
                        var bytesReadTotal = 0L
                        var read: Int

                        while (inputStream.read(buffer).also { read = it } != -1) {
                            coroutineContext.ensureActive()
                            outputStream.write(buffer, 0, read)
                            bytesReadTotal += read
                            onProgress(bytesReadTotal, contentLength)
                        }
                    }
                }

                Result.success(destinationFile)
            }
        } catch (e: CancellationException) {
            if (destinationFile.exists()) destinationFile.delete()
            throw e
        } catch (e: Exception) {
            if (destinationFile.exists()) destinationFile.delete()
            Result.failure(e)
        }
    }

    private fun isValidHostOrIp(host: String): Boolean {
        val portSeparator = host.lastIndexOf(':')
        val hostPart = if (portSeparator > 0) host.substring(0, portSeparator) else host
        val portPart = if (portSeparator > 0) host.substring(portSeparator + 1) else null
        if (portPart != null) {
            val port = portPart.toIntOrNull() ?: return false
            if (port !in 1..65535) return false
        }
        val ipv4Pattern = Regex("^(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")
        val hostnamePattern = Regex("^[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*$")
        return ipv4Pattern.matches(hostPart) || hostnamePattern.matches(hostPart)
    }

    private fun handleException(e: Exception, targetUrl: String, startTime: Long): ConnectionResult {
        val cleanIp = targetUrl.removePrefix("http://").substringBefore('/')
        return when (e) {
            is SocketTimeoutException -> ConnectionResult.Failure(
                errorType = ErrorType.TIMEOUT,
                message = "Connection timed out connecting to $cleanIp.",
                details = e.localizedMessage
            )
            is ConnectException -> ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "Cannot reach miner at $cleanIp.",
                details = e.localizedMessage
            )
            is NoRouteToHostException -> ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "No route to host ($cleanIp).",
                details = e.localizedMessage
            )
            is UnknownHostException -> ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "Unknown host ($cleanIp).",
                details = e.localizedMessage
            )
            is IOException -> ConnectionResult.Failure(
                errorType = ErrorType.UNREACHABLE,
                message = "Network I/O error: ${e.message ?: "Failed to connect"}",
                details = e.localizedMessage
            )
            else -> ConnectionResult.Failure(
                errorType = ErrorType.UNEXPECTED_ERROR,
                message = "Unexpected error: ${e.message ?: e.javaClass.simpleName}",
                details = e.stackTraceToString().take(500)
            )
        }
    }
}
