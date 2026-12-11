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
package com.animerec.app.ui.auth

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.findNavController
import com.animerec.app.R
import com.google.android.material.color.MaterialColors
import com.animerec.app.utils.OAuthUtil
import com.animerec.app.utils.SecureStorage

/**
 * Fragment for user login via MyAnimeList OAuth.
 *
 * The login flow is **external browser only**:
 *
 *  1. User taps "Login with MyAnimeList" (or any of the 4 provider
 *     quick-buttons: Google / Apple / Facebook / X).
 *  2. We generate a PKCE code_verifier + state, store them in
 *     [SecureStorage], and launch the MAL authorization URL in the
 *     system browser via [OAuthLauncher].
 *  3. The user logs in inside the system browser (which may itself
 *     route through their chosen provider — Google / Apple / etc.
 *     all block in-app WebView OAuth).
 *  4. MAL redirects to `animerec://auth?code=…&state=…`.
 *  5. The Android system delivers that deep-link intent to
 *     [OAuthCallbackActivity] (registered with its own intent-filter
 *     in the manifest). The callback activity verifies state,
 *     exchanges code for tokens, and posts the result to
 *     [AuthCallbackBus].
 *  6. This fragment (and any other active observer) reacts to the
 *     bus event, updates UI, and navigates to the next screen.
 *
 * Why external browser? Google, Apple, Facebook, and X all block
 * OAuth flows that originate from an embedded WebView. Custom Tabs
 * are flaky for some providers. The system browser is the only
 * universally-approved surface.
 */
class LoginFragment : Fragment() {

    private val TAG = "LoginFragment"
    private lateinit var viewModel: AuthViewModel

    // UI components
    private var loginButton: Button? = null
    private var progressBar: ProgressBar? = null
    private var statusText: TextView? = null
    private var googleButton: ImageButton? = null
    private var appleButton: ImageButton? = null
    private var facebookButton: ImageButton? = null
    private var twitterButton: ImageButton? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel = ViewModelProvider(this)[AuthViewModel::class.java]
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.fragment_login, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Initialize UI components
        loginButton = view.findViewById(R.id.btn_login_mal)
        progressBar = view.findViewById(R.id.loading_indicator)
        statusText = view.findViewById(R.id.tv_status)
        googleButton = view.findViewById(R.id.btn_login_google)
        appleButton = view.findViewById(R.id.btn_login_apple)
        facebookButton = view.findViewById(R.id.btn_login_facebook)
        twitterButton = view.findViewById(R.id.btn_login_x)

        // All 5 login buttons route through the same OAuth flow in the
        // system browser. The provider enum drives the `prompt=login`
        // hint for the 4 third-party providers — MAL's own login uses
        // the saved session if any.
        loginButton?.setOnClickListener {
            initiateLogin(OAuthProvider.MAL, forceLogin = false)
        }
        googleButton?.setOnClickListener {
            initiateLogin(OAuthProvider.GOOGLE, forceLogin = true)
        }
        appleButton?.setOnClickListener {
            initiateLogin(OAuthProvider.APPLE, forceLogin = true)
        }
        facebookButton?.setOnClickListener {
            initiateLogin(OAuthProvider.FACEBOOK, forceLogin = true)
        }
        twitterButton?.setOnClickListener {
            initiateLogin(OAuthProvider.TWITTER, forceLogin = true)
        }

        // Observe the AuthViewModel state for the actual flow
        viewModel.authState.observe(viewLifecycleOwner) { authState ->
            when (authState) {
                is AuthViewModel.AuthState.Idle -> {
                    showLoading(false)
                }
                is AuthViewModel.AuthState.Loading -> {
                    showLoading(true)
                }
                is AuthViewModel.AuthState.Success -> {
                    showLoading(false)
                    navigateToNextScreen(authState.isSetupCompleted)
                }
                is AuthViewModel.AuthState.Error -> {
                    showLoading(false)
                    Log.e(TAG, "Auth error: ${authState.message}")
                    showStatus(authState.message, isError = true)
                }
            }
        }

