package com.liquidtv.app.data.sonix

import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Singleton

sealed interface SonixApiResult<out T> {
    data class Success<T>(val data: T) : SonixApiResult<T>
    data class Unauthorized(val errorCode: String) : SonixApiResult<Nothing>
    data class Forbidden(val errorCode: String) : SonixApiResult<Nothing>
    data class Failure(val message: String, val httpCode: Int = 0) : SonixApiResult<Nothing>
}

interface SonixControlApi {
    suspend fun callAction(
        action: String,
        payload: JsonObject,
        deviceToken: String?,
    ): SonixApiResult<JsonObject>
}

/**
 * Offline stub bound in the standalone Trial edition so no control-panel
 * requests can ever be transmitted.
 */
@Singleton
class OfflineTrialSonixControlApi @Inject constructor() : SonixControlApi {
    override suspend fun callAction(
        action: String,
        payload: JsonObject,
        deviceToken: String?,
    ): SonixApiResult<JsonObject> = SonixApiResult.Failure("panel_disabled_in_trial")
}

/**
 * Inert replacement retaining signature compatibility while ensuring zero
 * HTTP requests or panel endpoints exist in the Trial binary.
 */
@Singleton
class HttpSonixControlApi(
    @Suppress("UNUSED_PARAMETER") private val okHttpClient: OkHttpClient,
    @Suppress("UNUSED_PARAMETER") private val baseUrl: String = "",
    @Suppress("UNUSED_PARAMETER") private val anonKey: String = "",
) : SonixControlApi {

    @Inject
    constructor(okHttpClient: OkHttpClient) : this(
        okHttpClient = okHttpClient,
        baseUrl = "",
        anonKey = "",
    )

    override suspend fun callAction(
        action: String,
        payload: JsonObject,
        deviceToken: String?,
    ): SonixApiResult<JsonObject> = SonixApiResult.Failure("panel_disabled_in_trial")
}
