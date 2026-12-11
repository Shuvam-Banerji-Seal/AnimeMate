/*
 * AnimeRec - Anime Recommendation App
 * Copyright (C) 2025 Shuvam Banerji Seal
 *
 * Developed by: Shuvam Banerji Seal
 * GitHub: https://github.com/technicallittlemaster
 *
 * This file is part of AnimeRec.
 * Licensed under the MIT License.
 */
package com.animerec.app.auth

import android.content.Context
import android.util.Log
import androidx.lifecycle.LiveData
import com.animerec.app.AnimeRecApp
import com.animerec.app.di.ServiceLocator
import com.animerec.app.ui.auth.LoginFragment
import com.animerec.app.ui.auth.PENDING_AUTH_SUCCESS_KEY
import com.animerec.app.util.ErrorLogManager
import com.animerec.app.util.SingleLiveEvent
import com.animerec.app.utils.SecureStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Manages user authentication with MyAnimeList.
 */
class AuthManager(private val context: Context) {
    
    private val TAG = "AuthManager"
    private val secureStorage = SecureStorage(context)
    private val refreshLock = Mutex() // Coroutine-safe lock for thread safety

    /**
     * In-memory copy of the current access token and its expiry.
     *
     * Every API request needs the token, and reading EncryptedSharedPreferences
     * on each one is slow. This used to be cached in MyAnimeListClient instead,
     * where it was never invalidated: after a refresh, a 401, or a logout and a
     * login as someone else, requests kept going out with the old token until the
     * process died. Keeping the cache next to the code that writes the token means
     * saveTokens() and logout() always update it.
     */
    @Volatile private var memToken: String? = null
    @Volatile private var memExpiry: Long = 0L
    @Volatile private var memLoaded = false

    private val _sessionExpired = SingleLiveEvent<Unit>()

    /**
     * Fires when MyAnimeList rejects the refresh token and the user has been
     * signed out, so the UI can send them back to the login screen instead of
     * leaving them on a screen whose every request now fails.
     */
    val sessionExpired: LiveData<Unit> get() = _sessionExpired

    private fun loadIntoMemory() {
        if (memLoaded) return
        synchronized(this) {
            if (memLoaded) return
            memToken = secureStorage.getString(SecureStorage.ACCESS_TOKEN_KEY).ifEmpty { null }
            memExpiry = secureStorage.getLong(SecureStorage.TOKEN_EXPIRY_KEY)
            memLoaded = true
        }
    }

    private fun isNearExpiry(expiry: Long): Boolean =
        System.currentTimeMillis() >= expiry - EXPIRY_BUFFER_MS
    
    /**
     * Check if the user is authenticated.
     * @return true if the user has an access token.
     */
    fun isAuthenticated(): Boolean {
        loadIntoMemory()
        return memToken != null
    }

    /**
     * The access token if it is present and not about to expire, without any
     * I/O. Returns null when a refresh is needed (or nobody is signed in).
     */
    fun peekValidToken(): String? {
        loadIntoMemory()
        val token = memToken ?: return null
        return if (isNearExpiry(memExpiry)) null else token
    }
    