        // Observe the global callback bus — covers the case where the
        // OAuthCallbackActivity finished before the fragment was
        // attached (e.g. user backgrounded the app, completed auth in
        // the browser, then re-foregrounded AnimeMate).
        //
        // Success and Error are consumed once handled. The bus is a process-wide
        // LiveData, so an unconsumed Success from an earlier login used to be
        // replayed to this screen after a logout, bouncing the signed-out user
        // straight back to Home.
        AuthCallbackBus.events.observe(viewLifecycleOwner) { event ->
            when (event) {
                null -> Unit
                is AuthCallbackEvent.Exchanging -> {
                    viewModel.awaitingBrowser = false
                    showLoading(true)
                    showStatus(getString(R.string.login_finishing), isError = false)
                }
                is AuthCallbackEvent.Success -> {
                    AuthCallbackBus.consume()
                    viewModel.awaitingBrowser = false
                    clearPendingAuthFlag()
                    // Token exchange completed in the callback activity.
                    // Check setup status and navigate — but only if the tokens
                    // really are there.
                    if (viewModel.isAuthenticated()) {
                        showStatus(getString(R.string.login_callback_success), isError = false)
                        viewModel.checkUserSetupStatus()
                    } else {
                        showLoading(false)
                    }
                }
                is AuthCallbackEvent.Error -> {
                    AuthCallbackBus.consume()
                    viewModel.awaitingBrowser = false
                    showLoading(false)
                    Log.w(TAG, "Sign-in error: ${event.code}")
                    showStatus(friendlyMessage(event), isError = true)
                }
            }
        }

        if (viewModel.isAuthenticated()) {
            viewModel.checkUserSetupStatus()
        }

