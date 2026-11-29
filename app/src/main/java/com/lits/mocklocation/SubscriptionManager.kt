package com.lits.mocklocation

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

data class SubscriptionState(
    val isActive: Boolean = false,
    val status: String = "expired", // trial, active, expired
    val planName: String = "Monthly All-Access Plan",
    val monthlyPrice: Double = 99.0,
    val currency: String = "INR",
    val trialDays: Int = 3,
    val subscriptionDays: Int = 30,
    val expiresAtFormatted: String = "Expired",
    val daysRemaining: Int = 0,
    val hoursRemaining: Int = 0,
    val razorpayKeyId: String = "",
    val latestVersionName: String = BuildConfig.VERSION_NAME,
    val latestVersionCode: Int = BuildConfig.VERSION_CODE,
    val releaseNotes: String = "",
    val downloadUrl: String = "${BuildConfig.DEFAULT_API_BASE_URL}/download-app"
)

data class RazorpayOrderInfo(
    val orderId: String,
    val amountPaise: Int,
    val amountInr: Double,
    val currency: String,
    val planName: String,
    val razorpayKeyId: String,
    val userName: String,
    val userEmail: String,
    val userMobile: String
)

data class AppVersionInfo(
    val latestVersionName: String,
    val latestVersionCode: Int,
    val releaseNotes: String,
    val downloadUrl: String,
    val isUpdateAvailable: Boolean
)

data class MobileLookupResult(
    val ok: Boolean,
    val exists: Boolean,
    val userName: String = "",
    val normalizedMobile: String = "",
    val trialDays: Int = 3,
    val otpSent: Boolean = false,
    val message: String = ""
)

object SubscriptionManager {

    private const val PREFS_NAME = "mock_gps_subscription_prefs"
    private const val KEY_API_BASE_URL = "key_api_base_url"
    private const val KEY_AUTH_TOKEN = "key_auth_token"
    private const val KEY_USER_NAME = "key_user_name"
    private const val KEY_USER_EMAIL = "key_user_email"
    private const val KEY_USER_MOBILE = "key_user_mobile"

    private const val KEY_SUB_ACTIVE = "key_sub_active"
    private const val KEY_SUB_STATUS = "key_sub_status"
    private const val KEY_SUB_PLAN_NAME = "key_sub_plan_name"
    private const val KEY_SUB_PRICE = "key_sub_price"
    private const val KEY_SUB_EXPIRES_FMT = "key_sub_expires_fmt"
    private const val KEY_SUB_DAYS_LEFT = "key_sub_days_left"
    private const val KEY_SUB_HOURS_LEFT = "key_sub_hours_left"
    private const val KEY_RAZORPAY_KEY = "key_razorpay_key"
    private const val KEY_LATEST_VERSION_NAME = "key_latest_version_name"
    private const val KEY_LATEST_VERSION_CODE = "key_latest_version_code"
    private const val KEY_RELEASE_NOTES = "key_release_notes"
    private const val KEY_DOWNLOAD_URL = "key_download_url"

