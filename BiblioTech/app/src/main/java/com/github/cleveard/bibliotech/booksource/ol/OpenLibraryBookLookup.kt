package com.github.cleveard.bibliotech.booksource.ol

import android.app.Application
import android.content.SharedPreferences
import android.util.Log
import android.widget.Toast
import androidx.paging.PagingState
import androidx.preference.PreferenceManager
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.BuildConfig
import com.github.cleveard.bibliotech.R
import com.github.cleveard.bibliotech.booksource.BookCredentials
import com.github.cleveard.bibliotech.db.*
import com.github.cleveard.bibliotech.booksource.applicationNameAndVersion
import com.github.cleveard.bibliotech.booksource.BookSource
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.UserAgent
import io.ktor.client.plugins.cookies.HttpCookies
import io.ktor.client.request.get
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.Date

/**
 * Class used to query books on openlibrary.org
 * Constructor is private because all methods are in the companion object
 */
internal class OpenLibraryBookLookup(private val application: Application): BookSource(
    BookCredentials.AccessType.QUERY or BookCredentials.AccessType.SERIES
) {
    override val auth = OpenLibraryAuth(application.applicationContext)
    /** The book service object */
    private val ktorClient: HttpClient = createClient(application, auth)

    /** Source ID for Open Library books */
    override val sourceId: String = kSourceId
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
        if (sharedPreferences != null && key == kEnabledKey)
            isEnabled = sharedPreferences.getBoolean(key, true)
    }
    /** Book source enabled flag */
    override var isEnabled: Boolean = PreferenceManager.getDefaultSharedPreferences(application).let {
        it.registerOnSharedPreferenceChangeListener(preferenceListener)
        it.getBoolean(kEnabledKey, true)
    }
    /** Exponential Backoff for Open Library books */
    private val backoff = ExponentialBackoffWithJitter()
    /** Rate limiter for Open Library books */
    private val rateLimit: RateLimit = RateLimit(3, 1000L, .67)

    /**
     * PagingSource for queries from books.google.com
     * @param query The base query to books.google.com
     * @param firstResult The result of the query for the first page
     */
    private inner class BookQueryPagingSource(
        private val helper: AuthHelper,
        private val query: String,
        firstResult: LookupResult<BookAndAuthors>):
        QueryPagingSource<BookAndAuthors, Any>(firstResult)
    {
        /**
         * Run a query for volumes
         * @param index The index of the first result returned
         * @param loadSize The number of items to return
         * @return The result of the load
         */
        override suspend fun runQuery(
            index: Long,
            loadSize: Long
        ): LookupResult<BookAndAuthors>? {
            val result = if (index == 0L && firstResult.list.isNotEmpty() && firstResult.itemCount != 0) {
                // The first time we ask for page 0, return the list we already loaded
                firstResult
            } else {
                generalLookup(helper, query, index, loadSize)
            }

            // Set a temporary id for the books to be their position in the stream
            result?.list?.forEachIndexed { i, b ->
                b.book.id = (index + i)
            }

            return result
        }

        /** @inheritDoc */
        override fun getRefreshKey(state: PagingState<Long, Any>): Long? {
            return state.anchorPosition?.toLong()
        }

        /** @inheritDoc */
        override val jumpingSupported: Boolean
            get() = true
    }

    @Suppress("ConstPropertyName")
    companion object {
        /** The source id for Open Library books */
        const val kSourceId = "openlibrary.org"
        /** Format of a query by ISBN for Open Library books */
        private const val kISBNParameter = "ISBN:%s"
        /** Format of query by title on Open Library books */
        private const val kTitleParameter = "title:\"%s\""
        /** Format of query by author on Open Library books */
        private const val kAuthorParameter = "author:\"%s\""
        /** The fields we want returned from a book search */
        private const val kBookSearchFields: String = 
            "key," +
            "title," +
            "subtitle," +
            "isbn," +
            "author_name," +
            "subject," +
            "number_of_pages_median," +
            "series_key," +
            "series_name," +
            "series_position," +
            "ratings_average," +
            "cover_i," +
            "description," +
            "genre_name," +
            "subgenre_name"
        private const val kEndPoint: String = "https://openlibrary.org"
        private fun userUrl(userId: String): String = "$kEndPoint/people/$userId"
        private fun thumbnailUrl(id: String, size: String): String = "https://covers.openlibrary.org/b/ID/$id-$size.jpg"
        private const val kSmallThumb = "S"
        private const val kThumb = "M"
        private const val kEnabledKey = "open_library_enabled"

        /**
         * Build the book access object for Open Library books
         */
        private fun createClient(app: Application, auth: OpenLibraryAuth): HttpClient {
            // Get the application name and version
            val userAgent = app.applicationNameAndVersion().let { "${it.name} ${BuildConfig.OPEN_LIBRARY_EMAIL_ADDRESS}" }
            // Build the service
            /** The client used for open library requests */
            return HttpClient(CIO) {
                install(UserAgent) {
                    agent = userAgent
                }
                install(HttpCookies) {
                    storage = auth.cookieStore
                }
                install(ContentNegotiation) {
                    json(Json {
                        ignoreUnknownKeys = true
                        isLenient = true
                    })
                }
                expectSuccess = true
                useDefaultTransformers = true
            }.also {
                auth.ktorClient = it
            }
        }
    }

    /**
     * Login to Open Library books
     * @param helper The authentication helper
     */
    suspend fun login(helper: AuthHelper): Boolean = auth.login(helper)

    /**
     * Logout of Open Library books
     * @param helper The authentication helper
     * @param revoke Set to true to revoke access as well as logout
     * @return A Pair with the response code and response
     */
    suspend fun logout(helper: AuthHelper, revoke: Boolean): Pair<Int, String?> = auth.logout(helper, revoke).also {
        if (it.first != HttpStatusCode.OK.value) {
            // On error log to logcat and show a message to the user
            Log.e("BiblioTech OAuth", "Access token revoke failed ${it.first} - ${it.second}")
            Toast.makeText(application, application.getString(R.string.revoke_failed, it.first, it.second), Toast.LENGTH_LONG)
                .show()
        }
    }

    /**
     * Execute an action on Open Library books
     * @param helper The authentication helper
     * @param action Lambda makes a request using the token in the argument
     */
    private suspend fun <T> execute(helper: AuthHelper, action: suspend () -> T): T {
        // If we are authorized then try the action
        if (auth.authorizedFor != 0) {
            try {
                // Execute the action on Open Library books
                return rateLimit.execute {
                    action()
                }
            } catch (e: ClientRequestException) {
                // Pass other errors up the stack
                if (e.response.status != HttpStatusCode.Unauthorized)
                    throw e
                // Authorization exception, log this device out of Open Library books
                logout(helper, false)
            }
        }

        // We shouldn't be logged in at this point. Try to log in again
        // Throw an exception if we can't log in
        if (!login(helper))
            throw BookCredentials.AuthException("Token refresh failed")
        // Retry the action after we are logged in
        return rateLimit.execute {
            action()
        }
    }

    /** @inheritDoc */
    override suspend fun lookupISBN(helper: AuthHelper, isbn: String, itemCount: Long): QueryPagingSource<BookAndAuthors, Any>? {
        return queryForPaging(helper, String.format(kISBNParameter, isbn), itemCount)
    }

    /** @inheritDoc */
    override suspend fun lookupTitleAuthor(helper: AuthHelper, title: String, author: String, itemCount: Long): QueryPagingSource<BookAndAuthors, Any>? {
        return queryForPaging(helper, getTitleAuthorQuery(title, author), itemCount)
    }

    /** @inheritDoc */
    override suspend fun lookupGeneral(helper: AuthHelper, query: String, itemCount: Long): QueryPagingSource<BookAndAuthors, Any>? {
        return queryForPaging(helper, query, itemCount)
    }

    /** @inheritDoc */
    override suspend fun getSeries(helper: AuthHelper, seriesId: String): SeriesEntity? {
        return null
        //execute(helper) {
        //    // Get the series object
        //}.let {
        //    // If we got a non-empty list, return the first object
        //    val list = it.series
        //    if (list.isEmpty())
        //        null
        //    else
        //        SeriesEntity(0L, list[0].seriesId, list[0].title, 0)
        //}
    }

    /** @inheritDoc */
    override suspend fun getBookShelves(helper: AuthHelper): List<Bookshelf>? {
        //val shelves = execute(helper) {
        //    // Get the bookshelves
        //}
        // Map the Open Library books response to BiblioTech database objects
        return null //mapResponse(shelves)
    }

    /** @inheritDoc */
    override suspend fun getBookShelf(helper: AuthHelper, bookshelfId: String): Bookshelf? {
        return null
        //execute(helper) {
        //    // Get the bookshelf
        //}?.let { shelf ->
        //    // Map to BiblioTech database object
        //    mapShelf(shelf)
        //}
    }

    /** @inheritDoc */
    override suspend fun getBookshelfBooksMap(helper: AuthHelper, bookshelfId: String): Map<String, BookAndAuthors> {
        // Make the return map
        val map = mutableMapOf<String, BookAndAuthors>()
        //// Start at the beginning of the volumes
        //var startIndex = 0L
        //// Loop through all of the pages
        //while (true) {
        //    // Get the next page
        //    execute(helper) {
        //   }.let { volumes ->
        //       // If Open Library doesn't return anything or the right thing assume we are done
        //       if (volumes.kind != kBooksVolumes)
        //            return@let null
        //        volumes.items?.let { items ->
        //            // Convert each volume to BookAndAuthors and add it to the map
        //            items.forEach {volume ->
        //                // Convert the book
        //                mapVolume(volume).let { book ->
        //                    // Ignore volumes with null volumeId
        //                    book.book.volumeId?.let { map[it] = book }
        //                    book.book.volumeId?.let { map[it] = book }
        //                }
        //            }
        //            // Skip to the next page
        //            startIndex += volumes.items.size
        //            // Are we at the end of the totalItems
        //            if (startIndex >= volumes.totalItems)
        //                return@let null   // Yes done
        //        }
        //    } ?: break
        //}
        // Return the map
        return map
    }

    /** @inheritDoc */
    override suspend fun addVolumeToShelf(helper: AuthHelper, bookshelfId: String, volumeId: String): Boolean {
        return false
        //execute(helper) {
        //    // Add the volume to the bookshelf
        //}?.let {
        //    true
        //} ?: false
    }

    /** @inheritDoc */
    override suspend fun deleteVolumeFromShelf(helper: AuthHelper, bookshelfId: String, volumeId: String): Boolean {
        return false
        //execute(helper) {
        //    // Delete the volume from the bookshelf
        //}?.let {
        //    true
        //} ?: false
    }

    /** @inheritDoc */
    override suspend fun getVolume(helper: AuthHelper, volumeId: String): BookAndAuthors? {
        // Get the volume
        return null
        //execute(helper) {
        //}?.let {
        //    // Map it to a BiblioTech database object
        //    mapVolume(it)
        //}
    }

    /**
     * Get search terms for title and author lookup
     * @param title The title to search for
     * @param author The author to search for
     * @return The query search terms
     */
    private fun getTitleAuthorQuery(title: String, author: String): String {
        val trimTitle = title.trim()
        val trimAuthor = author.trim()
        return if (trimTitle.isNotEmpty()) {
            if (trimAuthor.isNotEmpty())
                "${String.format(kTitleParameter, trimTitle)} AND ${String.format(kAuthorParameter, trimAuthor)}"
            else
                String.format(kTitleParameter, trimTitle)
        } else if (trimAuthor.isNotEmpty())
            String.format(kAuthorParameter, trimAuthor)
        else
            ""
    }

    /**
     * Lookup books using a general query
     * @param helper The credentials helper to log into book sources
     * @param query The query
     * @param index The index of the result page to return
     * @param pageCount The number of results to return
     * @return The LookupResult for the query, or null
     */
    @Throws(LookupException::class)
    private suspend fun generalLookup(
        helper: AuthHelper,
        query: String,
        index: Long = 0,
        pageCount: Long = 10
    ): QueryPagingSource.LookupResult<BookAndAuthors>? {
        return queryBooks(helper, query, index, pageCount.coerceAtMost(40L))
    }

    /**
     * Get a thumbnail link from a JSON object
     * @param info The volume info object
     * @param thumb "S", "M", or "L" for the small, medium or large cover image
     * @return The thumbnail URL or ""
     * We search for the URL using the names in thumbs and return the first one found
     */
    private fun getThumbnail(info: SearchVolume, thumb: String) : String {
        return info.cover_i?.let { thumbnailUrl(it, thumb) }?: ""
    }

    /**
     * Map a Volume to a BookAndAuthors object
     * @param volume The volume object
     * @return The data from the JSON object in a BookAndAuthors object
     */
    @Throws(LookupException::class)
    private fun mapVolume(volume: SearchVolume): BookAndAuthors {
        // Get the categories
        val categories = mutableListOf<CategoryEntity>()
        volume.subject.filter { it.isNotEmpty() }.mapTo(categories) { CategoryEntity(0, it) }

        val seriesOrder: Int? = null
        val series = if (volume.series_position > 0 && volume.series_name != null && volume.series_key != null)
            SeriesEntity(0L, kSourceId, volume.series_key, volume.series_name, 0)
        else
            null

        // Return the book object
        return BookAndAuthors(
            book = BookEntity(
                id = 0,
                volumeId = volume.key,
                sourceId = sourceId,
                title = volume.title,
                subTitle = volume.subtitle?: "",
                description = volume.description?: "",
                pageCount = volume.number_of_pages_median,
                bookCount = 1,
                linkUrl = volume.key.let { "$kEndPoint${volume.key}" },
                rating = volume.ratings_average,
                seriesId = null,
                seriesOrder = seriesOrder,
                added = Date(0),
                modified = Date(0),
                smallThumb = getThumbnail(volume, kSmallThumb),
                largeThumb = getThumbnail(volume, kThumb),
                flags = BookEntity.SERIES
            ),
            series = series,
            authors = volume.author_name.filter { it.isNotEmpty() }.map { AuthorEntity(0, it) },
            categories = categories,
            tags = emptyList(),
            isbns = volume.isbn.map { IsbnEntity(0L, it) }
        )
    }

    /**
     * Map a volumes query response to a LookupResult
     * @param volumes The query response converted to a volumes object
     */
    @Throws(LookupException::class)
    private fun mapResponse(volumes: SearchVolumes): QueryPagingSource.LookupResult<BookAndAuthors>? {
        // Get the array of books from the object
        val items = volumes.docs
        val count = items.size
        // If count is 0, then nothing left to do
        if (count == 0)
            return null
        // Return the result
        return QueryPagingSource.LookupResult(
            // Map the Volume to BookAndAuthors
            items.map { mapVolume(it) },
            volumes.num_found?: 0
        )
    }

    /**
     * Map a bookshelf to Bookshelf object
     */
    private fun mapShelf(shelf: BookList): Bookshelf {
        // return the Bookshelf object. We must have the shelf id and title
        return Bookshelf(
            id = 0L,
            bookshelfSourceId = kSourceId,
            bookshelfId = "0",//shelf.url,
            title = shelf.name,
            description = "",
            selfLink = "$kEndPoint/${shelf.url}",
            modified = shelf.last_update.let { Instant.parse(it).toEpochMilli() },
            booksModified = shelf.last_update.let { Instant.parse(it).toEpochMilli() },
            booksLastUpdate = 0L
        )
    }

    /**
     * Map a volumes query response to a list of bookshelves
     * @param shelves The query response converted to a Bookshelves object
     * @return List of BookshelfEntity or null if the list is empty
     */
    @Throws(LookupException::class)
    private fun mapResponse(shelves: BookLists): List<Bookshelf>? {
        // Get the array of books from the object. Only handle custom shelves
        val items = shelves.entries?: return null
        val count = items.size
        // If count is 0, then nothing left to do
        if (count == 0)
            return null
        // Return the result
        return items.map { mapShelf(it) }.let {
            it.ifEmpty { null }
        }
    }

    /**
     * Run a query and return a QueryPagingSource object for the result
     */
    private suspend fun queryForPaging(helper: AuthHelper, query: String, itemCount: Long): QueryPagingSource<BookAndAuthors, Any>? {
        // Run the query
        return queryBooks(helper, query, itemCount = itemCount)?.let {
            // Return null if itemCount is 0 or the first list is empty
            if (it.itemCount <= 0 || it.list.isEmpty())
                null
            else
                BookQueryPagingSource(helper, query, it)
        }
    }
    
    /**
     * Run a query and return a result
     * @param helper The authorization helper
     * @param query The query to run
     * @param page The index in the query results to return
     * @param itemCount The number of items to return in the query
     */
    @Throws(LookupException::class)
    private suspend fun queryBooks(
        helper: AuthHelper,
        query: String,
        page: Long = 0,
        itemCount: Long = 10
    ) : QueryPagingSource.LookupResult<BookAndAuthors>? {
        backoff.reset()

        while (true) {
            try {
                // Try to run the query
                val volumes: SearchVolumes? = execute(helper) {
                    ktorClient.get("$kEndPoint/search.json") {
                        url {
                            parameters.append("q", query)
                            parameters.append("offset", page.toString())
                            parameters.append("limit", itemCount.toString())
                            parameters.append(
                                "fields",
                                kBookSearchFields
                            )
                        }
                    }.body()
                }
                // Parse the json object
                return volumes?.let { mapResponse(it) }
            } catch (e: ResponseException) {
                // If the error code isn't 503, and we have backed off all we are able to
                // then throw an exception to indicate failure
                if (e.response.status != HttpStatusCode.OK || !backoff.backoff())
                    throw LookupException("Unknown Error ${e.response.status} $e", listOf(e))
            //} catch (e: MalformedURLException) {
            //    // Throw an exception if we formed a bad URL
            //    throw LookupException("Bad URL: $query: $e", listOf(e))
            } catch (e: Exception) {
                // Pass on other exceptions
                throw LookupException("Unknown Error $e", listOf(e))
            }
        }
    }

    @Suppress("PropertyName")
    @Serializable
    private data class SearchVolumes(
        val num_found: Int? = null,
        val offset: Int? = null,
        val docs: List<SearchVolume> = emptyList()
    )

    @Suppress("PropertyName")
    @Serializable
    private data class SearchVolume(
        val key: String = "",
        val title: String = "",
        val subtitle: String? = null,
        val description: String? = null,
        val isbn: List<String> = emptyList(),
        val author_name: List<String> = emptyList(),
        // This is kind of like categories, but there are usually many of them
        val subject: List<String> = emptyList(),
        val number_of_pages_median: Int = 0,
        // I am not convinced that the series information is ever present
        val series_key: String? = null,
        val series_name: String? = null,
        val series_position: Int = 0,
        val ratings_average: Double = 0.0,
        val cover_i: String? = null,
        // I am not convinced that the genre or subgenre information is ever present
        val genre_name: String? = null,
        val subgenre_name: String? = null
    )

    @Serializable
    private data class BookLists(
        val entries: List<BookList>?
    )

    @Suppress("PropertyName")
    @Serializable
    private data class BookList(
        val url: String = "",
        val name: String = "",
        val last_update: String = "",
        val edition_count: Int = 0
    )
}
