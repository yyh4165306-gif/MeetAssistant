package com.yyh.aimeeting.cloudv2

import com.yyh.aimeeting.BuildConfig
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class CloudApiException(message: String) : IOException(message)

/** HTTP client for the cloud v2 device/console API. */
class CloudV2Api(
    private val identity: CloudDeviceIdentity,
    private val baseUrl: String = BuildConfig.CLOUD_BASE_URL.trimEnd('/'),
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    val audioHeaders: Map<String, String>
        get() = mapOf(
            HEADER_DEVICE_ID to identity.deviceId,
            HEADER_DEVICE_SECRET to identity.deviceSecret,
        )

    fun audioUrl(meetingId: String): String = "$baseUrl/api/v1/me/meetings/$meetingId/audio"

    private fun urlBuilder(path: String) = (baseUrl + path).toHttpUrl().newBuilder()

    private fun requestBuilder(url: String): Request.Builder = Request.Builder()
        .url(url)
        .header(HEADER_DEVICE_ID, identity.deviceId)
        .header(HEADER_DEVICE_SECRET, identity.deviceSecret)

    private suspend fun execute(request: Request): String = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val detail = runCatching {
                    V2Json.decodeFromString<Map<String, String>>(body)["detail"]
                }.getOrNull()
                throw CloudApiException(detail ?: "云端请求失败（HTTP ${response.code}）")
            }
            body
        }
    }

    suspend fun registerDevice(deviceName: String, deviceModel: String): V2DeviceAccount {
        val payload = V2Json.encodeToString(
            V2DeviceRegisterRequest(
                device_id = identity.deviceId,
                device_secret = identity.deviceSecret,
                device_name = deviceName,
                device_model = deviceModel,
            ),
        ).toRequestBody(jsonMediaType)
        val body = execute(
            Request.Builder()
                .url("$baseUrl/api/v1/auth/device")
                .post(payload)
                .build(),
        )
        val account = V2Json.decodeFromString<V2DeviceAccount>(body)
        if (account.verification_code.isNotBlank()) {
            identity.updateVerificationCode(account.verification_code)
        }
        return account
    }

    suspend fun profile(): V2ProfileResponse {
        val body = execute(requestBuilder("$baseUrl/api/v1/me/profile").get().build())
        return V2Json.decodeFromString<V2ProfileResponse>(body)
    }

    suspend fun listMeetings(): List<V2MeetingItem> {
        val body = execute(requestBuilder("$baseUrl/api/v1/me/meetings?limit=500").get().build())
        return V2Json.decodeFromString<V2MeetingsResponse>(body).meetings
    }

    suspend fun listPublicMeetings(): List<V2MeetingItem> {
        val body = execute(requestBuilder("$baseUrl/api/v1/public/meetings?limit=500").get().build())
        return V2Json.decodeFromString<V2MeetingsResponse>(body).meetings
    }

    suspend fun checkAppUpdate(): V2AppUpdateInfo {
        val body = execute(Request.Builder().url("$baseUrl/api/v1/public/app-update").get().build())
        return V2Json.decodeFromString<V2AppUpdateInfo>(body)
    }

    suspend fun getMeeting(meetingId: String): V2MeetingItem {
        val body = execute(requestBuilder("$baseUrl/api/v1/me/meetings/$meetingId").get().build())
        return V2Json.decodeFromString<V2MeetingItem>(body)
    }

    suspend fun search(query: String, cabinetId: String? = null, limit: Int = 50): V2SearchResponse {
        val builder = urlBuilder("/api/v1/me/search")
            .addQueryParameter("q", query)
            .addQueryParameter("limit", limit.toString())
        if (!cabinetId.isNullOrBlank()) builder.addQueryParameter("cabinet_id", cabinetId)
        val body = execute(requestBuilder(builder.build().toString()).get().build())
        return V2Json.decodeFromString<V2SearchResponse>(body)
    }

    suspend fun listCabinets(): List<V2Cabinet> {
        val body = execute(requestBuilder("$baseUrl/api/v1/me/cabinets").get().build())
        return V2Json.decodeFromString<V2CabinetsResponse>(body).cabinets
    }

    suspend fun createCabinet(name: String, description: String): V2Cabinet {
        val payload = V2Json.encodeToString(V2CabinetRequest(name, description)).toRequestBody(jsonMediaType)
        val body = execute(requestBuilder("$baseUrl/api/v1/me/cabinets").post(payload).build())
        return V2Json.decodeFromString<V2Cabinet>(body)
    }

    suspend fun updateCabinet(cabinetId: String, name: String, description: String): V2Cabinet {
        val payload = V2Json.encodeToString(V2CabinetRequest(name, description)).toRequestBody(jsonMediaType)
        val body = execute(requestBuilder("$baseUrl/api/v1/me/cabinets/$cabinetId").put(payload).build())
        return V2Json.decodeFromString<V2Cabinet>(body)
    }

    suspend fun deleteCabinet(cabinetId: String) {
        execute(requestBuilder("$baseUrl/api/v1/me/cabinets/$cabinetId").delete().build())
    }

    suspend fun assignCabinet(meetingId: String, cabinetId: String?): V2MeetingItem {
        val payload = V2Json.encodeToString(V2AssignCabinetRequest(cabinetId)).toRequestBody(jsonMediaType)
        val body = execute(requestBuilder("$baseUrl/api/v1/me/meetings/$meetingId/cabinet").put(payload).build())
        return V2Json.decodeFromString<V2MeetingItem>(body)
    }

    suspend fun autoFile(meetingId: String): V2AutoFileResponse {
        val body = execute(
            requestBuilder("$baseUrl/api/v1/me/meetings/$meetingId/auto-file")
                .post("{}".toRequestBody(jsonMediaType))
                .build(),
        )
        return V2Json.decodeFromString<V2AutoFileResponse>(body)
    }

    suspend fun shareMeeting(meetingId: String, isPublic: Boolean): V2MeetingItem {
        val builder = requestBuilder("$baseUrl/api/v1/me/meetings/$meetingId/share")
        val request = if (isPublic) builder.post("{}".toRequestBody(jsonMediaType)).build() else builder.delete().build()
        val body = execute(request)
        return V2Json.decodeFromString<V2MeetingItem>(body)
    }

    suspend fun generateOaTask(meetingId: String): V2OaTaskResponse {
        val body = execute(
            requestBuilder("$baseUrl/api/v1/me/meetings/$meetingId/oa-task")
                .post("{}".toRequestBody(jsonMediaType))
                .build(),
        )
        return V2Json.decodeFromString<V2OaTaskResponse>(body)
    }

    suspend fun deleteMeeting(meetingId: String) {
        execute(requestBuilder("$baseUrl/api/v1/me/meetings/$meetingId").delete().build())
    }

    companion object {
        const val HEADER_DEVICE_ID = "X-Device-Id"
        const val HEADER_DEVICE_SECRET = "X-Device-Secret"
    }
}
