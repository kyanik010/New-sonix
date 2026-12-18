package com.liquidtv.app.data.security

import android.util.Log
import android.util.MalformedJsonException
import com.liquidtv.app.data.remote.AddonHttpStatusException
import com.liquidtv.app.data.remote.XtreamAuthException
import com.liquidtv.app.data.remote.XtreamAuthFailureReason
import com.liquidtv.app.data.remote.XtreamHttpException
import com.liquidtv.app.data.remote.XtreamNetworkException
import com.liquidtv.app.data.remote.XtreamNetworkFailureKind
import com.liquidtv.app.data.remote.XtreamParseException
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

enum class SafeErrorCategory(
    val code: String,
    val defaultMessage: String,
) {
    NET_DNS("ERR_NET_DNS", SafeErrorHandler.MSG_CONNECTION_FAILED),
    NET_TIMEOUT("ERR_NET_TIMEOUT", SafeErrorHandler.MSG_TIMEOUT),
    NET_TLS("ERR_NET_TLS", SafeErrorHandler.MSG_CONNECTION_FAILED),
    NET_CONNECT("ERR_NET_CONNECT", SafeErrorHandler.MSG_CONNECTION_FAILED),
    HTTP_UNAVAILABLE("ERR_HTTP_UNAVAILABLE", SafeErrorHandler.MSG_SERVER_UNAVAILABLE),
    HTTP_AUTH("ERR_HTTP_AUTH", SafeErrorHandler.MSG_INVALID_CREDENTIALS),
    HTTP_CLIENT("ERR_HTTP_CLIENT", SafeErrorHandler.MSG_CONNECTION_FAILED),
    AUTH_INVALID("ERR_AUTH_INVALID", SafeErrorHandler.MSG_INVALID_CREDENTIALS),
    AUTH_EXPIRED("ERR_AUTH_EXPIRED", SafeErrorHandler.MSG_SUBSCRIPTION_EXPIRED),
    AUTH_SUSPENDED("ERR_AUTH_SUSPENDED", SafeErrorHandler.MSG_ACCOUNT_SUSPENDED),
    DEVICE_BLOCKED("ERR_DEVICE_BLOCKED", SafeErrorHandler.MSG_DEVICE_BLOCKED),
    DEVICE_EXPIRED("ERR_DEVICE_EXPIRED", SafeErrorHandler.MSG_DEVICE_EXPIRED),
    DEVICE_UNVERIFIED("ERR_DEVICE_AUTH", SafeErrorHandler.MSG_DEVICE_UNVERIFIED),
    SERVER_UNAVAILABLE("ERR_SERVER_UNAVAILABLE", SafeErrorHandler.MSG_SERVER_UNAVAILABLE),
    PARSE_INVALID("ERR_PARSE_INVALID", SafeErrorHandler.MSG_INVALID_RESPONSE),
    VALIDATION("ERR_VALIDATION", SafeErrorHandler.MSG_UNKNOWN),
    UNKNOWN("ERR_UNKNOWN", SafeErrorHandler.MSG_UNKNOWN),
}

data class SafeErrorResolution(
    val category: SafeErrorCategory,
    val errorCode: String,
    val userMessage: String,
    val httpCode: Int? = null,
    val rootCauseType: String = "Unknown",
)

class SafeUserException(
    val category: SafeErrorCategory,
    val errorCode: String,
    val safeMessage: String,
    val httpCode: Int? = null,
    val rootCauseType: String = "SafeUserException",
) : Exception(safeMessage)

/**
 * Centralized error sanitization and safe diagnostics mapper.
 *
 * Security invariants:
 * - Raw network/HTTP/runtime exception messages never reach user-facing UI state.
 * - Hostnames, IP addresses, ports, URLs, internal paths, OkHttp/Java class names, and stack traces
 *   are rejected by defense-in-depth validation and replaced with clear Arabic messages.
 * - Internal diagnostics emit structured error codes/categories and exception class names only,
 *   never credentials, URLs, hosts, IPs, ports, or raw exception messages.
 */
object SafeErrorHandler {

