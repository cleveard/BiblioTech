package com.github.cleveard.bibliotech.booksource

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.os.Debug
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.navigation.NavDirections
import androidx.navigation.fragment.findNavController
import androidx.paging.PagingSource
import androidx.paging.PagingState
import androidx.preference.PreferenceManager
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.R
import com.github.cleveard.bibliotech.booksource.BookSource.QueryPagingSource
import com.github.cleveard.bibliotech.booksource.BookSource.BookSourceException
import com.github.cleveard.bibliotech.booksource.BookSource.LookupException
import com.github.cleveard.bibliotech.booksource.BookSource.InvalidSourceException
import com.github.cleveard.bibliotech.booksource.gb.GoogleBookLookup
import com.github.cleveard.bibliotech.booksource.ol.OpenLibraryBookLookup
import com.github.cleveard.bibliotech.db.BookAndAuthors
import com.github.cleveard.bibliotech.db.Bookshelf
import com.github.cleveard.bibliotech.db.SeriesEntity
import com.google.api.client.http.HttpResponseException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.net.SocketTimeoutException
import java.util.Calendar
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds


infix fun Int.or(other: BookCredentials.AccessType): Int = this or other.mask
infix fun Int.and(other: BookCredentials.AccessType): Int = this and other.mask

/**
 * Interface for handling credentials
 */
interface BookCredentials {
    enum class AccessType(val mask: Int) {
        /** Authorization is required for queries */
        QUERY(0x01),
        /** Authorization is required to get series */
        SERIES(0x02),
        /** Authorization is required to manage bookshelves */
        BOOKSHELVES(0x04),
        /** Authorization is required for all access */
        ALL_TYPES(0x07);

        infix fun or(other: AccessType): Int = this.mask or other.mask
        infix fun or(other: Int): Int = this.mask or other
        infix fun and(other: Int): Int = this.mask and other
        infix fun isSetIn(other: Int): Boolean = (this.mask and other) != 0
        infix fun isNotSetIn(other: Int): Boolean = (this.mask and other) == 0
    }

    /**
     * Authorize the credentials
     * @param helper Helper for authorizing the user
     * @return True if the credentials are authorized
     * Launch Activity for return value
     */
    suspend fun login(helper: AuthHelper): Boolean

    /**
     * Remove the credential authorization
     * @param revoke True to revoke access as well as logout
     * @return A Pair with the response code and response
     */
    suspend fun logout(helper: AuthHelper, revoke: Boolean): Pair<Int, String?>

    /**
     * Check Whether the credentials are authorized for the required access
     * @returns A bit mask of the access types currently authorized
     */
    val authorizedFor: Int

    /**
     * Exception attempting to authorize
     * @param msg A message for the error
     * @param cause An exception that caused the error
     */
    class AuthException(msg: String? = null, cause: Throwable? = null): Exception(msg, cause)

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

/**
 * The class that manages the online sources for book information
 * @param app The application object
 * The BookSourceManager creates only one object for each source for
 * the duration of the application.
 */
internal class BookSourceManager(app: Application) {

    init {
        // Add the sources we know about to the manager
        addAndOrderBookSources(app)
    }

    /** flag to know when we start the settings fragment */
    private var settingsFragStarted = false

    /**
     * Get the BookSource using the sourceId
     */
    operator fun get(id: String): BookSource? = sources.firstOrNull { it.sourceId == id }

    /**
     * Check Whether the credentials are authorized for the required access
     * @return Map from each enabled book source id to the access types authorized
     */
    fun authorizedFor(): Int = sources.fold(0.inv()) { acc, source -> acc and source.auth.authorizedFor }

    /**
     * Find books using the ISBN
     * @param helper The authentication helper for the application
     * @param isbn The ISBN to lookup
     * @param itemCount The maximum number of items to return in the first query
     * @return A QueryPagingSource for the books
     * The book sources are queried in order until a non-empty result is found.
     * The QueryPagingSource returns books only from that source.
     */
    suspend fun lookupISBN(helper: AuthHelper, isbn: String, itemCount: Long = 10): QueryPagingSource<BookAndAuthors, Any> {
        // Query all of the source
        return queryAllSources { lookupISBN(helper, isbn, itemCount) }
    }

