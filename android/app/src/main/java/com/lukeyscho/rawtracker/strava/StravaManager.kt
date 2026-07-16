package com.lukeyscho.rawtracker.strava

import android.content.Context
import android.net.Uri
import com.lukeyscho.rawtracker.BuildConfig
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Strava OAuth + activity upload.
 *
 * Flow:
 *  1. Not connected -> open [authorizationUrl] in a browser. Strava redirects to
 *     rawtracker://localhost?code=... which lands back in HistoryActivity.
 *  2. [exchangeCode] swaps the code for access/refresh tokens (stored in prefs).
 *  3. [uploadActivity] posts the .fit file and polls Strava until it is processed.
 *
 * Tokens live in app-private SharedPreferences. Access tokens expire after
 * ~6 hours and are refreshed transparently before each upload.
 */
class StravaManager(context: Context) {

    private val prefs = context.getSharedPreferences("strava", Context.MODE_PRIVATE)
    private val gson = Gson()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    sealed class UploadResult {
        data class Success(val activityId: Long?) : UploadResult()
        data class Duplicate(val message: String) : UploadResult()
        data class Failure(val message: String) : UploadResult()
        object NotConnected : UploadResult()
    }

    val isConnected: Boolean
        get() = prefs.getString(KEY_REFRESH_TOKEN, null) != null

    val athleteName: String?
        get() = prefs.getString(KEY_ATHLETE_NAME, null)

    fun isPosted(runTimestamp: String): Boolean =
        prefs.getStringSet(KEY_POSTED_RUNS, emptySet())!!.contains(runTimestamp)

    private fun markPosted(runTimestamp: String) {
        val posted = prefs.getStringSet(KEY_POSTED_RUNS, emptySet())!!.toMutableSet()
        posted.add(runTimestamp)
        prefs.edit().putStringSet(KEY_POSTED_RUNS, posted).apply()
    }

    /** Run timestamp waiting to be uploaded once the OAuth round-trip completes. */
    var pendingUploadTimestamp: String?
        get() = prefs.getString(KEY_PENDING_UPLOAD, null)
        set(value) = prefs.edit().putString(KEY_PENDING_UPLOAD, value).apply()

    fun authorizationUrl(): Uri = Uri.parse("https://www.strava.com/oauth/mobile/authorize")
        .buildUpon()
        .appendQueryParameter("client_id", BuildConfig.STRAVA_CLIENT_ID)
        .appendQueryParameter("redirect_uri", REDIRECT_URI)
        .appendQueryParameter("response_type", "code")
        .appendQueryParameter("approval_prompt", "auto")
        .appendQueryParameter("scope", "read,activity:write")
        .build()

