package com.github.cleveard.bibliotech.utils

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.net.toUri
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.R
import com.github.cleveard.bibliotech.booksource.BookCredentials
import com.google.api.client.http.HttpResponseException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationService
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Scanner
import kotlin.coroutines.resume

/**
 * Class to manage OAuth to a service
 * @param context The application context for the app
 * @param authEndpoint URL used to obtain authorization
 * @param tokenEndpoint URL used to get an authorization token
 * @param revokeEndpoint URL used to revoke access to the service
 * @param clientId ID to identify the application to the service
 * @param redirectUri URL where the service will redirect after the request is done
 * @param preferenceKey The name of the preference key used to store the AuthState
 */
abstract class OAuth(
    val context: Context,
    authEndpoint: String,
    tokenEndpoint: String,
    private val revokeEndpoint: String?,
    private val clientId: String,
    private val redirectUri: String,
    preferenceKey: String
): BookCredentials<String> {
    // Coder/Decoder for the AuthState
    private val tokenKey = EncryptedPreferences.stringKey(preferenceKey)
    // Lazy creation of encrypted preferences
    private val Context.persist: EncryptedPreferences by EncryptedPreferences.create(
    "encrypted_data_preferences",
    "google_books_keyset",
    "android-keystore://google_books_oauth_key",
    ReplaceFileCorruptionHandler { emptyPreferences() })
    // Authorization configuration
    private val authConfig = AuthorizationServiceConfiguration(
        authEndpoint.toUri(),
        tokenEndpoint.toUri())
    // The object used to request authorizatio through OAuth
    private var authService: AuthorizationService = AuthorizationService(context)
    // The last saved authorization state
    private var authState: AuthState = runBlocking {
        try {
            AuthState.jsonDeserialize(context.applicationContext.persist.get(tokenKey)!!)
        } catch (_: Exception) {
            // Create an unauthorized AuthState
            AuthState(authConfig)
        }
    }
    /** The last authorization exception */
    val authorizationException: AuthorizationException?
        get() = authState.authorizationException
    /** Indicates whether the AuthState is authorized */
    override val isAuthorized: Boolean
        get() = authState.isAuthorized

    /**
     * Exception attempting to authorize
     * @param msg A message for the error
     * @param cause An exception that caused the error
     */
    class AuthException(msg: String? = null, cause: Throwable? = null): Exception(msg, cause)

    /**
     * Method to set up a request
     */
    protected abstract fun AuthorizationRequest.Builder.setupRequest()

    /**
     *  Log into the service
     */
    override suspend fun login(helper: AuthHelper): Boolean {
        return login {
            helper.launchActivity(it)
        }
    }

    /**
     * Log in to service using a launcher
     * @param launcher Lambda that runs an intent to send a request
     * @return True If the login was successful
     */
    private suspend fun login(launcher: suspend (Intent) -> Intent?): Boolean {
        // Only log in if we aren't authorized
        if (!authState.isAuthorized) {
            // Build the request for authorization
            val req = AuthorizationRequest.Builder(
                authConfig,
                clientId,
                ResponseTypeValues.CODE,
                redirectUri.toUri()
            )
                .also { it.setupRequest() }
                .build()

            // Get the intent for the request
            val intent = authService.getAuthorizationRequestIntent(req)
            // Run the intent and get the result
            val result = launcher(intent)
            if (result != null) {
                // Get the response from the result
                val resp = AuthorizationResponse.fromIntent(result)
                // Get any exception from the result
                val ex = AuthorizationException.fromIntent(result)
                // Update the AuthState with the response and exception
                authState.update(resp, ex)
                // Save the current AuthState in the encrypted preferences
                save()
                if (resp != null) {
                    // Get the token from the response
                    suspendCancellableCoroutine { resume ->
                        authService.performTokenRequest(
                            resp.createTokenExchangeRequest()
                        ) { response, ex ->
                            // Update the AuthState with the token and exception
                            authState.update(response, ex)
                            resume.resume(Unit)
                        }
                    }
                    // Save the current AuthState
                    save()
                }
            }
        }

        // Return success or failure
        return authState.isAuthorized
    }

    /**
     * Logout from Google books
     * @param revoke Set to true to revoke access as well as logout
     * @return Pair of response code and response message for revoking the current access token
     */
    override suspend fun logout(helper: AuthHelper, revoke: Boolean): Pair<Int, String?> {
        // Return value if already logged out
        var responseCode = Pair<Int, String?>(HttpURLConnection.HTTP_OK, null)
        if (authState.isAuthorized) {
            // Let's revoke the token. If we don't have an endpoint
            // to revoke the token, then don't try to revoke it.
            revokeEndpoint?.let {endPoint ->
                // Switch to an IO thread
                responseCode = if (revoke) {
                    withContext(Dispatchers.IO) {
                        // The connection to revoke the token
                        var connection: HttpURLConnection? = null
                        try {
                            // Build the URI for the revoke request
                            // ${endPoint}?token=${accessToken}
                            // and convert it to a URL
                            val url = URI(
                                endPoint.toUri()
                                    .buildUpon()
                                    .appendQueryParameter("token", authState.accessToken)
                                    .build()
                                    .toString()
                            ).toURL()
                            // Open the connection to the URL
                            connection = url.openConnection() as HttpURLConnection
                            // Set the content type
                            connection.addRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                            // Make this a POST request
                            connection.requestMethod = "POST"
                            // Get the response, use errorStream if there was an error
                            val input = if (connection.responseCode >= HttpURLConnection.HTTP_BAD_REQUEST)
                                connection.errorStream
                            else
                                connection.inputStream
                            // Read the response into a single string
                            val response = Scanner(input, StandardCharsets.UTF_8.name())
                                .useDelimiter("\\A").let {
                                    if (it.hasNext())
                                        it.next()
                                    else
                                        ""
                                }
                            // Return the result
                            Pair(connection.responseCode, response)
                        } catch (_: MalformedURLException) {
                            // Return an error
                            Pair(0, null)
                        } catch (_: IOException) {
                            // Return an error
                            Pair(0, null)
                        } finally {
                            // Disconnect the connection
                            connection?.disconnect()
                        }
                    }
                } else
                    Pair(HttpURLConnection.HTTP_OK, null)
            }
            // Save an unauthorised authState into the encrypted store
            authState = AuthState(authConfig)
            save()
        }

        // Return the response
        return responseCode
    }

    /**
     * Get the token string and execute an action
     * @param action Lambda to execute the action with the token string
     * @return The return value of action
     */
    @Throws(AuthException::class)
    override suspend fun <T> execute(action: suspend (token:String?) -> T): T {
        val result = suspendCancellableCoroutine {
            // Get the token, refresh if needed
            authState.performActionWithFreshTokens(authService) { token, id, ex ->
                it.resume(Triple(token, id, ex))
            }
        }
        // Save the current AuthState
        save()
        // If we got an exception, then pass it on
        if (result.third != null)
            throw AuthException("Not authorized", result.third)
        try {
            // Run the action with the token
            return action(result.first)
        } catch (e: HttpResponseException) {
            // If we got an unauthorized exception, the let the caller know
            if (e.statusCode == HttpURLConnection. HTTP_UNAUTHORIZED)
                throw AuthException("Request is unauthorized", e)
            // Otherwise pass the response on
            throw e
        }
    }

    /**
     * Save an AuthState
     * @param state The AuthState to save. Defaults to current state
     * @return The state that was saved
     */
    private suspend fun save(state: AuthState = authState): AuthState {
        context.persist.edit {
            // Serialize the state to a json string and put it in the preferences
            it.put(tokenKey, state.jsonSerializeString())
        }
        return state
    }

    companion object {
        /**
         * Utility to show a Toast with an authorization error message
         */
        fun toastAuthError(context: Context) {
            Toast.makeText(context, R.string.auth_error, Toast.LENGTH_LONG)
                .show()
        }
    }
}
