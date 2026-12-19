package com.adulthub.tv.data.api

import com.adulthub.tv.BuildConfig
import com.adulthub.tv.diagnostics.AppLog
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import kotlinx.serialization.SerializationException
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import retrofit2.Converter
import retrofit2.Retrofit

private const val DIAGNOSTIC_TAG = "ApiJson"
private val JSON_OFFSET = Regex("""\boffset\s+(\d+)""")
private val JSON_PATH = Regex("""\bat path:?\s+(\$[A-Za-z0-9_.\[\]-]{1,160})""")

internal data class JsonResponseMetadata(
    val stage: String,
    val status: Int,
    val contentType: String
)

internal class DiagnosticResponseBody(
    private val delegate: ResponseBody,
    val metadata: JsonResponseMetadata
) : ResponseBody() {
    override fun contentType(): MediaType? = delegate.contentType()

    override fun contentLength(): Long = delegate.contentLength()

    override fun source(): BufferedSource = delegate.source()

    override fun close() = delegate.close()
}

internal class ApiJsonDiagnosticInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val metadata = JsonResponseMetadata(
            stage = safeEndpointTemplate(request.method, request.url.encodedPath),
            status = response.code,
            contentType = safeContentType(response.body.contentType())
        )
        return response.newBuilder()
            .body(DiagnosticResponseBody(response.body, metadata))
            .build()
    }
}

internal class JsonDiagnosticConverterFactory(
    private val delegateFactory: Converter.Factory
) : Converter.Factory() {
    override fun responseBodyConverter(
        type: Type,
        annotations: Array<out Annotation>,
        retrofit: Retrofit
    ): Converter<ResponseBody, *>? {
        val delegate = delegateFactory.responseBodyConverter(type, annotations, retrofit) ?: return null
        return object : Converter<ResponseBody, Any?> {
            override fun convert(value: ResponseBody): Any? = try {
                delegate.convert(value)
            } catch (error: SerializationException) {
                val metadata = (value as? DiagnosticResponseBody)?.metadata
                val safeMessage = formatJsonDecodeFailure(metadata, type, error)
                AppLog.w(DIAGNOSTIC_TAG, safeMessage)
                throw SerializationException(safeMessage, error)
            }
        }
    }
}

internal fun safeEndpointTemplate(method: String, path: String): String {
    val clean = path.substringBefore('?').trimEnd('/')
    val template = when {
        clean == "/api/v1/version" -> "/api/v1/version"
        clean in AUTH_PATHS -> clean
        clean == "/api/v1/catalog/videos" -> clean
        clean.startsWith("/api/v1/catalog/videos/") -> "/api/v1/catalog/videos/{id}"
        clean == "/api/v1/catalog/discover" -> clean
        clean == "/api/v1/catalog/channels" -> clean
        clean.startsWith("/api/v1/catalog/channels/") -> "/api/v1/catalog/channels/{id}"
        clean in CATALOG_FIXED_PATHS -> clean
        clean.startsWith("/api/v1/catalog/performers/") -> "/api/v1/catalog/performers/{id}"
        clean == "/api/v1/catalog/performers" -> clean
        clean == "/api/v1/playback/capabilities" -> clean
        clean.startsWith("/api/v1/playback/") -> "/api/v1/playback/{id}"
        clean == "/api/v1/usage/playback-quality" -> clean
        clean == "/api/v1/user/favorites" -> clean
        clean.startsWith("/api/v1/user/") -> "/api/v1/user/{id}"
        clean == "/api/v1/handoff/receive" -> clean
        clean.startsWith("/api/v1/handoff/receive/") -> "/api/v1/handoff/receive/{id}"
        else -> "/api/v1/{other}"
    }
    return "$method $template"
}

private val AUTH_PATHS = setOf(
    "/api/v1/auth/login",
    "/api/v1/auth/refresh",
    "/api/v1/auth/revoke",
    "/api/v1/auth/pair/init",
    "/api/v1/auth/pair/status"
)

private val CATALOG_FIXED_PATHS = setOf(
    "/api/v1/catalog/categories",
    "/api/v1/catalog/studios",
    "/api/v1/catalog/tags"
)

internal fun safeContentType(contentType: MediaType?): String = contentType?.let { "${it.type}/${it.subtype}" } ?: "unknown"

internal fun formatJsonDecodeFailure(
    metadata: JsonResponseMetadata?,
    expectedType: Type,
    error: SerializationException
): String {
    val message = error.message.orEmpty()
    val offset = JSON_OFFSET.find(message)?.groupValues?.get(1) ?: "unknown"
    val fieldPath = JSON_PATH.find(message)?.groupValues?.get(1) ?: "unknown"
    val stage = metadata?.stage ?: "response"
    val status = metadata?.status?.toString() ?: "unknown"
    val contentType = metadata?.contentType ?: "unknown"
    val expected = expectedType.diagnosticName()
    return "JSON decode failed [stage=$stage; status=$status; contentType=$contentType; " +
        "expected=$expected; error=${error.javaClass.simpleName}; offset=$offset; " +
        "fieldPath=$fieldPath; build=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})]"
}

private fun Type.diagnosticName(): String = when (this) {
    is Class<*> -> simpleName.ifBlank { "Object" }
    is ParameterizedType -> (rawType as? Class<*>)?.simpleName ?: "Object"
    else -> "Object"
}