    fun getApiBaseUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_API_BASE_URL, null)
            ?.trim()
            ?.takeIf { it.isNotEmpty() && !it.contains("192.168.") && !it.contains("mock-gps.infoleena.com") }
            ?: BuildConfig.DEFAULT_API_BASE_URL
        return raw.trimEnd('/')
    }

    fun setApiBaseUrl(context: Context, url: String) {
        val cleaned = url.trim().trimEnd('/')
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_API_BASE_URL, cleaned)
            .apply()
    }

    fun getAuthToken(context: Context): String? {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_AUTH_TOKEN, null)
            ?.takeIf { it.isNotBlank() }
    }

    fun isLoggedIn(context: Context): Boolean = getAuthToken(context) != null

    fun getUserName(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_USER_NAME, "User") ?: "User"

    fun getUserEmail(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_USER_EMAIL, "") ?: ""

    fun getUserMobile(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_USER_MOBILE, "") ?: ""

    fun getCachedSubscription(context: Context): SubscriptionState {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return SubscriptionState(
            isActive = prefs.getBoolean(KEY_SUB_ACTIVE, false),
            status = prefs.getString(KEY_SUB_STATUS, "expired") ?: "expired",
            planName = prefs.getString(KEY_SUB_PLAN_NAME, "Monthly All-Access Plan") ?: "Monthly All-Access Plan",
            monthlyPrice = prefs.getFloat(KEY_SUB_PRICE, 99f).toDouble(),
            expiresAtFormatted = prefs.getString(KEY_SUB_EXPIRES_FMT, "Expired") ?: "Expired",
            daysRemaining = prefs.getInt(KEY_SUB_DAYS_LEFT, 0),
            hoursRemaining = prefs.getInt(KEY_SUB_HOURS_LEFT, 0),
            razorpayKeyId = prefs.getString(KEY_RAZORPAY_KEY, "") ?: "",
            latestVersionName = prefs.getString(KEY_LATEST_VERSION_NAME, BuildConfig.VERSION_NAME) ?: BuildConfig.VERSION_NAME,
            latestVersionCode = prefs.getInt(KEY_LATEST_VERSION_CODE, BuildConfig.VERSION_CODE),
            releaseNotes = prefs.getString(KEY_RELEASE_NOTES, "") ?: "",
            downloadUrl = prefs.getString(KEY_DOWNLOAD_URL, "${getApiBaseUrl(context)}/download-app") ?: "${getApiBaseUrl(context)}/download-app"
        )
    }

    fun clearSession(context: Context) {
        val apiUrl = getApiBaseUrl(context)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString(KEY_API_BASE_URL, apiUrl)
            .apply()
    }

    @SuppressLint("HardwareIds")
    fun getDeviceId(context: Context): String {
        return try {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown_device"
        } catch (_: Exception) {
            "unknown_device"
        }
    }

    fun getDeviceModel(): String {
        val manufacturer = Build.MANUFACTURER?.replaceFirstChar { it.uppercase() } ?: "Android"
        val model = Build.MODEL ?: "Phone"
        return if (model.startsWith(manufacturer, ignoreCase = true)) model else "$manufacturer $model"
    }

    suspend fun checkMobileAccount(context: Context, mobileOrIdentifier: String): MobileLookupResult =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("mobile", mobileOrIdentifier.trim())
            }
            val (code, body) = executeJsonRequest(context, "/api/check-mobile", "POST", payload, authenticated = false)
            if (body == null) {
                return@withContext MobileLookupResult(
                    ok = false,
                    exists = false,
                    message = "Cannot reach server at ${getApiBaseUrl(context)}. Check your internet connection."
                )
            }
            return@withContext try {
                val root = JSONObject(body)
                if (code in 200..299 && root.optBoolean("status", false)) {
                    MobileLookupResult(
                        ok = true,
                        exists = root.optBoolean("exists", false),
                        userName = root.optString("user_name", ""),
                        normalizedMobile = root.optString("mobile", mobileOrIdentifier.trim()),
                        trialDays = root.optInt("trial_days", 3),
                        otpSent = root.optBoolean("otp_sent", false),
                        message = root.optString("message", "")
                    )
                } else {
                    MobileLookupResult(
                        ok = false,
                        exists = false,
                        message = root.optString("message", "Could not verify mobile number (HTTP $code)")
                    )
                }
            } catch (e: Exception) {
                MobileLookupResult(
                    ok = false,
                    exists = false,
                    message = "Server response error: ${e.message}"
                )
            }
        }

    suspend fun login(context: Context, identifier: String, password: String): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("login", identifier)
                put("password", password)
                put("device_id", getDeviceId(context))
                put("device_model", getDeviceModel())
                put("android_version", Build.VERSION.RELEASE ?: "")
                put("app_version", BuildConfig.VERSION_NAME)
            }
            val (code, body) = executeJsonRequest(context, "/api/login", "POST", payload, authenticated = false)
            handleAuthResponse(context, code, body)
        }

    suspend fun sendWhatsAppOtp(
        context: Context,
        mobile: String,
        purpose: String = "verification"
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("mobile", mobile.trim())
            put("purpose", purpose)
        }
        val (code, body) = executeJsonRequest(context, "/api/send-otp", "POST", payload, authenticated = false)
        if (body == null) {
            return@withContext Pair(false, "Cannot reach server at ${getApiBaseUrl(context)}.")
        }
        return@withContext try {
            val root = JSONObject(body)
            val ok = code in 200..299 && root.optBoolean("status", false)
            Pair(ok, root.optString("message", if (ok) "WhatsApp OTP sent!" else "Failed to send OTP"))
        } catch (e: Exception) {
            Pair(false, "Error parsing OTP response: ${e.message}")
        }
    }

    suspend fun resetPasswordWithOtp(
        context: Context,
        mobile: String,
        otp: String,
        newPassword: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("mobile", mobile.trim())
            put("otp", otp.trim())
            put("password", newPassword)
            put("device_id", getDeviceId(context))
            put("device_model", getDeviceModel())
            put("android_version", Build.VERSION.RELEASE ?: "")
            put("app_version", BuildConfig.VERSION_NAME)
        }
        val (code, body) = executeJsonRequest(context, "/api/reset-password-otp", "POST", payload, authenticated = false)
        handleAuthResponse(context, code, body)
    }

    suspend fun register(
        context: Context,
        name: String,
        email: String,
        mobile: String,
        password: String,
        otp: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("name", name)
            put("email", email)
            put("mobile", mobile)
            put("password", password)
            put("otp", otp.trim())
            put("device_id", getDeviceId(context))
            put("device_model", getDeviceModel())
            put("android_version", Build.VERSION.RELEASE ?: "")
            put("app_version", BuildConfig.VERSION_NAME)
        }
        val (code, body) = executeJsonRequest(context, "/api/register", "POST", payload, authenticated = false)
        handleAuthResponse(context, code, body)
    }

    suspend fun refreshStatus(context: Context): SubscriptionState? = withContext(Dispatchers.IO) {
        if (!isLoggedIn(context)) return@withContext null
        val (code, body) = executeJsonRequest(context, "/api/subscription/status", "GET", null, authenticated = true)
        if (code == 401) {
            clearSession(context)
            return@withContext null
        }
        if (code in 200..299 && body != null) {
            try {
                val root = JSONObject(body)
                root.optJSONObject("user")?.let { saveUser(context, it) }
                root.optJSONObject("subscription")?.let {
                    saveSubscription(context, it)
                    return@withContext getCachedSubscription(context)
                }
            } catch (_: Exception) {}
        }
        null
    }

    suspend fun createRazorpayOrder(context: Context): Pair<RazorpayOrderInfo?, String> = withContext(Dispatchers.IO) {
        val (code, body) = executeJsonRequest(context, "/api/subscription/create-order", "POST", JSONObject(), authenticated = true)
        if (body == null) {
            return@withContext Pair(null, "Could not connect to server (${getApiBaseUrl(context)})")
        }
        try {
            val root = JSONObject(body)
            if (code !in 200..299 || !root.optBoolean("status", false)) {
                return@withContext Pair(null, root.optString("message", "Order creation failed"))
            }
            val info = RazorpayOrderInfo(
                orderId = root.optString("order_id"),
                amountPaise = root.optInt("amount", 9900),
                amountInr = root.optDouble("amount_inr", 99.0),
                currency = root.optString("currency", "INR"),
                planName = root.optString("plan_name", "Monthly All-Access Plan"),
                razorpayKeyId = root.optString("razorpay_key_id", ""),
                userName = root.optString("user_name", getUserName(context)),
                userEmail = root.optString("user_email", getUserEmail(context)),
                userMobile = root.optString("user_mobile", getUserMobile(context))
            )
            Pair(info, "OK")
        } catch (e: Exception) {
            Pair(null, "Invalid server response: ${e.message}")
        }
    }

    suspend fun verifyRazorpayPayment(
        context: Context,
        orderId: String,
        paymentId: String,
        signature: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("razorpay_order_id", orderId)
            put("razorpay_payment_id", paymentId)
            put("razorpay_signature", signature)
        }
        val (code, body) = executeJsonRequest(context, "/api/subscription/verify-payment", "POST", payload, authenticated = true)
        if (body == null) {
            return@withContext Pair(false, "Network error while verifying payment")
        }
        try {
            val root = JSONObject(body)
            val ok = code in 200..299 && root.optBoolean("status", false)
            root.optJSONObject("user")?.let { saveUser(context, it) }
            root.optJSONObject("subscription")?.let { saveSubscription(context, it) }
            val msg = root.optString("message", if (ok) "Subscription activated!" else "Payment verification failed")
            Pair(ok, msg)
        } catch (e: Exception) {
            Pair(false, "Error parsing verification response: ${e.message}")
        }
    }

    suspend fun sendTelemetry(
        context: Context,
        action: String,
        mode: String,
        lat: Double,
        lng: Double,
        routeOrigin: String? = null,
        routeDestination: String? = null,
        cityName: String? = null
    ): SubscriptionState? = withContext(Dispatchers.IO) {
        if (!isLoggedIn(context)) return@withContext null
        val payload = JSONObject().apply {
            put("action", action)
            put("mode", mode)
            put("latitude", lat)
            put("longitude", lng)
            if (!routeOrigin.isNullOrBlank()) put("route_origin", routeOrigin)
            if (!routeDestination.isNullOrBlank()) put("route_destination", routeDestination)
            if (!cityName.isNullOrBlank()) put("city_name", cityName)
            put("device_id", getDeviceId(context))
            put("device_model", getDeviceModel())
            put("app_version", BuildConfig.VERSION_NAME)
        }
        val (code, body) = executeJsonRequest(context, "/api/mock/telemetry", "POST", payload, authenticated = true)
        if (code in 200..299 && body != null) {
            try {
                val root = JSONObject(body)
                root.optJSONObject("subscription")?.let {
                    saveSubscription(context, it)
                    return@withContext getCachedSubscription(context)
                }
            } catch (_: Exception) {}
        }
        null
    }

    suspend fun checkAppVersion(context: Context): AppVersionInfo? = withContext(Dispatchers.IO) {
        val (code, body) = executeJsonRequest(context, "/api/app-version", "GET", null, authenticated = false)
        if (code in 200..299 && body != null) {
            try {
                val root = JSONObject(body)
                val latestName = root.optString("version_name", BuildConfig.VERSION_NAME)
                val latestCode = root.optInt("version_code", BuildConfig.VERSION_CODE)
                val notes = root.optString("release_notes", "")
                val dlUrl = root.optString("download_url", "${getApiBaseUrl(context)}/download-app")
                val hasUpdate = latestCode > BuildConfig.VERSION_CODE ||
                    (latestName.isNotBlank() && latestName != BuildConfig.VERSION_NAME && latestCode >= BuildConfig.VERSION_CODE)

                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LATEST_VERSION_NAME, latestName)
                    .putInt(KEY_LATEST_VERSION_CODE, latestCode)
                    .putString(KEY_RELEASE_NOTES, notes)
                    .putString(KEY_DOWNLOAD_URL, dlUrl)
                    .apply()

                return@withContext AppVersionInfo(
                    latestVersionName = latestName,
                    latestVersionCode = latestCode,
                    releaseNotes = notes,
                    downloadUrl = dlUrl,
                    isUpdateAvailable = hasUpdate
                )
            } catch (_: Exception) {}
        }
        null
    }

    suspend fun logout(context: Context) = withContext(Dispatchers.IO) {
        try {
            executeJsonRequest(context, "/api/logout", "POST", JSONObject(), authenticated = true)
        } catch (_: Exception) {}
        clearSession(context)
    }

    private fun handleAuthResponse(context: Context, code: Int, body: String?): Pair<Boolean, String> {
        if (body == null) {
            return Pair(false, "Cannot reach server at ${getApiBaseUrl(context)}. Check your Server URL or Wi-Fi.")
        }
        return try {
            val root = JSONObject(body)
            if (code in 200..299 && root.optBoolean("status", false)) {
                val token = root.optString("token")
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_AUTH_TOKEN, token)
                    .apply()
                root.optJSONObject("user")?.let { saveUser(context, it) }
                root.optJSONObject("subscription")?.let { saveSubscription(context, it) }
                Pair(true, root.optString("message", "Success"))
            } else {
                val errors = root.optJSONObject("errors")
                val firstErr = errors?.keys()?.asSequence()?.firstOrNull()?.let { key ->
                    errors.optJSONArray(key)?.optString(0)
                }
                val msg = firstErr ?: root.optString("message", "Authentication failed (HTTP $code)")
                Pair(false, msg)
            }
        } catch (e: Exception) {
            Pair(false, "Server error (HTTP $code)")
        }
    }

    private fun saveUser(context: Context, userObj: JSONObject) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USER_NAME, userObj.optString("name", "User"))
            .putString(KEY_USER_EMAIL, userObj.optString("email", ""))
            .putString(KEY_USER_MOBILE, userObj.optString("mobile", ""))
            .apply()
    }

    private fun saveSubscription(context: Context, subObj: JSONObject) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SUB_ACTIVE, subObj.optBoolean("is_active", false))
            .putString(KEY_SUB_STATUS, subObj.optString("status", "expired"))
            .putString(KEY_SUB_PLAN_NAME, subObj.optString("plan_name", "Monthly All-Access Plan"))
            .putFloat(KEY_SUB_PRICE, subObj.optDouble("monthly_price", 99.0).toFloat())
            .putString(KEY_SUB_EXPIRES_FMT, subObj.optString("expires_at_formatted", "Expired"))
            .putInt(KEY_SUB_DAYS_LEFT, subObj.optInt("days_remaining", 0))
            .putInt(KEY_SUB_HOURS_LEFT, subObj.optInt("hours_remaining", 0))
            .putString(KEY_RAZORPAY_KEY, subObj.optString("razorpay_key_id", ""))
            .putString(KEY_LATEST_VERSION_NAME, subObj.optString("latest_version_name", BuildConfig.VERSION_NAME))
            .putInt(KEY_LATEST_VERSION_CODE, subObj.optInt("latest_version_code", BuildConfig.VERSION_CODE))
            .putString(KEY_RELEASE_NOTES, subObj.optString("release_notes", ""))
            .putString(KEY_DOWNLOAD_URL, subObj.optString("download_url", "${getApiBaseUrl(context)}/download-app"))
            .apply()
    }

    private fun executeJsonRequest(
        context: Context,
        path: String,
        method: String,
        payload: JSONObject?,
        authenticated: Boolean
    ): Pair<Int, String?> {
        var conn: HttpURLConnection? = null
        return try {
            val fullUrl = getApiBaseUrl(context) + path
            conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 7000
                readTimeout = 10000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                if (authenticated) {
                    getAuthToken(context)?.let { token ->
                        setRequestProperty("Authorization", "Bearer $token")
                    }
                }
                if (payload != null && (method == "POST" || method == "PUT")) {
                    doOutput = true
                    outputStream.use { os ->
                        os.write(payload.toString().toByteArray(Charsets.UTF_8))
                    }
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { s ->
                BufferedReader(InputStreamReader(s, Charsets.UTF_8)).use { it.readText() }
            }
            Pair(code, text)
        } catch (e: Exception) {
            e.printStackTrace()
            Pair(-1, null)
        } finally {
            conn?.disconnect()
        }
    }
}