    /**
     * Find books using the author and or title
     * @param helper The authentication helper for the application
     * @param author The author to search for. "" means don't search by author
     * @param title The title to search for. "" means don't search by title
     * @param itemCount The maximum number of items to return in the first query
     * @return A QueryPagingSource for the books
     * The book sources are queried in order until a non-empty result is found.
     * The QueryPagingSource returns books only from that source.
     */
    suspend fun lookupTitleAuthor(helper: AuthHelper, title: String, author: String, itemCount: Long = 10): QueryPagingSource<BookAndAuthors, Any> {
        // Query all of the source
        return queryAllSources { lookupTitleAuthor(helper, title, author, itemCount) }
    }

    /**
     * Find books using a query string
     * @param helper The authentication helper for the application
     * @param query The query to search for. Different source use different
     *              formats for advanced searches, so only use simple queries here.
     * @param itemCount The maximum number of items to return in the first query
     * @return A QueryPagingSource for the books
     * The book sources are queried in order until a non-empty result is found.
     * The QueryPagingSource returns books only from that source.
     */
    suspend fun lookupGeneral(helper: AuthHelper, query: String, itemCount: Long = 10): QueryPagingSource<BookAndAuthors, Any> {
        // Query all of the source
        return queryAllSources { lookupGeneral(helper, query, itemCount) }
    }

    /**
     * Find books using a lambda to execute the query
     * @return A QueryPagingSource for the books
     * The book sources are queried in order until a non-empty result is found.
     * The QueryPagingSource returns books only from that source.
     */
    private suspend fun queryAllSources(query: suspend BookSource.() -> QueryPagingSource<BookAndAuthors, Any>?): QueryPagingSource<BookAndAuthors, Any> {
        // Keep track of failures which we add to the exception if every source fails
        val causes = mutableListOf<Throwable>()
        // If we get an empty response, that is not a failure
        var emptyResponse: QueryPagingSource<BookAndAuthors, Any>? = null
        for (source in sources) {
            if (source.isEnabled) {
                try {
                    val result = source.query()
                    if (result != null) {
                        if (result.firstResult.itemCount > 0)
                            return result
                        if (emptyResponse == null)
                            emptyResponse = result
                    }
                } catch (e: BookSourceException) {
                    causes.add(e)
                }
            }
        }
        if (emptyResponse != null)
            return emptyResponse
        if (causes.isEmpty())
            throw LookupException("No sources enabled")
        else
            throw LookupException("Unknown error", causes)
    }

    /**
     * Get a series object from a book source
     * @param helper The authentication helper for the application
     * @param source The sourceId for the source to use.
     *                Use the sourceId associated with the book for the query
     * @param seriesId The ID on the book source for the series data
     */
    suspend fun getSeries(helper: AuthHelper, source: String?, seriesId: String): SeriesEntity? {
        // Get the series from the source
        return executeOnSource(source) { getSeries(helper, seriesId) }
    }

    /**
     * Get all bookshelves/lists from all book sources
     * @param helper The authentication helper for the application
     * Currently only works for Google books.
     * The idea is to have bookshelves/lists on all book sources for
     * each bookshelf in BiblioTech. The books from each source will
     * be managed in the list on the book's source.
     */
    suspend fun getBookShelves(helper: AuthHelper): List<Bookshelf>? {
        // Need to figure out how to integrate different
        // bookshelves and lists from different sources
        return sources.firstOrNull {
            it.sourceId == GoogleBookLookup.kSourceId
        }.let {
            if (it == null)
                throw InvalidSourceException("Bad source ID", GoogleBookLookup.kSourceId)
            if (!it.isEnabled)
                throw BookSource.SourceNotEnabledException("Source is not enabled", GoogleBookLookup.kSourceId)
            it.getBookShelves(helper)
        }
    }

