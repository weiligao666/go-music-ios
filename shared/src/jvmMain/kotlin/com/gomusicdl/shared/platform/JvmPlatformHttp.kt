package com.gomusicdl.shared.platform

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.internal.http.HttpMethod
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

actual object PlatformHttp {

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun clientFor(request: PlatformHttpRequest): OkHttpClient {
        if (request.followRedirects &&
            request.connectTimeoutMs == 15_000L &&
            request.readTimeoutMs == 30_000L
        ) {
            return baseClient
        }
        return baseClient.newBuilder()
            .followRedirects(request.followRedirects)
            .followSslRedirects(request.followRedirects)
            .connectTimeout(request.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(request.readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(request.readTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun toOkHttpRequest(request: PlatformHttpRequest): Request {
        val builder = Request.Builder().url(request.url)
        for ((k, v) in request.headers) {
            builder.header(k, v)
        }
        val method = request.method.uppercase()
        val mediaType = request.contentType?.toMediaTypeOrNull()
        val reqBody = when {
            request.body != null -> request.body.toRequestBody(mediaType)
            HttpMethod.requiresRequestBody(method) -> ByteArray(0).toRequestBody(mediaType)
            else -> null
        }
        builder.method(method, reqBody)
        return builder.build()
    }

    private fun convertResponse(resp: Response, maxBodyBytes: Int?): PlatformHttpResponse {
        val bytes = if (maxBodyBytes != null && maxBodyBytes >= 0) {
            val stream = resp.body?.byteStream()
            if (stream == null) {
                ByteArray(0)
            } else {
                val buf = ByteArray(maxBodyBytes)
                var read = 0
                while (read < maxBodyBytes) {
                    val n = stream.read(buf, read, maxBodyBytes - read)
                    if (n <= 0) break
                    read += n
                }
                buf.copyOf(read)
            }
        } else {
            resp.body?.bytes() ?: ByteArray(0)
        }
        return PlatformHttpResponse(
            code = resp.code,
            body = bytes,
            headers = resp.headers.toMultimap(),
            finalUrl = resp.request.url.toString(),
        )
    }

    actual fun execute(request: PlatformHttpRequest): PlatformHttpResponse {
        return try {
            clientFor(request).newCall(toOkHttpRequest(request)).execute().use { resp ->
                convertResponse(resp, request.maxBodyBytes)
            }
        } catch (e: Exception) {
            throw HttpIoException(e.message ?: "HTTP request failed: ${request.url}", e)
        }
    }

    actual suspend fun executeSuspend(request: PlatformHttpRequest): PlatformHttpResponse {
        val call = clientFor(request).newCall(toOkHttpRequest(request))
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(HttpIoException(e.message ?: "HTTP request failed", e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { convertResponse(it, request.maxBodyBytes) }
                    }
                    if (cont.isActive) {
                        result.fold(
                            onSuccess = { cont.resume(it) },
                            onFailure = { cont.resumeWithException(HttpIoException(it.message ?: "HTTP read failed", it)) },
                        )
                    }
                }
            })
        }
    }
}
