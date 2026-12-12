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
    // Aliases with email activity, most recent first, fetched so far
    private val candidates = mutableListOf<Alias>()
    private var nextAliasPage = 0
    private var noMoreAliasPages = false
    private var shownAliasCount = 0
    private var pastPinned = false

    /** Start over from the most recently used alias. */
    fun reset() {
        candidates.clear()
        nextAliasPage = 0
        noMoreAliasPages = false
        shownAliasCount = 0
        pastPinned = false
    }

    val hasMore: Boolean
        get() = shownAliasCount < candidates.size || !noMoreAliasPages

    /** Load the next [ALIAS_COUNT] most recently used aliases with their latest contacts. */
    suspend fun loadNext(): Result<List<RecentAliasGroup>, ApiError> =
        when (val result = fetchCandidates(count = shownAliasCount + ALIAS_COUNT)) {
            is Result.Failure -> Result.Failure(result.error)
            is Result.Success -> {
                val aliases = candidates.drop(shownAliasCount).take(ALIAS_COUNT)
                loadGroups(aliases).also {
                    if (it is Result.Success) shownAliasCount += aliases.size
                }
            }
        }

    /**
     * Fetch alias pages until there are [count] candidates. Aliases come pinned first, then by
     * latest activity, so also read on until past the pinned ones before picking the most recent.
     */
    private suspend fun fetchCandidates(count: Int): Result<Unit, ApiError> {
        var error: ApiError? = null
        while (error == null && !noMoreAliasPages && needsMoreCandidates(count)) {
            when (val result = fetchAliasPage(nextAliasPage)) {
                is Result.Failure -> error = result.error
                is Result.Success -> {
                    val aliases = result.value
                    onAliasesSeen(aliases)
                    nextAliasPage += 1
                    noMoreAliasPages = aliases.size < PAGE_SIZE
                    pastPinned = pastPinned || aliases.any { !it.pinned }
                    val knownIds = candidates.map { it.id }.toSet()
                    val newCandidates = aliases.filter {
                        it.latestActivity != null && !isHidden(it) && it.id !in knownIds
                    }
                    // Only the pinned ones of the first pages can be newer than aliases already shown
                    val unshown = (candidates.drop(shownAliasCount) + newCandidates)
                        .sortedByDescending { it.sortTimestamp }
                    val shown = candidates.take(shownAliasCount)
                    candidates.clear()
                    candidates += shown + unshown
                }
            }
        }
        return if (error != null) Result.Failure(error) else Result.Success(Unit)
    }

    private fun needsMoreCandidates(count: Int) = candidates.size < count || !pastPinned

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
    }
}