    /**
     * Get bookshelf
     * @param helper The authentication helper for the application
     * @param source The sourceId for the source to use.
     *                Use the sourceId associated with the book for the query
     * @param bookshelfId The id of the bookshelf on the source
     */
    suspend fun getBookShelf(helper: AuthHelper, source: String?, bookshelfId: String): Bookshelf? {
        // Get the bookshelf from the source
        return executeOnSource(source) { getBookShelf(helper, bookshelfId) }
    }

    /**
     * Get map of volumes on a bookshelf
     * @param helper The authentication helper for the application
     * @param source The sourceId for the source to use.
     *                Use the sourceId associated with the book for the query
     * @param bookshelfId The id of the bookshelf on the book source
     * This is used to merge changes in BiblioTech and changes on the book sources
     */
    suspend fun getBookshelfBooksMap(helper: AuthHelper, source: String?, bookshelfId: String): Map<String, BookAndAuthors> {
        // Get the bookshelf books map from the source
        return executeOnSource(source) { getBookshelfBooksMap(helper, bookshelfId) }
    }

    /**
     * Add a volume to a bookshelf
     * @param helper The authentication helper for the application
     * @param source The sourceId for the source to use.
     *                Use the sourceId associated with the book for the query
     * @param bookshelfId The ID of the bookshelf on the book source
     * @param volumeId The ID of the volume on the book source.
     *                 The bookshelf and volume must be on the same book source
     */
    suspend fun addVolumeToShelf(helper: AuthHelper, source: String?, bookshelfId: String, volumeId: String): Boolean {
        // Add the volume to the bookshelf on the source
        return executeOnSource(source) { addVolumeToShelf(helper, bookshelfId, volumeId) }
    }

    /**
     * Delete a volume from a bookshelf
     * @param helper The authentication helper for the application
     * @param source The sourceId for the source to use.
     *                Use the sourceId associated with the book for the query
     * @param bookshelfId The ID of the bookshelf on the book source
     * @param volumeId The ID of the volume on the book source.
     *                 The bookshelf and volume must be on the same book source
     */
    suspend fun deleteVolumeFromShelf(helper: AuthHelper, source: String?, bookshelfId: String, volumeId: String): Boolean {
        // Delete the volume from the bookshelf on the source
        return executeOnSource(source) { deleteVolumeFromShelf(helper, bookshelfId, volumeId) }
    }

    /**
     * Get a volume from a book source
     * @param helper The authentication helper for the application
     * @param source The sourceId for the source to use.
     *                Use the sourceId associated with the book for the query
     * @param volumeId The ID of the volume on the book source.
     */
    suspend fun getVolume(helper: AuthHelper, source: String?, volumeId: String): BookAndAuthors? {
        // Get a volume from the source
        return executeOnSource(source) { getVolume(helper, volumeId) }
    }

    /**
     * Execute an action for a source
     * @param source The id of the source
     * @return The return value of the action
     */
    private suspend fun <T> executeOnSource(source: String?, action: suspend BookSource.() -> T): T {
        // Find the book source
        return sources.firstOrNull {
            it.sourceId == source
        }.let {
            // If we didn't fine it, throw an exception
            if (it == null)
                throw InvalidSourceException("Bad source ID", source)
            if (!it.isEnabled)
                throw BookSource.SourceNotEnabledException("Source is not enabled", it.sourceId)
            // Execute the action on the book source and return the result
            it.action()
        }
    }

    companion object {
        /** The list or known sources */
        val sources: List<BookSource>
            field = mutableListOf<BookSource>()
        const val kLoginResult = "LOGIN_RESULT"
        const val kBookSourceKey = "book_source_order"
        private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
            if (sharedPreferences != null && key == kBookSourceKey)
                orderSources(sharedPreferences)
        }

