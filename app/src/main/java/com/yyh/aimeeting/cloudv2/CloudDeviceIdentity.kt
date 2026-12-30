package com.yyh.aimeeting.cloudv2

import android.content.Context
import android.provider.Settings
import java.util.UUID

/**
 * Stable device identity used as the cloud account key.
 *
 * [deviceId] prefers Android's per-app ANDROID_ID; [deviceSecret] is a random secret persisted
 * locally. The server maps this pair to an account and a human-readable verification code.
 */
class CloudDeviceIdentity(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, null) ?: resolveAndStoreDeviceId()

    val deviceSecret: String
        get() = prefs.getString(KEY_DEVICE_SECRET, null) ?: generateAndStoreSecret()

    var verificationCode: String
        get() = prefs.getString(KEY_VERIFICATION_CODE, "").orEmpty()
        set(value) {
            prefs.edit().putString(KEY_VERIFICATION_CODE, value).apply()
        }

    fun updateVerificationCode(code: String) {
        verificationCode = code
    }

    fun clearVerificationCode() {
        prefs.edit().remove(KEY_VERIFICATION_CODE).apply()
    }

    private fun resolveAndStoreDeviceId(): String {
        val androidId = runCatching {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull()
        val resolved = androidId?.takeIf { it.length >= 4 } ?: UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, resolved).apply()
        return resolved
    }

    private fun generateAndStoreSecret(): String {
        val secret = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
        prefs.edit().putString(KEY_DEVICE_SECRET, secret).apply()
        return secret
    }

    private companion object {
        const val PREFS_NAME = "cloud_v2_identity"
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_DEVICE_SECRET = "device_secret"
        const val KEY_VERIFICATION_CODE = "verification_code"
    }
}
