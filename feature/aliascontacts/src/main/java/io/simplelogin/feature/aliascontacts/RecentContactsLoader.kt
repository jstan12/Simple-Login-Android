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

/** The latest contacts of one alias, for the Recent view. */
internal data class RecentAliasGroup(
    val alias: Alias,
    val contacts: List<RecentContact>
)

/** Time the API sorts aliases by: the latest of creation and latest email activity. */
private val Alias.sortTimestamp: Double
    get() = maxOf(creationTimestamp, latestActivity?.timestamp ?: 0.0)

/**
 * Finds the [CONTACTS_PER_ALIAS] latest contacts of the [ALIAS_COUNT] most recently used aliases,
 * with few requests to stay clear of the API rate limit: the first alias page, the latest
 * activities of each alias, its first contact page, and a direct lookup for contacts not on it.
 */
internal class RecentContactsLoader(
    private val fetchAliasPage: suspend (page: Int) -> Result<List<Alias>, ApiError>,
    private val fetchActivities: suspend (Alias) -> Result<List<AliasActivity>, ApiError>,
    private val fetchContactPage: suspend (Alias, page: Int) -> Result<List<Contact>, ApiError>,
    // Returns the existing contact of an alias by email, or null
    private val findContact: suspend (Alias, email: String) -> Contact?,
    private val isHidden: (Alias) -> Boolean,
    private val onAliasesSeen: (List<Alias>) -> Unit,
    private val semaphore: Semaphore
) {
    suspend fun load(): Result<List<RecentAliasGroup>, ApiError> =
        when (val result = fetchRecentAliases()) {
            is Result.Failure -> Result.Failure(result.error)
            is Result.Success -> loadGroups(result.value)
        }

    /** Aliases come pinned first, then by latest activity. Read pages until past the pinned ones. */
    private suspend fun fetchRecentAliases(): Result<List<Alias>, ApiError> {
        val aliases = mutableListOf<Alias>()
        var page = 0
        var error: ApiError? = null
        var done = false
        while (!done && error == null) {
            when (val result = fetchAliasPage(page)) {
                is Result.Failure -> error = result.error
                is Result.Success -> {
                    onAliasesSeen(result.value)
                    aliases += result.value
                    page += 1
                    val pastPinned = result.value.any { !it.pinned }
                    done = pastPinned || result.value.size < PAGE_SIZE || page >= MAX_ALIAS_PAGES
                }
            }
        }
        return if (error != null) {
            Result.Failure(error)
        } else {
            Result.Success(
                aliases
                    .filter { it.latestActivity != null && !isHidden(it) }
                    .sortedByDescending { it.sortTimestamp }
                    .take(ALIAS_COUNT)
            )
        }
    }

    private suspend fun loadGroups(aliases: List<Alias>): Result<List<RecentAliasGroup>, ApiError> {
        val results = coroutineScope {
            aliases.map { alias -> async { semaphore.withPermit { fetchActivities(alias) } } }.awaitAll()
        }
        val error = results.firstNotNullOfOrNull { result ->
            when (result) {
                is Result.Failure -> result.error
                is Result.Success -> null
            }
        }
        if (error != null) return Result.Failure(error)

        val groups = aliases.zip(results).mapNotNull { (alias, result) ->
            val activities = when (result) {
                is Result.Success -> result.value
                is Result.Failure -> emptyList()
            }
            val contacts = activities
                .sortedByDescending { it.timestamp }
                .map { it.toRecentContact(alias) }
                .distinctBy { it.reverseAliasAddress }
                .take(CONTACTS_PER_ALIAS)
            if (contacts.isEmpty()) null else RecentAliasGroup(alias = alias, contacts = contacts)
        }
        val resolved = coroutineScope {
            groups.map { group -> async { group.copy(contacts = resolveContacts(group)) } }.awaitAll()
        }
        return Result.Success(resolved)
    }

    /**
     * Find the contact records, needed to block/unblock: first on the alias's first contact page,
     * then by looking each remaining one up directly.
     */
    private suspend fun resolveContacts(group: RecentAliasGroup): List<RecentContact> {
        val firstPage = semaphore.withPermit { fetchContactPage(group.alias, 0) }
        val known = when (firstPage) {
            is Result.Success -> firstPage.value.associateBy { it.reverseAliasAddress }
            is Result.Failure -> emptyMap()
        }
        return group.contacts.map { recent ->
            val contact = known[recent.reverseAliasAddress]
                ?: semaphore.withPermit { findContact(group.alias, recent.email) }
                    ?.takeIf { it.reverseAliasAddress == recent.reverseAliasAddress }
            recent.copy(contact = contact)
        }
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
        const val ALIAS_COUNT = 5
        const val CONTACTS_PER_ALIAS = 5
        private const val MAX_ALIAS_PAGES = 3
    }
}