        /**
         * Add the book source and order them from preferences
         */
        private fun addAndOrderBookSources(app: Application) {
            if (sources.isEmpty()) {
                val preferences = PreferenceManager.getDefaultSharedPreferences(app)
                sources.add(GoogleBookLookup(app))
                sources.add(OpenLibraryBookLookup(app))
                preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
                orderSources(preferences)
            }
        }

        fun orderSources(sharedPreference: SharedPreferences) {
            sharedPreference.getString(kBookSourceKey, null)?.let { pref ->
                val order = Json.decodeFromString<List<String>>(pref)
                var newOrder = order.size
                val sortMap = mutableMapOf<String, Int>()
                sources.forEach { source ->
                    sortMap[source.sourceId] = order.indexOfFirst { it == source.sourceId }.let {
                        if (it < 0)
                            newOrder++
                        else
                            it
                    }
                }
                sources.sortBy { sortMap[it.sourceId]!! }
            }
        }
    }
}

/**
 * Abstract class for BookSource
 * The main reason this is abstract and not an interface, is because
 * of the way kotlin handles nested classes in subclasses versus implementations
 * @param supportsAccess The access types supported by the book source
 */
internal abstract class BookSource(val supportsAccess: Int) {

    /**
     * Base class for exceptions thrown when a book source operation fails
     */
    open class BookSourceException(message: String?, causes: List<Throwable>? = null): Exception(message, causes?.getOrNull(0))

    /**
     * Exception thrown when a book query fails
     */
    @Suppress("CanBeParameter")
    class LookupException(message: String?, val causes: List<Throwable>? = null) : BookSourceException(message, causes)

    /**
     * Exception thrown when the source parameter is invalid
     */
    class SourceNotEnabledException(message: String?, val source: String?): BookSourceException(message)

    /**
     * Exception thrown when the source parameter is invalid
     */
    class InvalidSourceException(message: String?, val source: String?): BookSourceException(message)

    /**
     * PagingSource for queries from a book source
     * @param firstResult The result of the first page query
     */
    abstract class QueryPagingSource<T: S, S: Any>(val firstResult: LookupResult<T>) : PagingSource<Long, S>() {
        /**
         * Result of a query
         * @param list List of books in the first page returned by the query
         * @param itemCount Total number of items returned by the query
         */
        data class LookupResult<T>(val list: List<T>, val itemCount: Int)

        // Method used to query additional pages from the book source
        abstract suspend fun runQuery(index: Long, loadSize: Long): LookupResult<T>?

        /**
         * Load a page from the query
         * @param params The params for the load
         * @return The result of the load
         */
        override suspend fun load(params: LoadParams<Long>): LoadResult<Long, S> {
            // Get the page size and index we want to load
            val loadSize = params.loadSize.toLong()
            val index = params.key?:0
            var itemCount: Int

            val result = try {
                // query book source to get the list
                val query = runQuery(index, loadSize)
                itemCount = query?.itemCount?: firstResult.itemCount
                query?.list?: emptyList()
            } catch (e: Exception) {
                // Return an error if we got one
                return LoadResult.Error(e)
            }

            // Calculate the next page key. Add the number of books we loaded to the current page index
            // If the result is null, or empty, or we get to the number of books, set the key to null
            // which means that we are at the end of the pages
            val nextKey = if (result.isEmpty() || index + result.size >= itemCount) null else index + result.size
            // Return the loaded books
            return LoadResult.Page(
                data = result,
                prevKey = null,
                nextKey = nextKey
            )
        }

        /** @inheritDoc */
        override fun getRefreshKey(state: PagingState<Long, S>): Long? {
            return state.anchorPosition?.toLong()
        }

        /** @inheritDoc */
        override val jumpingSupported: Boolean
            get() = true
    }