    /**
     * Get the current access token, refreshing if needed.
     * @param forceRefresh Force refresh the token even if it's not expired.
     * @param rejectedToken The token MyAnimeList just answered 401 to, if any.
     *   If another request already replaced it with a fresh one while we waited
     *   for the lock, that fresh token is returned instead of refreshing again
     *   (MAL rotates refresh tokens, so needless refreshes are not free).
     * @return The access token, or null if not authenticated or refresh failed.
     */
    suspend fun getAccessToken(
        forceRefresh: Boolean = false,
        rejectedToken: String? = null
    ): String? = withContext(Dispatchers.IO) {
        loadIntoMemory()
        val accessToken = memToken ?: return@withContext null
        
        // Refresh the token if it's expired, will expire soon, or force refresh is requested
        if (!forceRefresh && !isNearExpiry(memExpiry)) {
            return@withContext accessToken
        }

        refreshLock.withLock {
            // Check again inside the lock to avoid multiple refreshes
            val currentToken = memToken ?: return@withLock null
            val replacedMeanwhile = rejectedToken != null && currentToken != rejectedToken
            if (replacedMeanwhile || (!forceRefresh && !isNearExpiry(memExpiry))) {
                // Another coroutine refreshed the token while we were waiting
                return@withLock currentToken
            }

            Log.d(TAG, "Access token expired, rejected or about to expire; refreshing")
            val storedRefreshToken = secureStorage.getString(SecureStorage.REFRESH_TOKEN_KEY)
            if (storedRefreshToken.isEmpty()) {
                Log.e(TAG, "No refresh token found")
                ErrorLogManager.logEvent(TAG, "ERROR", "No refresh token found — forcing logout")
                expireSession()
                return@withLock null
            }
            // If the refresh failed for a transient reason (offline, 5xx), keep
            // using the current token while it hasn't actually expired yet.
            refreshToken(storedRefreshToken)
                ?: memToken.takeIf { !forceRefresh && System.currentTimeMillis() < memExpiry }
        }
    }
    
    /**
     * Save authentication tokens securely.
     */
    fun saveTokens(accessToken: String, refreshToken: String, expiresIn: Long) {
        Log.d(TAG, "Saving auth tokens")
        // Calculate expiry time (current time + expiresIn seconds)
        val expiryTime = System.currentTimeMillis() + (expiresIn * 1000)
        secureStorage.putString(SecureStorage.ACCESS_TOKEN_KEY, accessToken)
        secureStorage.putString(SecureStorage.REFRESH_TOKEN_KEY, refreshToken)
        secureStorage.putLong(SecureStorage.TOKEN_EXPIRY_KEY, expiryTime)
        synchronized(this) {
            memToken = accessToken
            memExpiry = expiryTime
            memLoaded = true
        }
    }
    
