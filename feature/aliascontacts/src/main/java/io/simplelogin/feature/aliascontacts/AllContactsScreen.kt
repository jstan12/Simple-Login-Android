package io.simplelogin.feature.aliascontacts

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import io.simplelogin.core.designsystem.RetryButton
import io.simplelogin.core.designsystem.theme.SlColor
import io.simplelogin.core.designsystem.theme.Spacing
import io.simplelogin.core.model.api.Contact
import io.simplelogin.core.model.preferences.ContactsViewMode
import io.simplelogin.core.model.ui.ContactUiAction

/** Lists the contacts of every alias, grouped by alias. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AllContactsScreen(
    apiKeyValue: String,
    // Shown as the app's start screen: a menu button opens the navigation drawer
    onOpenDrawer: () -> Unit
) {
    val viewModel = hiltViewModel { factory: AllContactsViewModel.Factory ->
        factory.create(apiKeyValue = apiKeyValue)
    }
    val state by viewModel.stateFlow.collectAsState()
    val listState = rememberLazyListState()
    var showDomainFilter by remember { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val visibleGroups = remember(state.groups, query) { state.groups.search(query) }
    val visibleRecent = remember(state.recent, query) { state.recent.searchRecent(query) }
    val isRecent = state.viewMode == ContactsViewMode.RECENT
    val hasResults = if (isRecent) visibleRecent.isNotEmpty() else visibleGroups.isNotEmpty()

    if (showDomainFilter) {
        DomainFilterDialog(
            viewMode = state.viewMode,
            knownDomains = state.knownDomains,
            hiddenDomains = state.hiddenDomains,
            onSave = { viewMode, hiddenDomains ->
                showDomainFilter = false
                viewModel.saveFilters(viewMode = viewMode, hiddenDomains = hiddenDomains)
            },
            onDismiss = { showDomainFilter = false }
        )
    }

    val reachedEnd by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val lastVisibleItem = layoutInfo.visibleItemsInfo.lastOrNull()
            lastVisibleItem != null && lastVisibleItem.index >= layoutInfo.totalItemsCount - 1
        }
    }

    LaunchedEffect(reachedEnd, state.canLoadMore, state.isRefreshing, state.isLoadingMore) {
        if (reachedEnd) {
            viewModel.loadMoreIfNeeded()
        }
    }

    LaunchedEffect(Unit) {
        viewModel.refresh()
    }

    Scaffold(
        containerColor = SlColor.BackgroundColor,
        topBar = {
            TopAppBar(
                title = { Text(text = stringResource(R.string.contacts)) },
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(
                            imageVector = Icons.Default.Menu,
                            contentDescription = stringResource(R.string.open_menu)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showDomainFilter = true }) {
                        Icon(
                            imageVector = Icons.Default.FilterList,
                            contentDescription = stringResource(R.string.domains_to_show)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
            )
        }
    ) { innerPadding ->
        Column(modifier = Modifier.padding(innerPadding)) {
            ContactSearchField(query = query, onQueryChange = { query = it })
            PullToRefreshBox(
                modifier = Modifier.fillMaxSize(),
                isRefreshing = state.isRefreshing && hasResults,
                onRefresh = viewModel::refresh
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = listState,
                    contentPadding = PaddingValues(Spacing.regular)
                ) {
                    if (hasResults) {
                        item(key = "hint") {
                            Text(
                                modifier = Modifier.padding(bottom = Spacing.regular),
                                text = stringResource(hintText(isRecent = isRecent, isSearching = query.isNotBlank())),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.secondary
                            )
                        }
                    }

                    if (isRecent) {
                        visibleRecent.forEach { group ->
                            recentGroup(group = group, onAction = viewModel::handleAction)
                        }
                        if (state.canLoadMore && !state.isLoadingMore && !state.isRefreshing) {
                            item(key = "load_next_recent") {
                                LoadNextRecentButton(onClick = viewModel::loadNextRecent)
                            }
                        }
                    } else {
                        visibleGroups.forEach { group ->
                            aliasGroup(
                                group = group,
                                onAction = viewModel::handleAction,
                                onLoadMore = { viewModel.loadMoreContacts(group.alias.id) }
                            )
                        }
                    }

                    listFooter(
                        state = state,
                        isSearching = query.isNotBlank(),
                        hasResults = hasResults,
                        onRetry = viewModel::retry
                    )
                }
            }
        }
    }
}

private fun hintText(isRecent: Boolean, isSearching: Boolean): Int = when {
    isRecent -> R.string.recent_contacts_hint
    isSearching -> R.string.contact_search_hint
    else -> R.string.all_contacts_hint
}

private fun LazyListScope.recentGroup(
    group: RecentAliasGroup,
    onAction: (Contact, ContactUiAction) -> Unit
) {
    stickyHeader(key = "recent_alias_${group.alias.id.value}") {
        AliasHeader(email = group.alias.email, contactCount = group.contacts.size, hasMore = false)
    }
    val lastIndex = group.contacts.lastIndex
    itemsIndexed(
        items = group.contacts,
        key = { _, item -> "recent_${item.reverseAliasAddress}" }
    ) { index, item ->
        val contact = item.contactForActions
        AllContactsRow(
            clipShape = groupedRowShape(isFirst = index == 0, isLast = index == lastIndex),
            contact = contact,
            onAction = { onAction(contact, it) },
            lastUsedTimestamp = item.timestamp,
            canToggle = item.contact != null
        )
        if (index < lastIndex) {
            HorizontalDivider()
        } else {
            Spacer(modifier = Modifier.height(Spacing.large))
        }
    }
}

private fun LazyListScope.aliasGroup(
    group: AliasWithContacts,
    onAction: (Contact, ContactUiAction) -> Unit,
    onLoadMore: () -> Unit
) {
    stickyHeader(key = "alias_${group.alias.id.value}") {
        AliasHeader(
            email = group.alias.email,
            contactCount = group.contacts.size,
            hasMore = group.hasMoreContacts
        )
    }

    val lastIndex = group.contacts.lastIndex
    itemsIndexed(
        items = group.contacts,
        key = { _, contact -> "contact_${contact.id}" }
    ) { index, contact ->
        val isLast = index == lastIndex && !group.hasMoreContacts
        AllContactsRow(
            clipShape = groupedRowShape(isFirst = index == 0, isLast = isLast),
            contact = contact,
            onAction = { onAction(contact, it) }
        )

        if (isLast) {
            Spacer(modifier = Modifier.height(Spacing.large))
        } else {
            HorizontalDivider()
        }
    }

    if (group.hasMoreContacts) {
        item(key = "load_more_${group.alias.id.value}") {
            LoadMoreContactsRow(isLoading = group.isLoadingMoreContacts, onClick = onLoadMore)
            Spacer(modifier = Modifier.height(Spacing.large))
        }
    }
}

@Composable
private fun LoadNextRecentButton(onClick: () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        OutlinedButton(onClick = onClick) {
            Text(text = stringResource(R.string.load_next_aliases, RecentContactsLoader.ALIAS_COUNT))
        }
    }
}

@Composable
private fun LoadMoreContactsRow(isLoading: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(groupedRowShape(isFirst = false, isLast = true))
            .background(SlColor.ContentContainerBackgroundColor)
            .clickable(enabled = !isLoading, onClick = onClick)
            .padding(Spacing.mediumLarge),
        contentAlignment = Alignment.Center
    ) {
        if (isLoading) {
            CircularProgressIndicator(modifier = Modifier.size(Spacing.large))
        } else {
            Text(
                text = stringResource(R.string.load_more_contacts),
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}

@Composable
private fun ContactSearchField(query: String, onQueryChange: (String) -> Unit) {
    OutlinedTextField(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Spacing.regular),
        value = query,
        onValueChange = onQueryChange,
        singleLine = true,
        placeholder = { Text(text = stringResource(R.string.search_contacts)) },
        leadingIcon = { Icon(imageVector = Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(imageVector = Icons.Default.Clear, contentDescription = stringResource(R.string.clear))
                }
            }
        }
    )
}

private fun LazyListScope.listFooter(
    state: AllContactsState,
    isSearching: Boolean,
    hasResults: Boolean,
    onRetry: () -> Unit
) {
    val isLoading = state.isRefreshing || state.isLoadingMore
    if (isLoading && (!hasResults || state.isLoadingMore)) {
        item(key = "loading") {
            LoadingContacts(checkedAliasCount = state.checkedAliasCount)
        }
    }

    if (!isLoading && state.error == null && !hasResults) {
        item(key = "empty") {
            Text(
                text = stringResource(if (isSearching) R.string.no_matching_contacts else R.string.no_contacts),
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }

    state.error?.let {
        item(key = "error") {
            RetryButton(
                modifier = Modifier.fillMaxWidth(),
                error = it,
                onRetry = onRetry
            )
            state.errorDetails?.let { details ->
                SelectionContainer {
                    Text(
                        modifier = Modifier.padding(top = Spacing.regular),
                        text = details,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        }
    }
}

private fun groupedRowShape(isFirst: Boolean, isLast: Boolean): RoundedCornerShape {
    val top = if (isFirst) Spacing.regular else 0.dp
    val bottom = if (isLast) Spacing.regular else 0.dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

@Composable
private fun AliasHeader(email: String, contactCount: Int, hasMore: Boolean) {
    Surface(color = SlColor.BackgroundColor) {
        Text(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.regular)
                .padding(bottom = Spacing.small),
            text = pluralStringResource(
                if (hasMore) R.plurals.alias_contacts_header_more else R.plurals.alias_contacts_header,
                contactCount,
                email,
                contactCount
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.secondary,
            maxLines = 1,
            overflow = TextOverflow.MiddleEllipsis
        )
    }
}

@Composable
private fun LoadingContacts(checkedAliasCount: Int) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = Spacing.regular),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Spacing.medium)
    ) {
        CircularProgressIndicator()
        if (checkedAliasCount > 0) {
            Text(
                text = pluralStringResource(R.plurals.aliases_checked, checkedAliasCount, checkedAliasCount),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.secondary
            )
        }
    }
}
