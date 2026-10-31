package com.github.cleveard.bibliotech.gb

import android.content.Context
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.BuildConfig
import com.github.cleveard.bibliotech.utils.OAuth
import net.openid.appauth.*

/**
 * Class to handle OAuth for Google books
 * @param context A context in the application
 */
class GoogleBooksOAuth(context: Context): OAuth(
    context.applicationContext,
    "https://accounts.google.com/o/oauth2/v2/auth",
    "https://oauth2.googleapis.com/token",
    "https://oauth2.googleapis.com/revoke",
    BuildConfig.GOOGLE_BOOKS_OAUTH_ID,
    "${BuildConfig.GOOGLE_BOOKS_REDIRECT_SCHEME}:/oauth2redirect/}",
    "googleBooksAuthState"
) {
    /**
     * Set the scope of the OAuth to Google books
     */
    override fun AuthorizationRequest.Builder.setupRequest() {
        setScope("https://www.googleapis.com/auth/books")
    }
}
