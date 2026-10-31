package com.github.cleveard.bibliotech.booksource

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Class to hold an application name and version.
 * @param name The application name
 * @param version The application version
 * Used to build user-agent strings for book sources
 */
data class ApplicationNameAndVersion (
    val name: String,
    val version: String
)

/**
 * Get the application name and version for a Context
 * @receiver A context from the application
 * @return The application name and version
 */
fun Context.applicationNameAndVersion(): ApplicationNameAndVersion {
    val packageManager = packageManager
    val packageName = packageName

    // 1. Get Application Name
    val appName = try {
        val appInfo = packageManager.getApplicationInfo(packageName, 0)
        packageManager.getApplicationLabel(appInfo).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        "Unknown"
    }

    // 2. Get Version Name
    val versionName = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(0)
            ).versionName
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName
        } ?: "Unknown"
    } catch (e: PackageManager.NameNotFoundException) {
        "Unknown"
    }

    return ApplicationNameAndVersion(appName, versionName)
}