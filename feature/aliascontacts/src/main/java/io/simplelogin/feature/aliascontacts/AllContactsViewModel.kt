package io.simplelogin.feature.aliascontacts

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.simplelogin.core.common.PAGE_SIZE
import io.simplelogin.core.common.usecase.ObserveDeviceSettingsUseCase
import io.simplelogin.core.common.usecase.ShowSnackbarFailureUseCase
import io.simplelogin.core.common.usecase.UpdateDeviceSettingsUseCase
import io.simplelogin.core.designsystem.description
import io.simplelogin.core.model.Result
import io.simplelogin.core.model.api.Alias
import io.simplelogin.core.model.api.AliasId
import io.simplelogin.core.model.api.ApiError
import io.simplelogin.core.model.api.ApiKey
import io.simplelogin.core.model.api.Contact
import io.simplelogin.core.model.api.ContactID
import io.simplelogin.core.model.preferences.ContactsViewMode
import io.simplelogin.core.model.ui.AliasFilterMode
import io.simplelogin.core.model.ui.ContactUiAction
import io.simplelogin.core.network.BaseUrlProvider
import io.simplelogin.core.network.datasource.AliasDetailsRemoteDatasource
import io.simplelogin.core.network.datasource.AliasesRemoteDatasource
import io.simplelogin.core.network.datasource.CustomDomainsRemoteDatasource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.URI

/**
 * The SimpleLogin API only lists contacts per alias, so this view model pages through
 * the aliases and fetches every contact page of each alias to build one combined list.
 */
