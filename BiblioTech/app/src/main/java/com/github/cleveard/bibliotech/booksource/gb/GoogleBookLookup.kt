package com.github.cleveard.bibliotech.booksource.gb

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
import com.github.cleveard.bibliotech.utils.OAuth
import com.github.cleveard.bibliotech.booksource.applicationNameAndVersion
import com.github.cleveard.bibliotech.booksource.BookSource
import com.github.cleveard.bibliotech.gb.GoogleBooksOAuth
import com.google.api.client.extensions.android.json.AndroidJsonFactory
import com.google.api.client.googleapis.json.GoogleJsonResponseException
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.services.books.v1.BooksRequestInitializer
import com.google.api.services.books.v1.model.Bookshelf
import com.google.api.services.books.v1.model.Bookshelves
import com.google.api.services.books.v1.model.Volume
import com.google.api.services.books.v1.model.Volumes
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.time.Instant
import java.util.Date
import com.google.api.services.books.v1.Books as BooksService

/**
 * Class used to query books on books.google.com
 * Constructor is private because all methods are in the companion object
 */
internal class GoogleBookLookup(private val application: Application): BookSource(
    BookCredentials.AccessType.ALL_TYPES.mask
) {

    /** Credentials for Google books */
    override val auth: OAuth = GoogleBooksOAuth(application.applicationContext)
    /** Source ID for Google books */
    override val sourceId: String = kSourceId
    /** Listener for source enabled preference */
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPreferences, key ->
        if (sharedPreferences != null && key == kEnabledKey)
            isEnabled = sharedPreferences.getBoolean(key, true)
    }
    /** Book source enabled flag */
    override var isEnabled: Boolean = PreferenceManager.getDefaultSharedPreferences(application).let {
        it.registerOnSharedPreferenceChangeListener(preferenceListener)
        it.getBoolean(kEnabledKey, true)
    }
    /** Exponential Backoff for Google books */
    private val backoff = ExponentialBackoffWithJitter()
    /** Rate limiter for Google books */
    private val rateLimit: RateLimit = RateLimit(100, 60000L, .25)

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

    init {
        // Build the Google books access object
        buildService(application)
    }

    @Suppress("ConstPropertyName")
    companion object {
        /** The source id for Google books */
        const val kSourceId = "books.google.com"
        /** Format of a query by ISBN for Google books */
        private const val kISBNParameter = "isbn:%s"
        // Google books stopped returning volumes when intitle or inauthor
        // was used in a query. Search for the author and title
        // by including the strings in the query without intitle or inauthor
        // Revert this if the bug gets fixed
        /** Format of query by title on Google books */
        private const val kTitleParameter = "%s"
        // private const val kTitleParameter = "intitle:"\"%s\""
        /** Format of query by author on Google books */
        private const val kAuthorParameter = "%s"
        // private const val kAuthorParameter = "inauthor:"\"%s\"
        /** Label in Google books volumes reply */
        private const val kBooksVolumes = "books#volumes"
        /** Label in Google books volume reply */
        private const val kBooksVolume = "books#volume"
        /** Label in Google books bookshelves reply */
        private const val kBooksBookshelves = "books#bookshelves"
        /** Label in Google books bookshelf reply */
        private const val kBooksBookshelf = "books#bookshelf"
        /** String in Google books to identify ISBN 13 numbers */
        private const val kISBN_13 = "ISBN_13"
        /** String in Google books to identify ISBN 10 numbers */
        private const val kISBN_10 = "ISBN_10"
        private const val kEnabledKey = "google_books_enabled"
        /**
         * This array is used to find a suitable image for the small thumbnail
         * We check each link in order until we find one that we can download
         */
        private val kSmallThumb = arrayOf<(Volume.VolumeInfo.ImageLinks) -> String?>(
            { it.thumbnail },
            { it.smallThumbnail }
        )
        /**
         * This array is used to find a suitable image for the large thumbnail
         * We check each link in order until we find one that we can download
         */
        private val kThumb = arrayOf<(Volume.VolumeInfo.ImageLinks) -> String?>(
            { it.large },
            { it.medium },
            { it.small },
            { it.thumbnail },
            { it.extraLarge },
            { it.smallThumbnail }
        )

        /** The book service object */
        private lateinit var service: BooksService

        /**
         * Build the book access object for Google books
         */
        private fun buildService(app: Application) {
            // Only build one service
            if (!::service.isInitialized) {
                // Get the application name and version
                val name = app.applicationNameAndVersion().let { "${it.name}/${it.version}" }
                // Build the service
                service = BooksService.Builder(NetHttpTransport(), AndroidJsonFactory(), null)
                    // Set the api key used to access Google books in the service
                    .setBooksRequestInitializer(BooksRequestInitializer(BuildConfig.GOOGLE_BOOKS_API_KEY))
                    // Set the application name in the service
                    .setApplicationName(name)
                    // Build it
                    .build()
            }
        }
    }

    /**
     * Login to google books
     * @param helper The authentication helper
     */
    suspend fun login(helper: AuthHelper): Boolean = auth.login(helper)

    /**
     * Logout of Google books
     * @param helper The authentication helper
     * @param revoke Set to true to revoke access as well as logout
     * @return A Pair with the response code and response
     */
    suspend fun logout(helper: AuthHelper, revoke: Boolean): Pair<Int, String?> = auth.logout(helper, revoke).also {
        if (it.first != HttpURLConnection.HTTP_OK) {
            // On error log to logcat and show a message to the user
            Log.e("BiblioTech OAuth", "Access token revoke failed ${it.first} - ${it.second}")
            Toast.makeText(application, application.getString(R.string.revoke_failed, it.first, it.second), Toast.LENGTH_LONG)
                .show()
        }
    }

    /**
     * Execute an action on Google books
     * @param helper The authentication helper
     * @param action Lambda makes a request using the token in the argument
     */
    private suspend fun <T> execute(helper: AuthHelper, action: suspend (String?) -> T): T {
        // If we are authorized then try the action
        if (auth.authorizedFor != 0) {
            try {
                // Execute the action on Google books
                return rateLimit.execute {
                    auth.execute { action(it) }
                }
            } catch (_: BookCredentials.AuthException) {
                // Authorization exception, log this device out of Google books
                logout(helper, false)
            }
        }

        // We shouldn't be logged in at this point. Try to log in again
        // Throw an exception if we can't log in
        if (!login(helper))
            throw BookCredentials.AuthException("Token refresh failed", auth.authorizationException)
        // Retry the action after we are logged in
        return rateLimit.execute {
            auth.execute { action(it) }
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
        return execute(helper) {
            // Get the series object
            service.series().get(mutableListOf(seriesId)).apply { oauthToken = it }.execute()
        }?.let {
            // If we got a non-empty list, return the first object
            val list = it.series
            if (list.isEmpty())
                null
            else
                SeriesEntity(0L, kSourceId, list[0].seriesId, list[0].title, 0)
        }
    }

    /** @inheritDoc */
    override suspend fun getBookShelves(helper: AuthHelper): List<com.github.cleveard.bibliotech.db.Bookshelf>? {
        val shelves = execute(helper) {
            // Get the bookshelves
            service.Mylibrary().bookshelves().list().apply {
                this.prettyPrint = true
                oauthToken = it
            }.execute()
        }
        // Map the Google books response to BiblioTech database objects
        return mapResponse(shelves)
    }

    /** @inheritDoc */
    override suspend fun getBookShelf(helper: AuthHelper, bookshelfId: String): com.github.cleveard.bibliotech.db.Bookshelf? {
        return execute(helper) { token ->
            // Get the bookshelf
            service.Mylibrary().bookshelves().get(bookshelfId).apply {
                this.oauthToken = token
            }.execute()
        }?.let { shelf ->
            // Map to BiblioTech database object
            mapShelf(shelf)
        }
    }

    /** @inheritDoc */
    override suspend fun getBookshelfBooksMap(helper: AuthHelper, bookshelfId: String): Map<String, BookAndAuthors> {
        // Make the return map
        val map = mutableMapOf<String, BookAndAuthors>()
        // Start at the beginning of the volumes
        var startIndex = 0L
        // Loop through all of the pages
        while (true) {
            // Get the next page
            execute(helper) { token ->
                service.Mylibrary().bookshelves().volumes().list(bookshelfId).apply {
                    this.oauthToken = token
                    this.startIndex = startIndex
                    this.maxResults = 100L      // Get volumes 100 at a time
                }.execute()
            }?.let { volumes ->
                // If Google doesn't return anything or the right thing assume we are done
                if (volumes.kind != kBooksVolumes)
                    return@let null
                volumes.items?.let { items ->
                    // Convert each volume to BookAndAuthors and add it to the map
                    items.forEach {volume ->
                        // Convert the book
                        mapVolume(volume).let { book ->
                            // Ignore volumes with null volumeId
                            book.book.volumeId.let { map[it] = book }
                        }
                    }
                    // Skip to the next page
                    startIndex += volumes.items.size
                    // Are we at the end of the totalItems
                    if (startIndex >= volumes.totalItems)
                        return@let null   // Yes done
                }
            } ?: break
        }
        // Return the map
        return map
    }

    /** @inheritDoc */
    override suspend fun addVolumeToShelf(helper: AuthHelper, bookshelfId: String, volumeId: String): Boolean {
        return execute(helper) { token ->
            // Add the volume to the bookshelf
            service.Mylibrary().bookshelves().addVolume(bookshelfId, volumeId).apply {
                this.oauthToken = token
            }.execute()
        }?.let {
            true
        } ?: false
    }

    /** @inheritDoc */
    override suspend fun deleteVolumeFromShelf(helper: AuthHelper, bookshelfId: String, volumeId: String): Boolean {
        return execute(helper) { token ->
            // Delete the volume from the bookshelf
            service.Mylibrary().bookshelves().removeVolume(bookshelfId, volumeId).apply {
                this.oauthToken = token
            }.execute()
        }?.let {
            true
        } ?: false
    }

    /** @inheritDoc */
    override suspend fun getVolume(helper: AuthHelper, volumeId: String): BookAndAuthors? {
        // Get the volume
        return execute(helper) {
            service.volumes().get(volumeId).execute()
        }?.let {
            // Map it to a BiblioTech database object
            mapVolume(it)
        }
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
                "${String.format(kTitleParameter, trimTitle)} ${String.format(kAuthorParameter, trimAuthor)}"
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
     * @param thumbs The list of possible thumbnail value names in proper order
     * @return The thumbnail URL or ""
     * We search for the URL using the names in thumbs and return the first one found
     */
    private fun getThumbnail(info: Volume.VolumeInfo, thumbs: Array<(Volume.VolumeInfo.ImageLinks) -> String?>) : String {
        // Return "" if there aren't any image links
        val links = info.imageLinks?: return ""
        for (thumb in thumbs) {
            val link = thumb(links)
            // Return the link if we find it
            if (!link.isNullOrEmpty())
                return link
        }
        return ""
    }

    /**
     * Get the ISBN from the array of identifiers
     * @param identifiers The array of identifiers
     * @return The ISBN, or null if there isn't one
     */
    @Throws(Exception::class)
    private fun findISBNs(identifiers: List<Volume.VolumeInfo.IndustryIdentifiers>): ArrayList<IsbnEntity> {
        // Return array of ISBN-10 and ISBN-13 numbers
        return identifiers.asSequence()
            .filter { it.type == kISBN_13 || it.type == kISBN_10 }
            .mapTo(ArrayList()) {
                IsbnEntity(0, it.identifier)
            }
    }

    /**
     * Map a Volume to a BookAndAuthors object
     * @param volume The volume object
     * @return The data from the JSON object in a BookAndAuthors object
     */
    @Throws(LookupException::class)
    private fun mapVolume(volume: Volume): BookAndAuthors {
        // Make sure the object is formatted properly
        val info = volume.volumeInfo
        val kind = volume.kind
        if (kind != kBooksVolume) throw LookupException(
            "Invalid Response"
        )

        // Get the categories
        val categories = ArrayList<CategoryEntity>()
        info.categories?.filter { !it.isNullOrEmpty() }?.mapTo(categories) { CategoryEntity(0, it) }
        // Put the main category at the top of the list, if it isn't there
        val cat = info.mainCategory?: ""
        val catIndex = categories.indexOfFirst { it.category == cat }
        if (catIndex > 0) {
            val tmp = categories[catIndex]
            for (i in catIndex downTo 1) {
                categories[i] = categories[i - 1]
            }
            categories[0] = tmp
        }

        var seriesOrder: Int? = null
        val series = volume.volumeInfo.seriesInfo?.volumeSeries?.let {
            if (it.isEmpty()) {
                null
            } else {
                seriesOrder = it[0].orderNumber
                SeriesEntity(0L, kSourceId, it[0].seriesId, "", 0)
            }
        }

        // Return the book object
        return BookAndAuthors(
            book = BookEntity(
                id = 0,
                volumeId = volume.id,
                sourceId = sourceId,
                title = info.title?: "",
                subTitle = info.subtitle?: "",
                description = info.description?: "",
                pageCount = info.pageCount?: 0,
                bookCount = 1,
                linkUrl = info.infoLink?: "",
                rating = info.averageRating?: 0.0,
                seriesId = null,
                seriesOrder = seriesOrder,
                added = Date(0),
                modified = Date(0),
                smallThumb = getThumbnail(info, kSmallThumb),
                largeThumb = getThumbnail(info, kThumb),
                flags = BookEntity.SERIES
            ),
            series = series,
            authors = info.authors?.filter { !it.isNullOrEmpty() }?.map { AuthorEntity(0, it) }?: emptyList(),
            categories = categories,
            tags = ArrayList(),
            isbns = info.industryIdentifiers?.let { findISBNs(it) } ?: emptyList()
        )
    }

    /**
     * Map a volumes query response to a LookupResult
     * @param volumes The query response converted to a volumes object
     */
    @Throws(LookupException::class)
    private fun mapResponse(volumes: Volumes): QueryPagingSource.LookupResult<BookAndAuthors>? {
        // Do we have a list of books
        if (volumes.kind == kBooksVolumes) {
            // Get the array of books from the object
            val items = volumes.items?: return null
            val count = items.size
            // If count is 0, then nothing left to do
            if (count == 0)
                return null
            // Return the result
            return QueryPagingSource.LookupResult(
                // Map the Volume to BookAndAuthors
                items.map { mapVolume(it) },
                volumes.totalItems
            )
        }
        throw LookupException("Invalid Response")
    }

    /**
     * Map a bookshelf to Bookshelf object
     */
    private fun mapShelf(shelf: Bookshelf): com.github.cleveard.bibliotech.db.Bookshelf? {
        // Make sure it is the right kind of response
        return if (shelf.kind != kBooksBookshelf)
            null
        else
            // return the Bookshelf object. We must have the shelf id and title
            Bookshelf(
                id = 0L,
                bookshelfSourceId = kSourceId,
                bookshelfId = shelf.id?.toString()?: return null,
                title = shelf.title?: return null,
                description = shelf.description,
                selfLink = shelf.selfLink,
                modified = shelf.updated?.let { Instant.parse(it).toEpochMilli() }?: -1L,
                booksModified = shelf.volumesLastUpdated?.let { Instant.parse(it).toEpochMilli() }?: -1L,
                booksLastUpdate = 0L
            )
    }

    /**
     * Map a volumes query response to a list of bookshelves
     * @param shelves The query response converted to a Bookshelves object
     * @return List of BookshelfEntity or null if the list is empty
     */
    @Throws(LookupException::class)
    private fun mapResponse(shelves: Bookshelves): List<com.github.cleveard.bibliotech.db.Bookshelf>? {
        // Do we have a list of books
        if (shelves.kind == kBooksBookshelves) {
            // Get the array of books from the object. Only handle custom shelves
            val items = shelves.items?.filter {shelf -> shelf.id?.let { it >= 1000 } == true } ?: return null
            val count = items.size
            // If count is 0, then nothing left to do
            if (count == 0)
                return null
            // Return the result
            return items.mapNotNull { mapShelf(it) }.let {
                it.ifEmpty { null }
            }
        }
        throw LookupException("Invalid Response")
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
                val volumes: Volumes = execute(helper) {
                    service.volumes().list(query).apply {
                        prettyPrint = true
                        startIndex = page
                        maxResults = (itemCount * (backoff.maxRetries - backoff.attempts) + backoff.maxRetries - 1) / backoff.maxRetries
                        oauthToken = it
                    }.execute()
                }
                // Parse the json object
                return mapResponse(volumes)
            } catch (e: GoogleJsonResponseException) {
                // If the error code isn't 503, and we have backed off all we are able to
                // then throw an exception to indicate failure
                if (e.statusCode != 503 || !backoff.backoff())
                    throw LookupException("Unknown Error ${e.statusCode} $e", listOf(e))
            } catch (e: MalformedURLException) {
                // Throw an exception if we formed a bad URL
                throw LookupException("Bad URL: $query: $e", listOf(e))
            } catch (e: Exception) {
                // Pass on other exceptions
                throw LookupException("Unknown Error $e", listOf(e))
            }
        }
    }
}