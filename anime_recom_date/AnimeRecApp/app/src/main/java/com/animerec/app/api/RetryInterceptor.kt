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

import android.util.Log
import com.animerec.app.util.ErrorLogManager
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.math.min
import kotlin.random.Random

/**
 * OkHttp interceptor that handles rate limiting and retries failed requests with
 * exponential backoff.
 *
 * Only idempotent verbs (GET, HEAD) and clearly-server-side errors (429/502/503/504)
 * are retried. POST/PATCH/PUT/DELETE are never auto-retried.
 */
class RetryInterceptor : Interceptor {

    private val TAG = "RetryInterceptor"

    companion object {
        private const val MAX_RETRIES = 3
        private const val INITIAL_BACKOFF_MS = 1000L
        private const val MAX_BACKOFF_MS = 20000L

        // Per RFC 7231 §4.2.2: GET, HEAD, PUT, DELETE, OPTIONS, TRACE are
        // idempotent. POST, PATCH, CONNECT are not.
        private val IDEMPOTENT_METHODS = setOf("GET", "HEAD", "PUT", "DELETE", "OPTIONS", "TRACE")

        @JvmStatic
        fun isIdempotent(request: Request): Boolean =
            request.method.uppercase() in IDEMPOTENT_METHODS

        @JvmStatic
        fun isRetryableStatus(code: Int): Boolean =
            // 429 = rate limited, 5xx = server-side, 408 = request timeout
            code == 408 || code == 429 ||
            code == 500 || code == 502 || code == 503 || code == 504

        // Backwards-compatible alias
        @JvmStatic
        fun isSafeToRetry(request: Request): Boolean = isIdempotent(request)
    }

    /**
     * Before this rewrite three 429/5xx answers in a row ended the loop with no
     * response and no exception, so it threw an IllegalStateException. OkHttp
     * only reports IOExceptions back to the caller; anything else is rethrown on
     * its worker thread, which crashed the app whenever MAL rate-limited us or
     * went into maintenance. The backoff also never ran (it waited only when the
     * previous response was non-null, which it never was), and POST/PATCH were
     * retried on 429/5xx despite the comment above.
     */
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val maxAttempts = if (isIdempotent(request)) MAX_RETRIES else 1
        var backoffMs = INITIAL_BACKOFF_MS
        var attempt = 1
        while (true) {
            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                if (attempt >= maxAttempts || chain.call().isCanceled()) throw e
                Log.w(TAG, "${request.method} failed (attempt $attempt): ${e.javaClass.simpleName}")
                ErrorLogManager.logEvent(TAG, "ERROR", "Request failed (attempt=$attempt): ${e.message}")
                sleepWithJitter(backoffMs)
                backoffMs = min(backoffMs * 2, MAX_BACKOFF_MS)
                attempt++
                continue
            }

            // Out of attempts (or not retryable): hand the response back so the
            // caller sees an unsuccessful Response instead of a crash.
            if (!isRetryableStatus(response.code) || attempt >= maxAttempts) return response

            // Honour Retry-After (seconds) when MAL sends it, within our cap.
            val delayMs = response.header("Retry-After")?.trim()?.toLongOrNull()
                ?.times(1000)?.coerceIn(0L, MAX_BACKOFF_MS) ?: backoffMs
            Log.d(TAG, "${request.method} → ${response.code}, retrying after ${delayMs}ms")
            response.close()
            sleepWithJitter(delayMs)
            backoffMs = min(backoffMs * 2, MAX_BACKOFF_MS)
            attempt++
        }
        throw IOException("unreachable")
    }

    private fun sleepWithJitter(baseMs: Long) {
        val jitter = (baseMs * (0.1 + Random.nextDouble(0.2))).toLong()
        try {
            Thread.sleep(baseMs + jitter)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Retry backoff interrupted")
        }
    }
}
