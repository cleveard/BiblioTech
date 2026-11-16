package com.github.cleveard.bibliotech.ui.widget

import android.app.Activity
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import androidx.core.view.MenuProvider
import com.github.cleveard.bibliotech.AuthHelper
import com.github.cleveard.bibliotech.R
import com.github.cleveard.bibliotech.booksource.BookSourceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Menu provider for logging into and out of Google Books
 * and for revoking access to Google Books
 * @param activity The fragment activity
 * @param lookup The BookSourceManager
 * @param scope The view model scope for the fragment
 */
internal open class LoginMenuProvider(private val activity: Activity, val lookup: BookSourceManager, private val scope: CoroutineScope): MenuProvider {
    /** @inheritDoc */
    override fun onPrepareMenu(menu: Menu) {
        // Are we logged in
        val loggedIn = lookup.authorizedFor() != 0
        // Set the logout menu item title depending on whether we are logged in or not
        menu.findItem(R.id.action_logout)?.let {
            it.title = if (loggedIn)
                activity.resources.getString(R.string.logout)
            else
                activity.resources.getString(R.string.login)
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
                (activity as? AuthHelper)?.let { helper ->
                    scope.launch {
                        // If we are logged in log out, otherwise log in
                        if (lookup.authorizedFor() != 0) {
                            BookSourceManager.sources.forEach { it.auth.logout(helper, menuItem.itemId == R.id.action_revoke) }
                        } else {
                            BookSourceManager.sources.forEach { it.auth.login(helper) }
                        }
                    }
                }
            }
            else -> return false
        }
        return true
    }
}