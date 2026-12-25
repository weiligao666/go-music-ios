package com.gomusicdl.shared.platform

data class PlatformHttpRequest(
    val url: String,
    val method: String = "GET",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray? = null,
    val contentType: String? = null,
    val followRedirects: Boolean = true,
    val connectTimeoutMs: Long = 15_000L,
    val readTimeoutMs: Long = 30_000L,
    val maxBodyBytes: Int? = null,
)

class PlatformHttpResponse(
    val code: Int,
    val body: ByteArray,
    val headers: Map<String, List<String>>,
    val finalUrl: String = "",
) {
    val isSuccessful: Boolean get() = code in 200..299

    fun bodyString(): String = body.decodeToString()

    fun header(name: String): String? = headers(name).firstOrNull()

    fun headers(name: String): List<String> {
        for ((k, v) in headers) {
            if (k.equals(name, ignoreCase = true)) return v
        }
        return emptyList()
    }
}

class HttpIoException(message: String, cause: Throwable? = null) : Exception(message, cause)

expect object PlatformHttp {
    fun execute(request: PlatformHttpRequest): PlatformHttpResponse
    suspend fun executeSuspend(request: PlatformHttpRequest): PlatformHttpResponse
}
