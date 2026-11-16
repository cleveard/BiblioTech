package com.github.cleveard.bibliotech.booksource.ol

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.emptyPreferences
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.booksource.BookCredentials
import com.github.cleveard.bibliotech.utils.EncryptedPreferences
import io.ktor.client.HttpClient
import io.ktor.client.plugins.cookies.CookiesStorage
import io.ktor.client.plugins.cookies.matches
import io.ktor.http.Cookie
import io.ktor.http.Url
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/**
 * Open library authentication
 * Open library doesn't require authentication to read data
 * We use the ktor cooking plugin for authentication.
 */
class OpenLibraryAuth(context: Context): BookCredentials {
    val cookieStore = OpenLibraryCookieStore(context)
    lateinit var ktorClient: HttpClient

    override suspend fun login(helper: AuthHelper): Boolean {
        return true
    }

    override suspend fun logout(helper: AuthHelper, revoke: Boolean): Pair<Int, String?> {
        return Pair(200, "")
    }

    override val authorizedFor: Int
        get() = BookCredentials.AccessType.QUERY or BookCredentials.AccessType.SERIES
}

class OpenLibraryCookieStore(val context: Context): CookiesStorage {
    private val tokenKey = EncryptedPreferences.stringKey("open_library_cookies")
    val Context.cookies: EncryptedPreferences by EncryptedPreferences.create(
        "open_library_cookie_store",
        "open_library_keyset",
        "android-keystore://open_library_auth_key",
        ReplaceFileCorruptionHandler { emptyPreferences() }
    )
    val serializer = ListSerializer(Cookie.serializer())
    private val mutex = Mutex()

    override suspend fun get(requestUrl: Url): List<Cookie> = mutex.withLock {
        val allCookies =  context.cookies.get(tokenKey) ?: return emptyList()

        // Deserialize stored string back into a List<Cookie>
        deserializeCookies(allCookies)
            .filter { cookie -> cookie.matches(requestUrl) }
    }

    override suspend fun addCookie(requestUrl: Url, cookie: Cookie):Unit = mutex.withLock {
        val domain = cookie.domain ?: requestUrl.host
        val key = "cookies_$domain"

        val existingCookies = context.cookies.get(tokenKey)
            ?.let { deserializeCookies(it).toMutableList() }
            .orEmpty()
            .toMutableList()

        // Remove old cookie with same name and path if it exists
        existingCookies.removeAll { it.name == cookie.name && it.path == cookie.path }
        existingCookies.add(cookie)

        // Serialize and save encrypted
        context.cookies.edit {
            it.put(tokenKey, serializeCookies(existingCookies))
        }
    }

    override fun close() {
        // Close resources if needed
    }

    private fun serializeCookies(cookies: List<Cookie>): String {
        // Implement custom serialization (e.g., JSON via kotlinx.serialization)
        return Json.encodeToString(serializer, cookies)
    }

    private fun deserializeCookies(raw: String): List<Cookie> {
        // Implement custom deserialization
        return Json.decodeFromString(serializer, raw)
    }

    //private fun Cookie.matches(requestUrl: Url): Boolean {
    //    // Match domain and path rules per RFC 6265
    //    return true
    //}
}