    /**
     * Class to handle rate limits for a source
     * @param maxRequests The maximum number of request allow for a period
     * @param period The period in milliseconds for maxRequests
     * @param slowThresh factor of requests where we start slowing the traffic
     */
    inner class RateLimit(
        /** Maximum number of requests allowed */
        val maxRequests: Int,
        /** Period that maxRequests requests are allowed */
        val period: Long,
        /** Factor of period we used to throttle requests */
        slowThresh: Double
    ) {
        // A deque of request times we use to calculate the
        // number of request for the previous period from now
        private val requests: ArrayDeque<Long> = ArrayDeque(maxRequests)
        // The number of requests needed to slow traffic
        private val delayThreshold: Int = (slowThresh * maxRequests).roundToInt()

        /**
         * Delay to prevent the rate limit from being exceeded
         * @param added Time to add to delay because we got a rate limit error
         */
        suspend fun delayRequest(added: Long = 0L) {
            do {
                // Calculate how long to delay this request
                val delayTime = synchronized(this) {
                    val now = Calendar.getInstance().timeInMillis
                    // Remove requests before the previous period
                    while (now - (requests.firstOrNull() ?: now) > period)
                        requests.removeFirst()
                    // If we are still below the delayThreshold, then don't delay
                    if (requests.size < delayThreshold)
                        return
                    // The delay time is the time needed to
                    added + (period - (now - requests.first())) / (maxRequests - requests.size)
                }
                if (delayTime > 0L) {
                    delay(delayTime.milliseconds)
                }
                // Continue to delay until don't exceed the maxRequests
            } while (requests.size >= maxRequests - 1)
        }

        /**
         * Rate limit and execute a request
         * @param callback A lambda that runs the request
         * @return The return value of callback
         */
        suspend fun <T> execute(callback: suspend () -> T): T {
            var addedDelay = 0L
            // Switch to an IO thread
            return withContext(Dispatchers.IO) {
                var result: T
                // If we are debugging, breakpoints may interfere with socket timeouts
                var timeouts = if (!Debug.isDebuggerConnected()) 0 else 3
                while (true) {
                    // Delay the request if needed
                    delayRequest(addedDelay)
                    // Make sure the coroutine is not canceled
                    ensureActive()
                    try {
                        // Add the request
                        synchronized(this@RateLimit) {
                            requests.addLast(Calendar.getInstance().timeInMillis)
                        }
                        // Run the request
                        result = callback()
                        break
                    } catch (e: SocketTimeoutException) {
                        // Allow for a couple of timeouts while debugging
                        if (--timeouts < 0)
                            throw e
                    } catch (e: HttpResponseException) {
                        // If this isn't a too many requests exception then rethrow it
                        if (e.statusCode != 429)
                            throw e
                        // Throw in some extra delay
                        addedDelay = 2000L
                    }
                }
                result
            }
        }
    }

    /**
     * Class to handle backoff for queries
     * @param baseBackoff The backoff for the first retry
     * @param exponent The exponential factor for second and subsequent retries
     * @param maxRetries The maximum number of retries
     * @param maxDelay The maximum total delay for retries
     */
    class ExponentialBackoffWithJitter(
        val baseBackoff: Int = 1000,
        val exponent: Int = 2,
        val maxRetries: Int = 5,
        val maxDelay: Int = 30000
    ) {
        /** Number of attempts we have made */
        var attempts = 0
            private set
        /** The total we have delayed */
        var totalDelay = 0
            private set
        // The current max backoff
        private var maxBackoff: Int = baseBackoff

        /**
         * Reset the backoff for a new request
         */
        fun reset() {
            attempts = 0
            totalDelay = 0
            maxBackoff = baseBackoff
        }

        /**
         * Wait to retry a request
         */
        suspend fun backoff(): Boolean {
            // Return false if we have exceeded the number of retries or delay
            if (attempts >= maxRetries || totalDelay >= maxDelay)
                return false
            // One more attempt
            ++attempts
            // Exponentially increase the backoff
            if (attempts > 1)
                maxBackoff *= exponent
            // Add jitter, limited to total delay is not exceeded
            val backoff = Random.nextInt(maxBackoff / exponent, maxBackoff).coerceAtMost(maxDelay - totalDelay)
            // Track the total delay
            totalDelay += backoff
            // Delay next request
            delay(backoff.toLong().milliseconds)
            // Let caller know to make the request
            return true
        }
    }

