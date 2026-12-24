package com.shilapi.xcertplay.update

import java.io.IOException
import java.net.URL
import java.net.URLConnection

/**
 * The lookup worked and found no release newer than the installed build. A download that meets this
 * reports "up to date"; it is told apart by type, never by comparing a translated message.
 */
internal class NoNewerReleaseException : IOException("No newer release")

internal object UpdateReleaseLookup {
    fun latest(
        installedVersion: String,
        userAgent: String,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
        updatesAvailable: Boolean = UpdateClient.UPDATES_AVAILABLE,
    ): UpdateRelease? {
        if (!updatesAvailable) return null
        val json = UpdateClient.fetchText(
            UpdateClient.RELEASES_URL,
            "application/vnd.github+json",
            userAgent,
            openConnection,
            updatesAvailable = updatesAvailable,
        )
        val release = UpdateCatalog.parse(json) ?: return null
        return release.takeIf { UpdateVersion.isNewer(it.tagName, installedVersion) }
    }
}