    const val MSG_CONNECTION_FAILED = "تعذر الاتصال بالسيرفر، يرجى المحاولة لاحقًا"
    const val MSG_INVALID_CREDENTIALS = "بيانات تسجيل الدخول غير صحيحة"
    const val MSG_SERVER_UNAVAILABLE = "السيرفر غير متاح حاليًا"
    const val MSG_TIMEOUT = "انتهت مهلة الاتصال، حاول مرة أخرى"
    const val MSG_UNKNOWN = "حدث خطأ أثناء تنفيذ الطلب، حاول مرة أخرى"
    const val MSG_SUBSCRIPTION_EXPIRED = "انتهت صلاحية الاشتراك"
    const val MSG_ACCOUNT_SUSPENDED = "تم إيقاف الحساب أو تعطيله لدى مزود الخدمة"
    const val MSG_INVALID_RESPONSE = "تعذر قراءة استجابة السيرفر، تأكد من صحة البيانات وحاول مرة أخرى"
    const val MSG_INVALID_INPUT_URL = "الرابط المدخل غير صالح، يرجى التحقق والمحاولة مرة أخرى"
    const val MSG_DEVICE_BLOCKED = "تم إيقاف هذا الجهاز حالياً"
    const val MSG_DEVICE_EXPIRED = "انتهت صلاحية اشتراك هذا الجهاز"
    const val MSG_DEVICE_UNVERIFIED = "تعذّر التحقق من رمز أمان الجهاز. يُرجى إعادة المحاولة."
    const val MSG_UPDATE_VERIFY_FAILED = "تعذّر التحقق من سلامة ملف التحديث"

    private const val MAX_CAUSE_DEPTH = 16

    private val ARABIC_CHAR_REGEX = Regex("[\\u0600-\\u06FF]")
    private val URL_WITH_TARGET_REGEX = Regex(
        "(?:https?|ftp|rtsp|rtmp|udp|tcp)://[^\\s\\u0600-\\u06FF]+|\\bwww\\.[^\\s]+",
        RegexOption.IGNORE_CASE,
    )
    private val IPV4_REGEX = Regex(
        "\\b(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}\\b",
    )
    private val IPV6_REGEX = Regex(
        "\\[[0-9a-fA-F:]{2,}]|(?:[0-9a-fA-F]{1,4}:){2,}[0-9a-fA-F:]*",
    )
    private val PORT_TOKEN_REGEX = Regex(
        "[a-zA-Z0-9\\].]:\\d{1,5}\\b|:\\d{2,5}(?:/|\\s|$)|\\bport\\s*[:=]?\\s*\\d{1,5}\\b",
        RegexOption.IGNORE_CASE,
    )
    private val DOMAIN_OR_HOST_REGEX = Regex(
        "\\b[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(?:\\.[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*\\." +
            "(?:com|net|org|live|tv|io|xyz|me|pro|club|top|info|biz|cc|vip|app|dev|cloud|host|site|online|tech|stream|iptv|cdn|co|gg|pw|to|st|uk|de|fr|nl|us|ru|sa|ae|eg|local|internal|invalid|test|arpa|php|json|m3u8?|ts|mp4|mkv)\\b" +
            "|\\blocalhost\\b",
        RegexOption.IGNORE_CASE,
    )
    private val INTERNAL_PATH_REGEX = Regex(
        "/(?:player_api|xmltv|get)\\.php|/functions/v1|[?&](?:username|password|token|apikey|secret)=",
        RegexOption.IGNORE_CASE,
    )
    private val TECHNICAL_LEAK_REGEX = Regex(
        "failed to connect|unable to resolve|no address associated|connection refused|connection reset|" +
            "timed out|timeout|sockettimeout|unknownhost|connectexception|sslexception|ioexception|" +
            "runtimeexception|illegalstateexception|illegalargumentexception|nullpointerexception|" +
            "securityexception|jsonexception|malformedjson|okhttp|retrofit|trust anchor|cleartext|" +
            "unexpected end of stream|broken pipe|socket closed|caused by:|\\bat\\s+[a-z0-9_.]+\\(|" +
            "java\\.|javax\\.|okhttp3\\.|android\\.|com\\.liquidtv\\.|stack\\s*trace",
        RegexOption.IGNORE_CASE,
    )