        // Belt-and-braces recovery: if a previous OAuthCallbackActivity
        // already finished token exchange but the bus event was never
        // observed, the pending flag will still be set in SecureStorage.
        recoverPendingAuth()
    }

    override fun onResume() {
        super.onResume()
        // Same recovery check, but for the case where the fragment
        // was paused (e.g. user opened the browser) and the callback
        // activity finished while we were paused.
        if (recoverPendingAuth()) return

        // The user came back from the browser without finishing (pressed Back,
        // closed the tab, switched apps). The buttons used to stay disabled
        // with the spinner running forever, and the only way out was to kill
        // the app. If no callback is in flight, give them back.
        if (viewModel.awaitingBrowser &&
            AuthCallbackBus.events.value !is AuthCallbackEvent.Exchanging
        ) {
            viewModel.awaitingBrowser = false
            showLoading(false)
            showStatus(getString(R.string.login_not_finished), isError = false)
        }
    }

    /**
     * If the callback activity finished the exchange but nobody observed it,
     * consume the flag and continue. Returns true when it recovered.
     */
    private fun recoverPendingAuth(): Boolean {
        val secureStorage = secureStorageOrNull() ?: return false
        if (!secureStorage.getBoolean(PENDING_AUTH_SUCCESS_KEY, false)) return false
        Log.d(TAG, "Pending auth success flag detected — recovering")
        secureStorage.putBoolean(PENDING_AUTH_SUCCESS_KEY, false)
        viewModel.awaitingBrowser = false
        if (viewModel.isAuthenticated()) {
            viewModel.checkUserSetupStatus()
            return true
        }
        return false
    }

    private fun clearPendingAuthFlag() {
        secureStorageOrNull()?.putBoolean(PENDING_AUTH_SUCCESS_KEY, false)
    }

    /**
     * [SecureStorage] throws when the device can't provide encrypted storage.
     * That used to crash this screen on open; show an error instead.
     */
    private fun secureStorageOrNull(): SecureStorage? = try {
        SecureStorage(requireContext())
    } catch (e: Exception) {
        Log.e(TAG, "SecureStorage unavailable", e)
        showStatus(getString(R.string.login_storage_unavailable), isError = true)
        null
    }

    /**
     * Initiate the login process.
     *
     * @param provider Which MAL provider the user wants to log in with.
     *   Only affects the `prompt=login` hint; the actual authorization
     *   flow always uses the MAL endpoint, which can route to any
     *   provider.
     * @param forceLogin If true, MAL is told to re-show the login screen
     *   (useful when the user wants to switch accounts).
     */
    private fun initiateLogin(provider: OAuthProvider, forceLogin: Boolean = false) {
        val secureStorage = secureStorageOrNull() ?: return
        val codeVerifier = OAuthUtil.generateCodeVerifier()
        val state = OAuthUtil.generateState()
        secureStorage.putString(SecureStorage.CODE_VERIFIER_KEY, codeVerifier)
        secureStorage.putString(STATE_KEY, state)

        // MAL OAuth2 docs explicitly say only "plain" PKCE is supported
        // today. S256 would silently fail with an "invalid challenge"
        // error from MAL.
        val codeChallenge = OAuthUtil.generateCodeChallenge(codeVerifier, useS256 = false)
        val prompt = if (forceLogin) "login" else null
        val authUrl = OAuthUtil.buildAuthorizationUrl(
            codeChallenge = codeChallenge,
            state = state,
            useS256 = false,
            prompt = prompt
        )
        showStatus(getString(R.string.login_opening_browser, provider.displayName), isError = false)
        showLoading(true)
        // Bounce the user out to the system browser. Google / Apple /
        // Facebook / X all block WebView-based OAuth, so this is the
        // only path that works for all 5 providers. If the launch
        // fails (e.g. no browser installed), the launcher has already
        // posted a structured error to AuthCallbackBus which the
        // fragment observes above — so we just return here.
        val launched = OAuthLauncher.launch(requireContext(), authUrl)
        if (launched) {
            viewModel.awaitingBrowser = true
        } else {
            // The bus will deliver the error to the observer; we
            // just need to re-enable the buttons so the user can
            // retry once they install a browser.
            showLoading(false)
        }
    }

    /** Turn a callback error code into a sentence a person can act on. */
    private fun friendlyMessage(event: AuthCallbackEvent.Error): String = when (event.code) {
        "oauth_error" ->
            if (event.message.contains("access_denied")) getString(R.string.login_cancelled)
            else getString(R.string.login_generic_error, event.message.removePrefix("Provider error: "))
        "state_mismatch" -> getString(R.string.login_state_mismatch)
        "exchange_failed" -> getString(R.string.login_exchange_failed)
        "no_browser" -> getString(R.string.login_no_browser)
        "secure_storage_unavailable" -> getString(R.string.login_storage_unavailable)
        else -> getString(R.string.login_generic_error, event.code)
    }

    private fun showStatus(message: String, isError: Boolean) {
        val text = statusText ?: return
        text.text = message
        text.setTextColor(
            MaterialColors.getColor(
                text,
                if (isError) androidx.appcompat.R.attr.colorError
                else com.google.android.material.R.attr.colorOnSurfaceVariant
            )
        )
        text.visibility = View.VISIBLE
        // Announce changes for TalkBack users, who can't see the spinner.
        text.announceForAccessibility(message)
    }

    private fun navigateToNextScreen(isSetupCompleted: Boolean) {
        // Guard against navigating twice (e.g. the bus and the pending flag
        // both firing), which throws when we're no longer on this destination.
        val navController = findNavController()
        if (navController.currentDestination?.id != R.id.loginFragment) return
        if (isSetupCompleted) {
            navController.navigate(R.id.action_loginFragment_to_homeFragment)
        } else {
            navController.navigate(R.id.action_loginFragment_to_profileSetupFragment)
        }
    }

    private fun showLoading(isLoading: Boolean) {
        progressBar?.visibility = if (isLoading) View.VISIBLE else View.GONE
        // Hide the main button's label under the spinner so they don't overlap.
        loginButton?.text = if (isLoading) "" else getString(R.string.login_with_mal)
        loginButton?.isEnabled = !isLoading
        googleButton?.isEnabled = !isLoading
        appleButton?.isEnabled = !isLoading
        facebookButton?.isEnabled = !isLoading
        twitterButton?.isEnabled = !isLoading
        val alpha = if (isLoading) 0.4f else 1f
        googleButton?.alpha = alpha
        appleButton?.alpha = alpha
        facebookButton?.alpha = alpha
        twitterButton?.alpha = alpha
    }

    override fun onDestroyView() {
        super.onDestroyView()
        loginButton = null
        progressBar = null
        statusText = null
        googleButton = null
        appleButton = null
        facebookButton = null
        twitterButton = null
    }

    companion object {
        // SharedPreferences key for the OAuth state parameter. Kept here so
        // both this fragment and OAuthCallbackActivity agree on the same key.
        const val STATE_KEY = "oauth_state"
    }
}

/**
 * Which MAL identity provider the user wants to log in with. All
 * providers route through the same MAL authorization endpoint; the only
 * effect of this enum is to control the user-facing button label and
 * the `prompt=login` parameter that forces MAL to re-show the login
 * screen.
 */
enum class OAuthProvider(val displayName: String) {
    MAL("MyAnimeList"),
    GOOGLE("Google"),
    APPLE("Apple"),
    FACEBOOK("Facebook"),
    TWITTER("X")
}
