@file:OptIn(
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package com.gomusicdl.shared.platform

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSHTTPCookie
import platform.Foundation.NSHTTPCookieAcceptPolicy
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLRequest
import platform.Foundation.NSURLResponse
import platform.Foundation.NSURLSession
import platform.Foundation.NSURLSessionConfiguration
import platform.Foundation.NSURLSessionTask
import platform.Foundation.NSURLSessionTaskDelegateProtocol
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.dataWithBytes
import platform.Foundation.setHTTPBody
import platform.Foundation.setHTTPMethod
import platform.Foundation.setHTTPShouldHandleCookies
import platform.Foundation.setValue
import platform.darwin.DISPATCH_TIME_FOREVER
import platform.darwin.NSObject
import platform.darwin.dispatch_semaphore_create
import platform.darwin.dispatch_semaphore_signal
import platform.darwin.dispatch_semaphore_wait
import platform.posix.memcpy
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private class NoRedirectSessionDelegate : NSObject(), NSURLSessionTaskDelegateProtocol {
    override fun URLSession(
        session: NSURLSession,
        task: NSURLSessionTask,
        willPerformHTTPRedirection: NSHTTPURLResponse,
        newRequest: NSURLRequest,
        completionHandler: (NSURLRequest?) -> Unit,
    ) {
        completionHandler(null)
    }
}

actual object PlatformHttp {

    private fun newBaseConfig(): NSURLSessionConfiguration =
        NSURLSessionConfiguration.ephemeralSessionConfiguration().apply {
            HTTPCookieAcceptPolicy = NSHTTPCookieAcceptPolicy.NSHTTPCookieAcceptPolicyNever
            HTTPCookieStorage = null
            HTTPShouldSetCookies = false
        }

    private val defaultSession: NSURLSession by lazy {
        NSURLSession.sessionWithConfiguration(newBaseConfig())
    }

    private val noRedirectDelegate = NoRedirectSessionDelegate()

    private val noRedirectSession: NSURLSession by lazy {
        NSURLSession.sessionWithConfiguration(
            configuration = newBaseConfig(),
            delegate = noRedirectDelegate,
            delegateQueue = null,
        )
    }

    private fun buildUrlRequest(request: PlatformHttpRequest): NSMutableURLRequest {
        val nsUrl = NSURL.URLWithString(request.url)
            ?: throw HttpIoException("Invalid URL: ${request.url}")
        val req = NSMutableURLRequest.requestWithURL(nsUrl)
        req.setHTTPMethod(request.method.uppercase())
        req.setHTTPShouldHandleCookies(false)
        val timeoutSec = maxOf(request.connectTimeoutMs, request.readTimeoutMs).coerceAtLeast(1_000L) / 1000.0
        // NSMutableURLRequest.timeoutInterval is exposed as a read-only `val` by the K/N binding
        // (the readwrite override lives on NSMutableURLRequest but the base property wins), so set it
        // through KVC with an NSNumber, which is the documented way to feed a scalar property.
        req.setValue(NSNumber(double = timeoutSec), forKey = "timeoutInterval")

        var hasContentType = false
        for ((k, v) in request.headers) {
            if (k.equals("Content-Type", ignoreCase = true)) hasContentType = true
            req.setValue(v, forHTTPHeaderField = k)
        }
        if (!hasContentType && !request.contentType.isNullOrBlank()) {
            req.setValue(request.contentType, forHTTPHeaderField = "Content-Type")
        }
        if (request.body != null) {
            req.setHTTPBody(request.body.toNSData())
        }
        return req
    }

    private fun convertResponse(
        requestUrl: String,
        data: NSData?,
        response: NSURLResponse?,
        maxBodyBytes: Int?,
    ): PlatformHttpResponse {
        val httpResp = response as? NSHTTPURLResponse
            ?: throw HttpIoException("Non-HTTP response for $requestUrl")
        val rawBytes = data?.toByteArray() ?: ByteArray(0)
        val finalBytes = if (maxBodyBytes != null && maxBodyBytes >= 0 && rawBytes.size > maxBodyBytes) {
            rawBytes.copyOf(maxBodyBytes)
        } else {
            rawBytes
        }

        val headerMap = LinkedHashMap<String, MutableList<String>>()
        val allFields = httpResp.allHeaderFields
        for ((rawKey, rawVal) in allFields) {
            val k = rawKey?.toString() ?: continue
            val v = rawVal?.toString() ?: continue
            headerMap.getOrPut(k) { mutableListOf() }.add(v)
        }

        // Unfold combined Set-Cookie headers via Foundation's RFC-aware NSHTTPCookie parser
        val respUrl = httpResp.URL ?: NSURL.URLWithString(requestUrl)
        if (respUrl != null) {
            @Suppress("UNCHECKED_CAST")
            val typedFields = allFields as? Map<Any?, *>
            if (typedFields != null) {
                val parsedCookies = NSHTTPCookie.cookiesWithResponseHeaderFields(typedFields, forURL = respUrl)
                if (parsedCookies.isNotEmpty()) {
                    val cookieHeaders = mutableListOf<String>()
                    for (item in parsedCookies) {
                        val c = item as? NSHTTPCookie ?: continue
                        cookieHeaders.add("${c.name}=${c.value}")
                    }
                    if (cookieHeaders.isNotEmpty()) {
                        val existingKey = headerMap.keys.firstOrNull { it.equals("Set-Cookie", ignoreCase = true) }
                            ?: "Set-Cookie"
                        headerMap[existingKey] = cookieHeaders
                    }
                }
            }
        }

        return PlatformHttpResponse(
            code = httpResp.statusCode.toInt(),
            body = finalBytes,
            headers = headerMap,
        )
    }

    actual fun execute(request: PlatformHttpRequest): PlatformHttpResponse {
        val nsReq = buildUrlRequest(request)
        val session = if (request.followRedirects) defaultSession else noRedirectSession
        val sem = dispatch_semaphore_create(0)
        var outResp: PlatformHttpResponse? = null
        var outErr: Throwable? = null

        val task = session.dataTaskWithRequest(nsReq) { data: NSData?, response: NSURLResponse?, error: NSError? ->
            if (error != null) {
                outErr = HttpIoException(error.localizedDescription)
            } else {
                runCatching {
                    convertResponse(request.url, data, response, request.maxBodyBytes)
                }.fold(
                    onSuccess = { outResp = it },
                    onFailure = { outErr = if (it is HttpIoException) it else HttpIoException(it.message ?: "HTTP error", it) },
                )
            }
            dispatch_semaphore_signal(sem)
        }
        task.resume()
        dispatch_semaphore_wait(sem, DISPATCH_TIME_FOREVER)

        outErr?.let { throw it }
        return outResp ?: throw HttpIoException("Empty HTTP completion for ${request.url}")
    }

    actual suspend fun executeSuspend(request: PlatformHttpRequest): PlatformHttpResponse {
        val nsReq = buildUrlRequest(request)
        val session = if (request.followRedirects) defaultSession else noRedirectSession
        return suspendCancellableCoroutine { cont ->
            val task = session.dataTaskWithRequest(nsReq) { data: NSData?, response: NSURLResponse?, error: NSError? ->
                if (!cont.isActive) return@dataTaskWithRequest
                if (error != null) {
                    cont.resumeWithException(HttpIoException(error.localizedDescription))
                } else {
                    runCatching {
                        convertResponse(request.url, data, response, request.maxBodyBytes)
                    }.fold(
                        onSuccess = { cont.resume(it) },
                        onFailure = {
                            cont.resumeWithException(
                                if (it is HttpIoException) it else HttpIoException(it.message ?: "HTTP error", it)
                            )
                        },
                    )
                }
            }
            cont.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }
}

private fun ByteArray.toNSData(): NSData {
    if (isEmpty()) return NSData()
    return usePinned { pinned ->
        NSData.dataWithBytes(pinned.addressOf(0), size.toULong())
    }
}

private fun NSData.toByteArray(): ByteArray {
    val len = length.toInt()
    if (len <= 0) return ByteArray(0)
    val bytesPtr = bytes ?: return ByteArray(0)
    val out = ByteArray(len)
    out.usePinned { pinned ->
        memcpy(pinned.addressOf(0), bytesPtr, len.toULong())
    }
    return out
}