    fun resolve(
        throwable: Throwable?,
        fallback: String = MSG_UNKNOWN,
    ): SafeErrorResolution {
        val safeFallback = sanitizeUserMessage(fallback, MSG_UNKNOWN)
        if (throwable == null) {
            return SafeErrorResolution(
                category = SafeErrorCategory.UNKNOWN,
                errorCode = SafeErrorCategory.UNKNOWN.code,
                userMessage = safeFallback,
                rootCauseType = "None",
            )
        }

        val chain = collectCauseChain(throwable)
        for (item in chain) {
            if (item is CancellationException) throw item
        }
        val rootCauseType = (chain.lastOrNull() ?: throwable)::class.java.simpleName.ifBlank { "Exception" }

        chain.firstNotNullOfOrNull { it as? SafeUserException }?.let { safeEx ->
            return SafeErrorResolution(
                category = safeEx.category,
                errorCode = safeEx.errorCode,
                userMessage = sanitizeUserMessage(safeEx.safeMessage, safeFallback),
                httpCode = safeEx.httpCode,
                rootCauseType = safeEx.rootCauseType.ifBlank { rootCauseType },
            )
        }

        chain.firstNotNullOfOrNull { it as? XtreamAuthException }?.let { authEx ->
            val category = when (authEx.reason) {
                XtreamAuthFailureReason.INVALID_CREDENTIALS -> SafeErrorCategory.AUTH_INVALID
                XtreamAuthFailureReason.EXPIRED -> SafeErrorCategory.AUTH_EXPIRED
                XtreamAuthFailureReason.SUSPENDED -> SafeErrorCategory.AUTH_SUSPENDED
            }
            return SafeErrorResolution(
                category = category,
                errorCode = category.code,
                userMessage = category.defaultMessage,
                rootCauseType = rootCauseType,
            )
        }

        chain.firstNotNullOfOrNull { it as? XtreamHttpException }?.let { httpEx ->
            val category = when (httpEx.code) {
                401, 403 -> SafeErrorCategory.HTTP_AUTH
                429, in 500..599 -> SafeErrorCategory.HTTP_UNAVAILABLE
                else -> SafeErrorCategory.HTTP_CLIENT
            }
            return SafeErrorResolution(
                category = category,
                errorCode = "ERR_HTTP_${httpEx.code}",
                userMessage = category.defaultMessage,
                httpCode = httpEx.code,
                rootCauseType = rootCauseType,
            )
        }

        chain.firstNotNullOfOrNull { it as? AddonHttpStatusException }?.let { addonHttp ->
            val code = addonHttp.statusCode
            val (category, msg) = when (code) {
                429, in 500..599 -> SafeErrorCategory.HTTP_UNAVAILABLE to MSG_SERVER_UNAVAILABLE
                401, 403 -> SafeErrorCategory.HTTP_CLIENT to "تعذر الوصول إلى الخدمة المطلوبة حالياً"
                404, 410 -> SafeErrorCategory.HTTP_CLIENT to "الخدمة أو الإضافة غير متوفرة حالياً"
                else -> SafeErrorCategory.HTTP_CLIENT to MSG_CONNECTION_FAILED
            }
            return SafeErrorResolution(
                category = category,
                errorCode = "ERR_ADDON_HTTP_$code",
                userMessage = msg,
                httpCode = code,
                rootCauseType = rootCauseType,
            )
        }

        chain.firstNotNullOfOrNull { it as? XtreamNetworkException }?.let { netEx ->
            val category = when (netEx.kind) {
                XtreamNetworkFailureKind.DNS -> SafeErrorCategory.NET_DNS
                XtreamNetworkFailureKind.TIMEOUT -> SafeErrorCategory.NET_TIMEOUT
                XtreamNetworkFailureKind.TLS -> SafeErrorCategory.NET_TLS
                XtreamNetworkFailureKind.CONNECT -> SafeErrorCategory.NET_CONNECT
            }
            return SafeErrorResolution(
                category = category,
                errorCode = category.code,
                userMessage = category.defaultMessage,
                rootCauseType = netEx.rootCauseType.ifBlank { rootCauseType },
            )
        }

        if (chain.any { it is XtreamParseException }) {
            return SafeErrorResolution(
                category = SafeErrorCategory.PARSE_INVALID,
                errorCode = SafeErrorCategory.PARSE_INVALID.code,
                userMessage = MSG_INVALID_RESPONSE,
                rootCauseType = rootCauseType,
            )
        }

        if (chain.any { it is UnknownHostException }) {
            return SafeErrorResolution(
                category = SafeErrorCategory.NET_DNS,
                errorCode = SafeErrorCategory.NET_DNS.code,
                userMessage = MSG_CONNECTION_FAILED,
                rootCauseType = rootCauseType,
            )
        }

        if (chain.any { it is SocketTimeoutException } ||
            chain.any { it is InterruptedIOException && isTimeoutHint(it.message) }
        ) {
            return SafeErrorResolution(
                category = SafeErrorCategory.NET_TIMEOUT,
                errorCode = SafeErrorCategory.NET_TIMEOUT.code,
                userMessage = MSG_TIMEOUT,
                rootCauseType = rootCauseType,
            )
        }

        if (chain.any { it is SSLException }) {
            return SafeErrorResolution(
                category = SafeErrorCategory.NET_TLS,
                errorCode = SafeErrorCategory.NET_TLS.code,
                userMessage = MSG_CONNECTION_FAILED,
                rootCauseType = rootCauseType,
            )
        }

        if (chain.any {
                it is ConnectException ||
                    it is NoRouteToHostException ||
                    it is PortUnreachableException ||
                    it is SocketException ||
                    it is ProtocolException ||
                    it is EOFException
            }
        ) {
            return SafeErrorResolution(
                category = SafeErrorCategory.NET_CONNECT,
                errorCode = SafeErrorCategory.NET_CONNECT.code,
                userMessage = MSG_CONNECTION_FAILED,
                rootCauseType = rootCauseType,
            )
        }

        if (chain.any { it is IOException }) {
            val ioHint = chain.firstOrNull { it is IOException }?.message
            val category = if (isTimeoutHint(ioHint)) {
                SafeErrorCategory.NET_TIMEOUT
            } else {
                SafeErrorCategory.NET_CONNECT
            }
            return SafeErrorResolution(
                category = category,
                errorCode = category.code,
                userMessage = category.defaultMessage,
                rootCauseType = rootCauseType,
            )
        }

        if (chain.any { it is MalformedURLException }) {
            return SafeErrorResolution(
                category = SafeErrorCategory.VALIDATION,
                errorCode = "ERR_INVALID_URL",
                userMessage = MSG_INVALID_INPUT_URL,
                rootCauseType = rootCauseType,
            )
        }

        if (chain.any { it is JSONException || it is MalformedJsonException }) {
            return SafeErrorResolution(
                category = SafeErrorCategory.PARSE_INVALID,
                errorCode = SafeErrorCategory.PARSE_INVALID.code,
                userMessage = MSG_INVALID_RESPONSE,
                rootCauseType = rootCauseType,
            )
        }

        chain.firstNotNullOfOrNull { it as? SecurityException }?.let { secEx ->
            val raw = secEx.message.orEmpty()
            val (category, msg) = when {
                raw.contains("expired", ignoreCase = true) ->
                    SafeErrorCategory.AUTH_EXPIRED to MSG_SUBSCRIPTION_EXPIRED
                raw.contains("banned", ignoreCase = true) ||
                    raw.contains("disabled", ignoreCase = true) ||
                    raw.contains("suspended", ignoreCase = true) ||
                    raw.contains("This account is", ignoreCase = true) ->
                    SafeErrorCategory.AUTH_SUSPENDED to MSG_ACCOUNT_SUSPENDED
                raw.contains("Authentication rejected", ignoreCase = true) ||
                    raw.contains("Invalid username or password", ignoreCase = true) ||
                    raw.contains("credentials", ignoreCase = true) ->
                    SafeErrorCategory.AUTH_INVALID to MSG_INVALID_CREDENTIALS
                raw.contains("checksum", ignoreCase = true) ||
                    raw.contains("certificate", ignoreCase = true) ||
                    raw.contains("signature", ignoreCase = true) ||
                    raw.contains("APK", ignoreCase = true) ->
                    SafeErrorCategory.VALIDATION to MSG_UPDATE_VERIFY_FAILED
                isSafeUserMessage(raw) ->
                    SafeErrorCategory.AUTH_INVALID to raw.trim()
                else ->
                    SafeErrorCategory.UNKNOWN to safeFallback
            }
            return SafeErrorResolution(
                category = category,
                errorCode = category.code,
                userMessage = msg,
                rootCauseType = rootCauseType,
            )
        }

        val safeDirectMessage = chain
            .mapNotNull { it.message?.trim() }
            .firstOrNull { isSafeUserMessage(it) }

        return if (safeDirectMessage != null) {
            SafeErrorResolution(
                category = SafeErrorCategory.VALIDATION,
                errorCode = SafeErrorCategory.VALIDATION.code,
                userMessage = safeDirectMessage,
                rootCauseType = rootCauseType,
            )
        } else {
            SafeErrorResolution(
                category = SafeErrorCategory.UNKNOWN,
                errorCode = SafeErrorCategory.UNKNOWN.code,
                userMessage = safeFallback,
                rootCauseType = rootCauseType,
            )
        }
    }

