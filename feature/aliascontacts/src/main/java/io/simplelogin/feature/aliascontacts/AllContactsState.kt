package io.simplelogin.feature.aliascontacts

import io.simplelogin.core.model.api.Alias
import io.simplelogin.core.model.api.ApiError
import io.simplelogin.core.model.api.Contact
import io.simplelogin.core.model.preferences.ContactsViewMode

internal data class AliasWithContacts(
    val alias: Alias,
    val contacts: List<Contact>,
    // Next contact page of this alias. Some aliases have thousands of contacts,
    // so only the first page is loaded up front and the rest on demand.
    val nextContactPage: Int = 1,
    val hasMoreContacts: Boolean = false,
    val isLoadingMoreContacts: Boolean = false
)

internal val Alias.domain: String
    get() = email.substringAfterLast('@').lowercase()

internal data class AllContactsState(
    val viewMode: ContactsViewMode = ContactsViewMode.RECENT,
    // Contacts of the RECENT view mode
    val recent: List<RecentAliasGroup> = emptyList(),
    // Only aliases that have at least one contact, in the same order as the alias list
    val groups: List<AliasWithContacts> = emptyList(),
    // Next page of aliases to scan for contacts
    val nextAliasPage: Int = 0,
    val checkedAliasCount: Int = 0,
    val isRefreshing: Boolean = true,
    val canLoadMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    // Domains of the aliases seen so far plus the user's custom domains, for the domain filter
    val knownDomains: Set<String> = emptySet(),
    val hiddenDomains: Set<String> = emptySet(),
    val error: ApiError? = null,
    val errorDetails: String? = null
) {
    val contactCount: Int
        get() = groups.sumOf { it.contacts.size }

    companion object {
        val Default = AllContactsState()
    }
}

internal fun List<RecentAliasGroup>.searchRecent(query: String): List<RecentAliasGroup> {
    val trimmedQuery = query.trim()
    if (trimmedQuery.isEmpty()) return this
    return mapNotNull { group ->
        if (group.alias.email.contains(trimmedQuery, ignoreCase = true)) {
            group
        } else {
            val contacts = group.contacts.filter { it.email.contains(trimmedQuery, ignoreCase = true) }
            if (contacts.isEmpty()) null else group.copy(contacts = contacts)
        }
    }
}

/**
 * The API has no contact search, so search runs over the contacts loaded so far.
 * A contact matches on its email or on the email of its alias.
 */
internal fun List<AliasWithContacts>.search(query: String): List<AliasWithContacts> {
    val trimmedQuery = query.trim()
    if (trimmedQuery.isEmpty()) return this
    return mapNotNull { group ->
        if (group.alias.email.contains(trimmedQuery, ignoreCase = true)) {
            group
        } else {
            val contacts = group.contacts.filter { it.email.contains(trimmedQuery, ignoreCase = true) }
            if (contacts.isEmpty()) null else group.copy(contacts = contacts)
        }
    }
}