    fun disconnect() {
        prefs.edit()
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_EXPIRES_AT)
            .remove(KEY_ATHLETE_NAME)
            .apply()
    }

    /** Exchanges the OAuth authorization code for tokens. Returns null on success, error message on failure. */
    suspend fun exchangeCode(code: String): String? = withContext(Dispatchers.IO) {
        try {
            val body = FormBody.Builder()
                .add("client_id", BuildConfig.STRAVA_CLIENT_ID)
                .add("client_secret", BuildConfig.STRAVA_CLIENT_SECRET)
                .add("code", code)
                .add("grant_type", "authorization_code")
                .build()
            val request = Request.Builder().url(TOKEN_URL).post(body).build()
            http.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) return@withContext "Strava rejected the login (HTTP ${response.code})"
                val token = gson.fromJson(text, TokenResponse::class.java)
                    ?: return@withContext "Unexpected response from Strava"
                storeTokens(token)
                null
            }
        } catch (e: IOException) {
            "Network error: ${e.message}"
        }
    }

    /**
     * Uploads a .fit file as a new Strava activity and waits for Strava to
     * finish processing it. Marks the run as posted on success or duplicate.
     */
    suspend fun uploadActivity(fitFile: File, runTimestamp: String): UploadResult =
        withContext(Dispatchers.IO) {
            val accessToken = validAccessToken()
                ?: return@withContext UploadResult.NotConnected

            val start = try {
                startUpload(accessToken, fitFile)
            } catch (e: IOException) {
                return@withContext UploadResult.Failure("Network error: ${e.message}")
            }
            when (start) {
                is StartResult.Error -> UploadResult.Failure(start.message)
                is StartResult.Started -> pollUpload(accessToken, start.id, runTimestamp)
            }
        }

    private sealed class StartResult {
        data class Started(val id: Long) : StartResult()
        data class Error(val message: String) : StartResult()
    }

    private fun startUpload(accessToken: String, fitFile: File): StartResult {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("data_type", "fit")
            .addFormDataPart("external_id", fitFile.name)
            .addFormDataPart(
                "file", fitFile.name,
                fitFile.asRequestBody("application/octet-stream".toMediaType())
            )
            .build()
        val request = Request.Builder()
            .url(UPLOADS_URL)
            .header("Authorization", "Bearer $accessToken")
            .post(body)
            .build()
        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                return StartResult.Error(uploadErrorMessage(response.code, text))
            }
            val status = gson.fromJson(text, UploadStatus::class.java)
                ?: return StartResult.Error("Unexpected response from Strava")
            if (status.error != null) return StartResult.Error(status.error)
            return StartResult.Started(status.id)
        }
    }

    /** Strava processes uploads asynchronously; poll until it succeeds or errors. */
    private suspend fun pollUpload(accessToken: String, uploadId: Long, runTimestamp: String): UploadResult {
        repeat(POLL_ATTEMPTS) {
            delay(POLL_INTERVAL_MS)
            val status = try {
                val request = Request.Builder()
                    .url("$UPLOADS_URL/$uploadId")
                    .header("Authorization", "Bearer $accessToken")
                    .get()
                    .build()
                http.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@repeat
                    gson.fromJson(response.body?.string().orEmpty(), UploadStatus::class.java)
                } ?: return@repeat
            } catch (e: IOException) {
                return@repeat
            }
            when {
                status.error?.contains("duplicate", ignoreCase = true) == true -> {
                    markPosted(runTimestamp)
                    return UploadResult.Duplicate("Already on Strava (duplicate)")
                }
                status.error != null -> return UploadResult.Failure(status.error)
                status.activityId != null -> {
                    markPosted(runTimestamp)
                    return UploadResult.Success(status.activityId)
                }
            }
        }
        // Strava accepted the file but processing outlived our polling window;
        // the activity will appear shortly, so treat it as posted.
        markPosted(runTimestamp)
        return UploadResult.Success(null)
    }

    /** Returns a non-expired access token, refreshing it if needed, or null if not connected. */
    private fun validAccessToken(): String? {
        val refreshToken = prefs.getString(KEY_REFRESH_TOKEN, null) ?: return null
        val accessToken = prefs.getString(KEY_ACCESS_TOKEN, null)
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        val now = System.currentTimeMillis() / 1000
        if (accessToken != null && now < expiresAt - EXPIRY_MARGIN_SEC) return accessToken

        val body = FormBody.Builder()
            .add("client_id", BuildConfig.STRAVA_CLIENT_ID)
            .add("client_secret", BuildConfig.STRAVA_CLIENT_SECRET)
            .add("grant_type", "refresh_token")
            .add("refresh_token", refreshToken)
            .build()
        return try {
            val request = Request.Builder().url(TOKEN_URL).post(body).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    // Refresh token revoked (user deauthorized the app on Strava)
                    if (response.code == 400 || response.code == 401) disconnect()
                    return null
                }
                val token = gson.fromJson(response.body?.string().orEmpty(), TokenResponse::class.java)
                    ?: return null
                storeTokens(token)
                token.accessToken
            }
        } catch (e: IOException) {
            null
        }
    }

    private fun storeTokens(token: TokenResponse) {
        val editor = prefs.edit()
            .putString(KEY_ACCESS_TOKEN, token.accessToken)
            .putString(KEY_REFRESH_TOKEN, token.refreshToken)
            .putLong(KEY_EXPIRES_AT, token.expiresAt)
        token.athlete?.let {
            editor.putString(KEY_ATHLETE_NAME, listOfNotNull(it.firstname, it.lastname).joinToString(" "))
        }
        editor.apply()
    }

    private fun uploadErrorMessage(httpCode: Int, body: String): String {
        val status = try {
            gson.fromJson(body, UploadStatus::class.java)
        } catch (e: Exception) {
            null
        }
        return status?.error ?: when (httpCode) {
            401 -> "Strava authorization expired — reconnect"
            403 -> "Missing upload permission — reconnect and allow uploads"
            else -> "Upload failed (HTTP $httpCode)"
        }
    }

    private data class TokenResponse(
        @SerializedName("access_token") val accessToken: String,
        @SerializedName("refresh_token") val refreshToken: String,
        @SerializedName("expires_at") val expiresAt: Long,
        @SerializedName("athlete") val athlete: Athlete?
    )

    private data class Athlete(
        val firstname: String?,
        val lastname: String?
    )

    private data class UploadStatus(
        val id: Long,
        val error: String?,
        val status: String?,
        @SerializedName("activity_id") val activityId: Long?
    )

    companion object {
        const val REDIRECT_URI = "rawtracker://localhost"

        private const val TOKEN_URL = "https://www.strava.com/oauth/token"
        private const val UPLOADS_URL = "https://www.strava.com/api/v3/uploads"

        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_EXPIRES_AT = "expires_at"
        private const val KEY_ATHLETE_NAME = "athlete_name"
        private const val KEY_POSTED_RUNS = "posted_runs"
        private const val KEY_PENDING_UPLOAD = "pending_upload"

        private const val EXPIRY_MARGIN_SEC = 60L
        private const val POLL_ATTEMPTS = 15
        private const val POLL_INTERVAL_MS = 1500L
    }
}