    /**
     * Refresh an expired access token.
     *
     * Only a definite "no" from MyAnimeList (400/401, i.e. the refresh token was
     * revoked or has expired) signs the user out. A dropped connection, a timeout
     * or a 5xx used to sign the user out as well, so opening the app on a flaky
     * network — or during MAL maintenance — threw away a perfectly good session.
     *
     * @param refreshToken The refresh token.
     * @return The new access token, or null if refresh failed.
     */
    private suspend fun refreshToken(refreshToken: String): String? = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "Attempting to refresh token")
            
            val formBody = FormBody.Builder()
                .add("client_id", AnimeRecApp.CLIENT_ID)
                .add("grant_type", "refresh_token")
                .add("refresh_token", refreshToken)
                .build()
            
            val request = Request.Builder()
                .url(AnimeRecApp.MAL_TOKEN_URL)
                .post(formBody)
                .build()
            
            tokenClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val json = JSONObject(response.body?.string().orEmpty())
                    val newAccessToken = json.getString("access_token")
                    val newRefreshToken = json.getString("refresh_token")
                    val expiresIn = json.getLong("expires_in")

                    saveTokens(newAccessToken, newRefreshToken, expiresIn)

                    Log.d(TAG, "Token refresh successful")
                    return@withContext newAccessToken
                }

                ErrorLogManager.logEvent(TAG, "ERROR", "Token refresh failed with HTTP ${response.code}")
                if (response.code == 400 || response.code == 401) {
                    Log.e(TAG, "Refresh token rejected (${response.code}); signing out")
                    expireSession()
                } else {
                    Log.w(TAG, "Token refresh failed (${response.code}); keeping the session")
                }
            }
        } catch (e: IOException) {
            // Offline, DNS failure, timeout… The session is still valid.
            Log.w(TAG, "Network error during token refresh; keeping the session", e)
            ErrorLogManager.logEvent(TAG, "WARN", "Token refresh network error: ${e.javaClass.simpleName}")
        } catch (e: Exception) {
            // Malformed response (JSONException etc.). Keep the session; the next
            // request will try again.
            Log.e(TAG, "Exception during token refresh", e)
            ErrorLogManager.logEvent(TAG, "ERROR", "Token refresh exception: ${e.javaClass.simpleName}")
        }
        
        return@withContext null
    }

    /** Sign out because MAL no longer accepts our credentials, and tell the UI. */
    private fun expireSession() {
        logout()
        _sessionExpired.postValue(Unit)
    }
    
    /**
     * Clear authentication data (logout).
     */
    fun logout() {
        Log.d(TAG, "Logging out, clearing auth tokens")
        synchronized(this) {
            memToken = null
            memExpiry = 0L
            memLoaded = true
        }
        secureStorage.remove(SecureStorage.ACCESS_TOKEN_KEY)
        secureStorage.remove(SecureStorage.REFRESH_TOKEN_KEY)
        secureStorage.remove(SecureStorage.TOKEN_EXPIRY_KEY)
        // Also wipe the PKCE verifier, the OAuth state and the pending-login flag
        // so the next sign-in on this device starts clean.
        secureStorage.remove(SecureStorage.CODE_VERIFIER_KEY)
        secureStorage.remove(LoginFragment.STATE_KEY)
        secureStorage.remove(PENDING_AUTH_SUCCESS_KEY)
        // Drop everything cached for the previous account, so a different
        // account signing in next doesn't see the old one's lists and picks.
        ServiceLocator.clearSessionCaches()
    }
    
    /**
     * Exchange authorization code for tokens.
     * @param authCode The authorization code.
     * @param codeVerifier The code verifier.
     * @param redirectUri The redirect URI.
     * @return true if token exchange was successful.
     */
    suspend fun exchangeCodeForTokens(
        authCode: String,
        codeVerifier: String,
        redirectUri: String = AnimeRecApp.REDIRECT_URI
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            Log.d(TAG, "Exchanging authorization code for tokens")
            
            val formBody = FormBody.Builder()
                .add("client_id", AnimeRecApp.CLIENT_ID)
                .add("grant_type", "authorization_code")
                .add("code", authCode)
                .add("code_verifier", codeVerifier)
                .add("redirect_uri", redirectUri)
                .build()
            
            val request = Request.Builder()
                .url(AnimeRecApp.MAL_TOKEN_URL)
                .post(formBody)
                .build()
            
            tokenClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    val json = JSONObject(response.body?.string().orEmpty())
                    val accessToken = json.getString("access_token")
                    val refreshToken = json.getString("refresh_token")
                    val expiresIn = json.getLong("expires_in")

                    saveTokens(accessToken, refreshToken, expiresIn)

                    Log.d(TAG, "Token exchange successful")
                    return@withContext true
                }
                // MAL's error body is a small JSON object ({"error": "invalid_grant", ...});
                // only its error code is logged, never the request.
                val errorCode = try {
                    JSONObject(response.body?.string().orEmpty()).optString("error")
                } catch (_: Exception) {
                    ""
                }
                Log.e(TAG, "Failed to exchange code for tokens: HTTP ${response.code} $errorCode")
                ErrorLogManager.logEvent(TAG, "ERROR", "Token exchange failed: HTTP ${response.code} $errorCode")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception during token exchange", e)
            ErrorLogManager.logEvent(TAG, "ERROR", "Token exchange exception: ${e.javaClass.simpleName}")
        }
        
        return@withContext false
    }

    companion object {
        /** Refresh this long before the token actually expires. */
        private const val EXPIRY_BUFFER_MS = 5 * 60 * 1000L

        /**
         * One client for the token endpoint, shared by every call. Deliberately
         * separate from the API client: it must not carry the auth interceptor
         * or the 401 authenticator, or a failed refresh would recurse.
         */
        private val tokenClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
        }
    }
}