@HiltViewModel(assistedFactory = AllContactsViewModel.Factory::class)
internal class AllContactsViewModel @AssistedInject constructor(
    @Assisted private val apiKeyValue: String,
    private val aliasesDatasource: AliasesRemoteDatasource,
    private val aliasDetailsDatasource: AliasDetailsRemoteDatasource,
    private val actionHandler: ContactUiActionHandler,
    private val baseUrlProvider: BaseUrlProvider,
    private val showSnackbarFailure: ShowSnackbarFailureUseCase,
    @ApplicationContext private val context: Context,
    private val customDomainsDatasource: CustomDomainsRemoteDatasource,
    private val observeDeviceSettings: ObserveDeviceSettingsUseCase,
    private val updateDeviceSettings: UpdateDeviceSettingsUseCase
) : ViewModel() {
    private val _stateFlow = MutableStateFlow(AllContactsState.Default)
    val stateFlow: StateFlow<AllContactsState> = _stateFlow.asStateFlow()

    // Limit parallel requests so we don't hit the API rate limit
    private val requestSemaphore = Semaphore(MAX_CONCURRENT_REQUESTS)
    private var loadJob: Job? = null
    private var lastFailedRequest: String? = null

    private val apiKey: ApiKey
        get() = ApiKey(apiKeyValue)

    init {
        viewModelScope.launch {
            observeDeviceSettings().collect { settings ->
                _stateFlow.update { it.copy(hiddenDomains = settings.hiddenContactDomains) }
            }
        }
        viewModelScope.launch {
            customDomainsDatasource.getCustomDomains(apiKey).onSuccess { domains ->
                addKnownDomains(domains.value.map { it.domainName.lowercase() })
            }
        }
    }

    private fun addKnownDomains(domains: Collection<String>) {
        _stateFlow.update { it.copy(knownDomains = it.knownDomains + domains) }
    }

    /** Save the view mode and which alias domains to hide, then reload the list. */
    fun saveFilters(viewMode: ContactsViewMode, hiddenDomains: Set<String>) {
        viewModelScope.launch {
            updateDeviceSettings.invoke {
                it.copy(contactsViewMode = viewMode, hiddenContactDomains = hiddenDomains)
            }
            refresh()
        }
    }

    private val recentContactsLoader = RecentContactsLoader(
        fetchAliasPage = { page ->
            withRetry(description = "alias list page $page") {
                aliasesDatasource.fetchAliases(apiKey = apiKey, filterMode = AliasFilterMode.ENABLED, pageId = page)
            }.mapValue { it.aliases }
        },
        fetchActivities = { alias ->
            withRetry(description = "activities of ${alias.email}") {
                aliasDetailsDatasource.getActivities(apiKey = apiKey, aliasId = alias.id, page = 0)
            }
        },
        fetchContactPage = ::fetchContactPage,
        findContact = ::findContact,
        isHidden = { it.domain in _stateFlow.value.hiddenDomains },
        onAliasesSeen = { aliases -> addKnownDomains(aliases.map { it.domain }) },
        semaphore = requestSemaphore
    )

    /**
     * Look up an existing contact by email: creating a contact that already exists returns it.
     * If it didn't exist and got created, delete it again so the lookup has no side effect.
     */
    private suspend fun findContact(alias: Alias, email: String): Contact? =
        when (val result = aliasDetailsDatasource.createContact(apiKey = apiKey, aliasId = alias.id, email = email)) {
            is Result.Failure -> null
            is Result.Success -> {
                val contact = result.value
                if (!contact.existed) {
                    aliasDetailsDatasource.deleteContact(apiKey = apiKey, contact = contact)
                }
                contact.takeIf { it.existed }
            }
        }

    private suspend fun loadRecent() {
        recentContactsLoader.reset()
        when (val result = recentContactsLoader.loadNext()) {
            is Result.Failure -> {
                val details = describeFailure(result.error)
                Log.w(TAG, details)
                _stateFlow.update {
                    it.copy(isRefreshing = false, error = result.error, errorDetails = details)
                }
            }

            is Result.Success -> _stateFlow.update {
                it.copy(recent = result.value, canLoadMore = recentContactsLoader.hasMore, isRefreshing = false)
            }
        }
    }

    /** Recent view: add the next 5 most recently used aliases. */
    fun loadNextRecent() {
        val state = _stateFlow.value
        if (state.isRefreshing || state.isLoadingMore || !state.canLoadMore) return
        _stateFlow.update { it.copy(isLoadingMore = true) }
        loadJob = viewModelScope.launch {
            when (val result = recentContactsLoader.loadNext()) {
                is Result.Failure -> {
                    _stateFlow.update { it.copy(isLoadingMore = false) }
                    showSnackbarFailure(result.error.description(context))
                }

                is Result.Success -> _stateFlow.update { state ->
                    val knownAliasIds = state.recent.map { it.alias.id }.toSet()
                    state.copy(
                        recent = state.recent + result.value.filterNot { it.alias.id in knownAliasIds },
                        canLoadMore = recentContactsLoader.hasMore,
                        isLoadingMore = false
                    )
                }
            }
        }
    }

    @AssistedFactory
    interface Factory {
        fun create(apiKeyValue: String): AllContactsViewModel
    }

    fun refresh() {
        loadJob?.cancel()
        _stateFlow.update {
            // Keep settings and domain list, reset everything else
            AllContactsState.Default.copy(
                viewMode = it.viewMode,
                knownDomains = it.knownDomains,
                hiddenDomains = it.hiddenDomains
            )
        }
        loadJob = viewModelScope.launch {
            val settings = observeDeviceSettings().first()
            _stateFlow.update {
                it.copy(viewMode = settings.contactsViewMode, hiddenDomains = settings.hiddenContactDomains)
            }
            when (settings.contactsViewMode) {
                ContactsViewMode.RECENT -> loadRecent()
                ContactsViewMode.BY_ALIAS -> loadAliasPages(startPage = 0)
            }
        }
    }

    fun loadMoreIfNeeded() {
        val state = _stateFlow.value
        val isBusy = state.isRefreshing || state.isLoadingMore
        val canLoad = state.viewMode == ContactsViewMode.BY_ALIAS && state.canLoadMore && state.error == null
        if (!canLoad || isBusy) return
        _stateFlow.update { it.copy(isLoadingMore = true) }
        loadJob = viewModelScope.launch {
            loadAliasPages(startPage = state.nextAliasPage)
        }
    }

    fun retry() {
        val state = _stateFlow.value
        if (state.viewMode == ContactsViewMode.RECENT) {
            refresh()
            return
        }
        _stateFlow.update {
            it.copy(
                error = null,
                errorDetails = null,
                isRefreshing = state.groups.isEmpty(),
                isLoadingMore = state.groups.isNotEmpty()
            )
        }
        loadJob = viewModelScope.launch {
            loadAliasPages(startPage = state.nextAliasPage)
        }
    }

    fun handleAction(contact: Contact, action: ContactUiAction) {
        viewModelScope.launch {
            when (actionHandler.handleContactAction(apiKey = apiKey, contact = contact, action = action)) {
                ContactUiActionResult.BLOCKED ->
                    updateContact(contact.id) { it.copy(blockForward = true) }

                ContactUiActionResult.UNBLOCKED ->
                    updateContact(contact.id) { it.copy(blockForward = false) }

                ContactUiActionResult.DELETED ->
                    _stateFlow.update { state ->
                        state.copy(
                            recent = state.recent.map { group ->
                                group.copy(contacts = group.contacts.filterNot { it.contact?.id == contact.id })
                            },
                            groups = state.groups
                                .map { group ->
                                    group.copy(contacts = group.contacts.filterNot { it.id == contact.id })
                                }
                                .filter { it.contacts.isNotEmpty() }
                        )
                    }

                ContactUiActionResult.NONE -> Unit
            }
        }
    }

    private fun updateContact(id: ContactID, transform: (Contact) -> Contact) {
        _stateFlow.update { state ->
            state.copy(
                groups = state.groups.map { group ->
                    group.copy(contacts = group.contacts.map { if (it.id == id) transform(it) else it })
                },
                recent = state.recent.map { group ->
                    group.copy(
                        contacts = group.contacts.map { recent ->
                            val contact = recent.contact?.takeIf { it.id == id }
                            if (contact != null) recent.copy(contact = transform(contact)) else recent
                        }
                    )
                }
            )
        }
    }

    /**
     * Scan alias pages starting at [startPage] until we found enough new contacts to fill the screen
     * or there are no more aliases. Aliases without contacts are skipped, so one alias page
     * can produce no rows at all.
     */
    private suspend fun loadAliasPages(startPage: Int) {
        var page = startPage
        var newContactCount = 0
        var canLoadMore = false
        do {
            when (val result = fetchAliasPage(page)) {
                is Result.Failure -> {
                    val details = describeFailure(result.error)
                    Log.w(TAG, details)
                    _stateFlow.update {
                        it.copy(
                            nextAliasPage = page,
                            isRefreshing = false,
                            isLoadingMore = false,
                            error = result.error,
                            errorDetails = details
                        )
                    }
                    return
                }

                is Result.Success -> {
                    val (aliasCount, groups) = result.value
                    newContactCount += groups.sumOf { it.contacts.size }
                    canLoadMore = aliasCount >= PAGE_SIZE
                    page += 1
                    _stateFlow.update {
                        // Aliases are sorted by latest activity, so one can move to the next page
                        // while we scan. Skip aliases we already have to keep list keys unique.
                        val knownAliasIds = it.groups.map { group -> group.alias.id }.toSet()
                        it.copy(
                            groups = it.groups + groups.filterNot { group -> group.alias.id in knownAliasIds },
                            nextAliasPage = page,
                            checkedAliasCount = it.checkedAliasCount + aliasCount,
                            canLoadMore = canLoadMore
                        )
                    }
                }
            }
        } while (canLoadMore && newContactCount < MIN_NEW_CONTACTS_PER_LOAD)

        _stateFlow.update { it.copy(isRefreshing = false, isLoadingMore = false) }
    }

    /** Returns the number of aliases on the page and the aliases of that page that have contacts. */
    private suspend fun fetchAliasPage(page: Int): Result<Pair<Int, List<AliasWithContacts>>, ApiError> =
        when (
            val result = withRetry(description = "alias list page $page") {
                // Only enabled aliases: disabled ones don't receive emails, so their contacts are rarely useful
                aliasesDatasource.fetchAliases(
                    apiKey = apiKey,
                    filterMode = AliasFilterMode.ENABLED,
                    pageId = page
                )
            }
        ) {
            is Result.Failure -> Result.Failure(result.error)
            is Result.Success -> {
                val aliases = result.value.aliases
                addKnownDomains(aliases.map { it.domain })
                val hiddenDomains = observeDeviceSettings().first().hiddenContactDomains
                fetchContacts(aliases = aliases.filterNot { it.domain in hiddenDomains })
                    // Count every alias of the page, hidden ones included, to know if there are more pages
                    .mapValue { (_, groups) -> aliases.size to groups }
            }
        }

    private suspend fun fetchContacts(aliases: List<Alias>): Result<Pair<Int, List<AliasWithContacts>>, ApiError> {
        val results = coroutineScope {
            aliases.map { alias ->
                async { requestSemaphore.withPermit { fetchFirstContacts(alias) } }
            }.awaitAll()
        }

        val groups = mutableListOf<AliasWithContacts>()
        for (result in results) {
            when (result) {
                is Result.Failure -> return Result.Failure(result.error)
                is Result.Success -> if (result.value.contacts.isNotEmpty()) groups += result.value
            }
        }
        return Result.Success(aliases.size to groups)
    }

    private suspend fun fetchFirstContacts(alias: Alias): Result<AliasWithContacts, ApiError> =
        fetchContactPage(alias = alias, page = 0).mapValue { contacts ->
            AliasWithContacts(
                alias = alias,
                contacts = contacts,
                nextContactPage = 1,
                hasMoreContacts = contacts.size >= PAGE_SIZE
            )
        }

    private suspend fun fetchContactPage(alias: Alias, page: Int): Result<List<Contact>, ApiError> =
        withRetry(description = "contacts of ${alias.email} page $page") {
            aliasDetailsDatasource.getContacts(apiKey = apiKey, aliasId = alias.id, page = page)
        }

    fun loadMoreContacts(aliasId: AliasId) {
        val group = _stateFlow.value.groups.firstOrNull { it.alias.id == aliasId } ?: return
        if (!group.hasMoreContacts || group.isLoadingMoreContacts) return
        updateGroup(aliasId) { it.copy(isLoadingMoreContacts = true) }
        viewModelScope.launch {
            when (val result = fetchContactPage(alias = group.alias, page = group.nextContactPage)) {
                is Result.Failure -> {
                    updateGroup(aliasId) { it.copy(isLoadingMoreContacts = false) }
                    showSnackbarFailure(result.error.description(context))
                }

                is Result.Success -> updateGroup(aliasId) {
                    val knownContactIds = it.contacts.map { contact -> contact.id }.toSet()
                    it.copy(
                        contacts = it.contacts + result.value.filterNot { contact -> contact.id in knownContactIds },
                        nextContactPage = it.nextContactPage + 1,
                        hasMoreContacts = result.value.size >= PAGE_SIZE,
                        isLoadingMoreContacts = false
                    )
                }
            }
        }
    }

    private fun updateGroup(aliasId: AliasId, transform: (AliasWithContacts) -> AliasWithContacts) {
        _stateFlow.update { state ->
            state.copy(groups = state.groups.map { if (it.alias.id == aliasId) transform(it) else it })
        }
    }

    /**
     * Scanning every alias makes many requests in a row, so a single network hiccup
     * (DNS lookup failure, dropped connection) or a rate limit response is likely at some point.
     * Retry those with a backoff instead of failing the whole list.
     */
    private suspend fun <T> withRetry(
        description: String,
        call: suspend () -> Result<T, ApiError>
    ): Result<T, ApiError> {
        var attempt = 1
        var result = call()
        while (result is Result.Failure && attempt < MAX_ATTEMPTS && result.error.isRetryable()) {
            val rateLimited = (result.error as? ApiError.HttpError)?.code == HTTP_TOO_MANY_REQUESTS
            delay((if (rateLimited) RATE_LIMIT_DELAY_MS else RETRY_DELAY_MS) * attempt)
            attempt += 1
            result = call()
        }
        if (result is Result.Failure) {
            lastFailedRequest = "$description (after $attempt attempts)"
        }
        return result
    }

    /** Diagnostic text shown under the error, to find out why loading fails on some devices. */
    private suspend fun describeFailure(error: ApiError): String {
        val cause = when (error) {
            is ApiError.HttpError -> "HTTP ${error.code} ${error.errorMessage.orEmpty()}"
            is ApiError.UnknownError -> generateSequence<Throwable>(error.e) { it.cause }
                .joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
        }
        val baseUrl = baseUrlProvider.getBaseUrl()
        val host = runCatching { URI(baseUrl).host }.getOrNull()
        val dnsCheck = host?.let {
            withContext(Dispatchers.IO) {
                runCatching { InetAddress.getAllByName(it).joinToString { address -> address.hostAddress.orEmpty() } }
                    .fold(onSuccess = { "resolves to $it" }, onFailure = { "lookup failed: ${it.message}" })
            }
        }
        return listOf(
            "Failed request: ${lastFailedRequest ?: "unknown"}",
            "Cause: $cause",
            "Server: $baseUrl",
            "DNS check now: ${dnsCheck ?: "invalid server URL"}",
            "Aliases checked: ${_stateFlow.value.checkedAliasCount}"
        ).joinToString("\n")
    }

    private fun ApiError.isRetryable(): Boolean = when (this) {
        is ApiError.UnknownError -> e is IOException
        is ApiError.HttpError -> code == HTTP_TOO_MANY_REQUESTS || code >= HTTP_SERVER_ERROR
    }

    private companion object {
        const val TAG = "AllContacts"
        const val MAX_CONCURRENT_REQUESTS = 2
        const val MAX_ATTEMPTS = 4
        const val RETRY_DELAY_MS = 1_000L
        const val RATE_LIMIT_DELAY_MS = 3_000L
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val HTTP_SERVER_ERROR = 500
        const val MIN_NEW_CONTACTS_PER_LOAD = 10
    }
}
