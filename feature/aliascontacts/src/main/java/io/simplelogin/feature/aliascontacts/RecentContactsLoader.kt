package io.simplelogin.feature.aliascontacts

import io.simplelogin.core.common.PAGE_SIZE
import io.simplelogin.core.model.Result
import io.simplelogin.core.model.api.ActivityAction
import io.simplelogin.core.model.api.Alias
import io.simplelogin.core.model.api.AliasActivity
import io.simplelogin.core.model.api.ApiError
import io.simplelogin.core.model.api.Contact
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** A contact with the time of its latest email activity (forward, reply, block or bounce) on [alias]. */
internal data class RecentContact(
    val alias: Alias,
    val email: String,
    val reverseAliasAddress: String,
    val timestamp: Double,
    // The contact record, needed to block/unblock. Null if it wasn't found in the alias's first contact pages.
    val contact: Contact?
) {
    /** The contact to run actions on. Without a record, a stand-in that only works for emailing. */
    val contactForActions: Contact
        get() = contact ?: Contact(
            id = -1,
            email = email,
            creationTimestamp = timestamp,
            lastEmailSentTimestamp = null,
            reverseAlias = reverseAliasAddress,
            reverseAliasAddress = reverseAliasAddress,
            blockForward = false
        )
}

/** Time the API sorts aliases by: the latest of creation and latest email activity. */
private val Alias.sortTimestamp: Double
    get() = maxOf(creationTimestamp, latestActivity?.timestamp ?: 0.0)

/**
 * Finds the [RECENT_COUNT] contacts with the most recent email activity across all aliases.
 *
 * The API has no such endpoint, so this reads the latest activities of each alias. Aliases come
 * pinned first, then sorted by latest activity, so it can stop as soon as the remaining aliases
 * are all older than the oldest contact kept.
 */
internal class RecentContactsLoader(
    private val fetchAliasPage: suspend (page: Int) -> Result<List<Alias>, ApiError>,
    private val fetchActivities: suspend (Alias) -> Result<List<AliasActivity>, ApiError>,
    private val fetchContactPage: suspend (Alias, page: Int) -> Result<List<Contact>, ApiError>,
    private val isHidden: (Alias) -> Boolean,
    private val onAliasesSeen: (List<Alias>) -> Unit,
    private val semaphore: Semaphore
) {
    suspend fun load(): Result<List<RecentContact>, ApiError> {
        // Latest activity per contact, keyed by reverse-alias address which is unique per contact
        val latest = mutableMapOf<String, RecentContact>()
        var page = 0
        var error: ApiError? = null
        var done = false
        while (!done && error == null) {
            when (val result = fetchAliasPage(page)) {
                is Result.Failure -> error = result.error
                is Result.Success -> {
                    val aliases = result.value
                    onAliasesSeen(aliases)
                    error = collectActivities(aliases.filterNot(isHidden), latest)
                    page += 1
                    done = page >= MAX_ALIAS_PAGES || aliases.size < PAGE_SIZE || hasAllRecent(aliases, latest)
                }
            }
        }
        return if (error != null) {
            Result.Failure(error)
        } else {
            Result.Success(resolveContacts(latest.values.sortedByDescending { it.timestamp }.take(RECENT_COUNT)))
        }
    }

    private suspend fun collectActivities(aliases: List<Alias>, latest: MutableMap<String, RecentContact>): ApiError? {
        val results = coroutineScope {
            aliases
                .filter { it.latestActivity != null }
                .map { alias -> async { semaphore.withPermit { alias to fetchActivities(alias) } } }
                .awaitAll()
        }
        for ((alias, result) in results) {
            if (result is Result.Success) {
                result.value.forEach { activity -> latest.keepLatest(activity.toRecentContact(alias)) }
            }
        }
        return results.firstNotNullOfOrNull { (_, result) ->
            when (result) {
                is Result.Failure -> result.error
                is Result.Success -> null
            }
        }
    }

    private fun MutableMap<String, RecentContact>.keepLatest(recent: RecentContact) {
        val existing = this[recent.reverseAliasAddress]
        if (existing == null || existing.timestamp < recent.timestamp) {
            this[recent.reverseAliasAddress] = recent
        }
    }

    private fun hasAllRecent(aliases: List<Alias>, latest: Map<String, RecentContact>): Boolean {
        val top = latest.values.sortedByDescending { it.timestamp }.take(RECENT_COUNT)
        // Aliases after this page are older than the last non-pinned alias of this page
        val lastNonPinned = aliases.lastOrNull { !it.pinned }
        return top.size >= RECENT_COUNT && lastNonPinned != null && lastNonPinned.sortTimestamp < top.last().timestamp
    }

    /** Find the contact records, needed to block/unblock, in the first contact pages of each alias. */
    private suspend fun resolveContacts(recent: List<RecentContact>): List<RecentContact> {
        val found = coroutineScope {
            recent.groupBy { it.alias.id }.values.map { items ->
                async {
                    semaphore.withPermit {
                        findContacts(items.first().alias, items.map { it.reverseAliasAddress }.toSet())
                    }
                }
            }.awaitAll()
        }.fold(emptyMap<String, Contact>()) { all, contacts -> all + contacts }
        return recent.map { it.copy(contact = found[it.reverseAliasAddress]) }
    }

    private suspend fun findContacts(alias: Alias, reverseAliasAddresses: Set<String>): Map<String, Contact> {
        val found = mutableMapOf<String, Contact>()
        var page = 0
        var hasMorePages = true
        while (hasMorePages && page < MAX_CONTACT_PAGES && !found.keys.containsAll(reverseAliasAddresses)) {
            when (val result = fetchContactPage(alias, page)) {
                // Not fatal: the contact is still shown, just without the block switch
                is Result.Failure -> hasMorePages = false
                is Result.Success -> {
                    result.value
                        .filter { it.reverseAliasAddress in reverseAliasAddresses }
                        .associateByTo(found) { it.reverseAliasAddress }
                    hasMorePages = result.value.size >= PAGE_SIZE
                    page += 1
                }
            }
        }
        return found
    }

    private fun AliasActivity.toRecentContact(alias: Alias) = RecentContact(
        alias = alias,
        // For a reply the contact is the recipient, otherwise the sender
        email = if (action == ActivityAction.REPLY) to else from,
        reverseAliasAddress = reverseAliasAddress,
        timestamp = timestamp,
        contact = null
    )

    companion object {
        const val RECENT_COUNT = 25
        private const val MAX_ALIAS_PAGES = 10
        private const val MAX_CONTACT_PAGES = 5
    }
}