    fun toSafeMessage(
        throwable: Throwable?,
        fallback: String = MSG_UNKNOWN,
    ): String = resolve(throwable, fallback).userMessage

    fun toSafeException(
        throwable: Throwable,
        fallback: String = MSG_UNKNOWN,
    ): SafeUserException {
        if (throwable is CancellationException) throw throwable
        if (throwable is SafeUserException) return throwable
        val resolved = resolve(throwable, fallback)
        return SafeUserException(
            category = resolved.category,
            errorCode = resolved.errorCode,
            safeMessage = resolved.userMessage,
            httpCode = resolved.httpCode,
            rootCauseType = resolved.rootCauseType,
        )
    }

    fun sanitizeUserMessage(
        message: String?,
        fallback: String = MSG_UNKNOWN,
    ): String {
        val trimmed = message?.trim()
        if (trimmed != null && isSafeUserMessage(trimmed)) {
            return trimmed
        }
        val trimmedFallback = fallback.trim()
        return if (trimmedFallback.isNotEmpty() && isSafeUserMessage(trimmedFallback)) {
            trimmedFallback
        } else {
            MSG_UNKNOWN
        }
    }

    fun isSafeUserMessage(message: String?): Boolean {
        val trimmed = message?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (!ARABIC_CHAR_REGEX.containsMatchIn(trimmed)) return false
        if (URL_WITH_TARGET_REGEX.containsMatchIn(trimmed)) return false
        if (IPV4_REGEX.containsMatchIn(trimmed)) return false
        if (IPV6_REGEX.containsMatchIn(trimmed)) return false
        if (PORT_TOKEN_REGEX.containsMatchIn(trimmed)) return false
        if (DOMAIN_OR_HOST_REGEX.containsMatchIn(trimmed)) return false
        if (INTERNAL_PATH_REGEX.containsMatchIn(trimmed)) return false
        if (TECHNICAL_LEAK_REGEX.containsMatchIn(trimmed)) return false
        return true
    }

