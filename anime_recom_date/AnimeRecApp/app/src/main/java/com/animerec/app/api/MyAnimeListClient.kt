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
package com.animerec.app.api

import android.content.Context
import com.animerec.app.AnimeRecApp
import com.animerec.app.BuildConfig
import com.animerec.app.auth.AuthManager
import com.animerec.app.di.ServiceLocator
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * Client for the MyAnimeList API.
 */
class MyAnimeListClient(private val context: Context) {

    private val TAG = "MyAnimeListClient"

    // The app-wide AuthManager, not a private copy: it owns the in-memory token,
    // so a refresh, a 401 or a logout is seen by every request immediately. A
    // second instance used to keep its own stale token and its own refresh lock.
    private val authManager: AuthManager = ServiceLocator.provideAuthManager(context)

    // Create OkHttp client with auth interceptor
    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val original = chain.request()
                val builder = original.newBuilder()

                // Fast path: an in-memory token that isn't about to expire. Only
                // when it is missing or expiring do we block this OkHttp worker
                // thread (never the main thread) on a refresh.
                val accessToken = authManager.peekValidToken()
                    ?: runBlocking { authManager.getAccessToken() }
                if (!accessToken.isNullOrEmpty()) {
                    builder.header("Authorization", "Bearer $accessToken")
                } else {
                    // Public endpoints still work signed out with the client id.
                    builder.header("X-MAL-CLIENT-ID", AnimeRecApp.CLIENT_ID)
                }
                chain.proceed(builder.build())
            }
            // MAL answers 401 when the access token was revoked or has expired
            // early. Refresh once and replay the request. Nothing handled 401
            // before: the old retry lived in an unused helper, so a rejected
            // token broke every screen until the app was killed.
            .authenticator { _, response ->
                val sentHeader = response.request.header("Authorization")
                    ?: return@authenticator null // signed-out request; nothing to refresh
                if (response.priorResponse != null) {
                    return@authenticator null // already retried once; give up
                }
                val rejected = sentHeader.removePrefix("Bearer ").trim()
                val fresh = runBlocking {
                    authManager.getAccessToken(forceRefresh = true, rejectedToken = rejected)
                }
                if (fresh.isNullOrEmpty() || fresh == rejected) {
                    null
                } else {
                    response.request.newBuilder()
                        .header("Authorization", "Bearer $fresh")
                        .build()
                }
            }
            .addInterceptor(RetryInterceptor())
            .addNetworkInterceptor(HttpLoggingInterceptor().apply {
                // H5: only log on debug builds to avoid leaking URLs to logcat in release
                level = if (BuildConfig.DEBUG) {
                    HttpLoggingInterceptor.Level.BASIC
                } else {
                    HttpLoggingInterceptor.Level.NONE
                }
            })
            .build()
    }
    
    // Create Retrofit instance
    private val retrofit: Retrofit by lazy {
        Retrofit.Builder()
            .baseUrl(AnimeRecApp.MAL_API_BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }
    
    // Create the API service
    val service: MyAnimeListService by lazy {
        retrofit.create(MyAnimeListService::class.java)
    }
    
    /**
     * Clear the API cache.
     */
    fun clearCache() {
        // Responses are not cached at this layer (the unused caching helper was
        // removed); OkHttp's connection pool holds no account data. Kept so
        // logout can call it without knowing that. Don't evict the pool
        // here: logout runs on the main thread, and closing TLS sockets there
        // throws NetworkOnMainThreadException.
    }
}