    /**
     * The id for the source
     * This string is put in each book to identify the source of the data
     */
    abstract val sourceId: String

    /**
     * Flag to enable or disable a book source
     */
    abstract var isEnabled: Boolean

    /**
     * The current credentials for the source
     */
    abstract val auth: BookCredentials

    /**
     * Find books using the ISBN
     * @param helper The authentication helper for the application
     * @param isbn The ISBN to lookup
     * @param itemCount The maximum number of items to return in the first query
     * @return A QueryPagingSource for the books
     */
    abstract suspend fun lookupISBN(helper: AuthHelper, isbn: String, itemCount: Long = 10): QueryPagingSource<BookAndAuthors, Any>?

    /**
     * Find books using the author and or title
     * @param helper The authentication helper for the application
     * @param author The author to search for. "" means don't search by author
     * @param title The title to search for. "" means don't search by title
     * @param itemCount The maximum number of items to return in the first query
     * @return A QueryPagingSource for the books
     */
    abstract suspend fun lookupTitleAuthor(helper: AuthHelper, title: String, author: String, itemCount: Long = 10): QueryPagingSource<BookAndAuthors, Any>?

    /**
     * Find books using a query string
     * @param helper The authentication helper for the application
     * @param query The query to search for. Different source use different
     *              formats for advanced searches, so only use simple queries here.
     * @param itemCount The maximum number of items to return in the first query
     * @return A QueryPagingSource for the books
     * The book sources are queried in order until a non-empty result is found.
     * The QueryPagingSource returns books only from that source.
     */
    abstract suspend fun lookupGeneral(helper: AuthHelper, query: String, itemCount: Long = 10): QueryPagingSource<BookAndAuthors, Any>?

    /**
     * Get a series object from a book source
     * @param helper The authentication helper for the application
     * @param seriesId The ID on the book source for the series data
     */
    abstract suspend fun getSeries(helper: AuthHelper, seriesId: String): SeriesEntity?

    /**
     * Get all bookshelves/lists from all book sources
     * @param helper The authentication helper for the application
     * Currently only works for Google books.
     * The idea is to have bookshelves/lists on all book sources for
     * each bookshelf in BiblioTech. The books from each source will
     * be managed in the list on the book's source.
     */
    abstract suspend fun getBookShelves(helper: AuthHelper): List<Bookshelf>?

    /**
     * Get bookshelf
     * @param helper The authentication helper for the application
     * @param bookshelfId The id of the bookshelf on the source
     */
    abstract suspend fun getBookShelf(helper: AuthHelper, bookshelfId: String): Bookshelf?

    /**
     * Get map of volumes on a bookshelf
     * @param helper The authentication helper for the application
     * @param bookshelfId The id of the bookshelf on the book source
     * This is used to merge changes in BiblioTech and changes on the book sources
     */
    abstract suspend fun getBookshelfBooksMap(helper: AuthHelper, bookshelfId: String): Map<String, BookAndAuthors>

    /**
     * Add a volume to a bookshelf
     * @param helper The authentication helper for the application
     * @param bookshelfId The ID of the bookshelf on the book source
     * @param volumeId The ID of the volume on the book source.
     *                 The bookshelf and volume must be on the same book source
     */
    abstract suspend fun addVolumeToShelf(helper: AuthHelper, bookshelfId: String, volumeId: String): Boolean

    /**
     * Delete a volume from a bookshelf
     * @param helper The authentication helper for the application
     * @param bookshelfId The ID of the bookshelf on the book source
     * @param volumeId The ID of the volume on the book source.
     *                 The bookshelf and volume must be on the same book source
     */
    abstract suspend fun deleteVolumeFromShelf(helper: AuthHelper, bookshelfId: String, volumeId: String): Boolean

    /**
     * Get a volume from a book source
     * @param helper The authentication helper for the application
     * @param volumeId The ID of the volume on the book source.
     */
    abstract suspend fun getVolume(helper: AuthHelper, volumeId: String): BookAndAuthors?
}