    fun formatDiagnostic(
        operation: String,
        throwable: Throwable?,
        httpCodeOverride: Int? = null,
    ): String {
        val res = resolve(throwable)
        val effectiveHttp = httpCodeOverride ?: res.httpCode
        return buildString {
            append("op=").append(operation)
            append(" code=").append(res.errorCode)
            append(" category=").append(res.category.name)
            if (effectiveHttp != null) {
                append(" http=").append(effectiveHttp)
            }
            append(" cause=").append(res.rootCauseType)
        }
    }

    fun logDiagnostic(
        tag: String,
        operation: String,
        throwable: Throwable?,
        httpCodeOverride: Int? = null,
    ) {
        if (throwable is CancellationException) return
        val summary = formatDiagnostic(
            operation = operation,
            throwable = throwable,
            httpCodeOverride = httpCodeOverride,
        )
        runCatching { Log.w(tag, summary) }
    }

    private fun isTimeoutHint(message: String?): Boolean {
        if (message.isNullOrBlank()) return false
        return message.contains("timeout", ignoreCase = true) ||
            message.contains("timed out", ignoreCase = true)
    }

    private fun collectCauseChain(throwable: Throwable): List<Throwable> {
        val list = ArrayList<Throwable>(4)
        var current: Throwable? = throwable
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            list.add(current)
            val next = current.cause
            if (next === current) break
            current = next
            depth++
        }
        return list
    }
}
