package com.github.cleveard.bibliotech.ui.widget

import android.app.Activity
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import androidx.core.view.MenuProvider
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.R
import com.github.cleveard.bibliotech.booksource.BookCredentials
import com.github.cleveard.bibliotech.booksource.BookSourceManager
import com.github.cleveard.bibliotech.booksource.gb.GoogleBookLookup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Menu provider for logging into and out of Google Books
 * and for revoking access to Google Books
 * @param activity The fragment activity
 * @param lookup The BookSourceManager
 * @param scope The view model scope for the fragment
 */
internal open class LoginMenuProvider(private val activity: Activity, lookup: BookSourceManager, private val scope: CoroutineScope): MenuProvider {
    // Get the credentials for Google books
    private val auth: BookCredentials<*>? = lookup[GoogleBookLookup.kSourceId]?.auth

    /** @inheritDoc */
    override fun onPrepareMenu(menu: Menu) {
        // Are we logged in
        val loggedIn = auth?.isAuthorized == true
        // Set the logout menu item title depending on whether we are logged in or not
        menu.findItem(R.id.action_logout)?.let {
            it.title = if (loggedIn)
                activity.resources.getString(R.string.logout)
            else
                activity.resources.getString(R.string.login)
            // Only enable if Google books is a book source
            it.isEnabled = auth != null
        }
        // Disable the revoke menu item if we aren't logged in
        menu.findItem(R.id.action_revoke)?.isEnabled = loggedIn
    }

    /** @inheritDoc */
    override fun onCreateMenu(menu: Menu, menuInflater: MenuInflater) {
        // Inflate the menu
        menuInflater.inflate(R.menu.login_options, menu)
        if (android.os.Build.VERSION.SDK_INT >= 28)
            menu.setGroupDividerEnabled(true)
    }

    /** @inheritDoc */
    override fun onMenuItemSelected(menuItem: MenuItem): Boolean {
        when (menuItem.itemId) {
            R.id.action_logout,
            R.id.action_revoke -> {
                auth?.let { credentials ->
                    (activity as? AuthHelper)?.let { helper ->
                        scope.launch {
                            // If we are logged in log out, otherwise log in
                            if (credentials.isAuthorized)
                                credentials.logout(helper, menuItem.itemId == R.id.action_revoke)
                            else
                                credentials.login(helper)
                        }
                    }
                }
            }
            else -> return false
        }
        return true
    }
}