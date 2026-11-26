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
import io.ktor.util.date.GMTDate
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.Calendar

/**
 * Open library authentication
 * Open library doesn't require authentication to read data
 * We use the ktor cooking plugin for authentication.
 */
class OpenLibraryAuth(val context: Context): BookCredentials {
    val cookieStore = OpenLibraryCookieStore()
    lateinit var ktorClient: HttpClient
    private val tokenKey = EncryptedPreferences.stringKey("open_library_cookies")
    private val userUrlKey = EncryptedPreferences.stringKey("open_library_user_url")
    private val s3AccessKey = EncryptedPreferences.stringKey("open_library_s3_access")
    private val s3SecretKey = EncryptedPreferences.stringKey("open_library_s3_secret")
    val Context.cookies: EncryptedPreferences by EncryptedPreferences.create(
        "open_library_cookie_store",
        "open_library_keyset",
        "android-keystore://open_library_auth_key",
        ReplaceFileCorruptionHandler { emptyPreferences() }
    )

    override suspend fun login(helper: AuthHelper): Boolean {
        return true
    }

    override suspend fun logout(helper: AuthHelper, revoke: Boolean): Pair<Int, String?> {
        return Pair(200, "")
    }

    override val authorizedFor: Int
        get() = if (cookieStore.isAuthorized())
            BookCredentials.AccessType.ALL_TYPES.mask
        else
            BookCredentials.AccessType.QUERY or BookCredentials.AccessType.SERIES

    inner class OpenLibraryCookieStore: CookiesStorage {
        private var cookieList: List<Cookie> = emptyList()
        val serializer = ListSerializer(Cookie.serializer())
        private val mutex = Mutex()

        init {
            MainScope().launch {
                mutex.withLock {
                    cookieList = context.cookies.get(tokenKey)?.let { deserializeCookies(it) }.orEmpty()
                }
            }
        }

        val authorizedCookie: Cookie? = cookieList.firstOrNull {
            it.isSessionCookie() && it.isNotExpired()
        }

        fun isAuthorized() : Boolean =  authorizedCookie != null

        override suspend fun get(requestUrl: Url): List<Cookie> = mutex.withLock {
            cookieList.filter { it.matches(requestUrl) }
        }

        override suspend fun addCookie(requestUrl: Url, cookie: Cookie):Unit = mutex.withLock {
            val domain = cookie.domain ?: requestUrl.host
            val key = "cookies_$domain"

            // Remove old cookie with same name and path if it exists
            val list = cookieList.toMutableList()
            if (cookie.isSessionCookie())
                list.removeAll { it.isSessionCookie() }
            list.removeAll { it.name == cookie.name && it.path == cookie.path }
            list.add(cookie)
            cookieList = list

            // Serialize and save encrypted
            context.cookies.edit {
                it.put(tokenKey, serializeCookies(cookieList))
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
    }

    companion object {
        fun Cookie.isSessionCookie(): Boolean = name.startsWith("/people/")
        fun Cookie.isNotExpired(): Boolean = expires.let { it != null && it > (GMTDate(null)) }
    }
}
