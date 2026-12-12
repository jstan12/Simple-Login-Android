package io.simplelogin.feature.aliascontacts

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.simplelogin.core.designsystem.theme.Spacing
import io.simplelogin.core.model.preferences.ContactsViewMode

/** Lets the user choose the alias domains whose contacts are shown on the all-contacts screen. */
@Composable
internal fun DomainFilterDialog(
    viewMode: ContactsViewMode,
    knownDomains: Set<String>,
    hiddenDomains: Set<String>,
    onSave: (ContactsViewMode, Set<String>) -> Unit,
    onDismiss: () -> Unit
) {
    // Hidden domains are listed too, even if no alias of theirs was seen yet, so they can be shown again
    val domains = remember(knownDomains, hiddenDomains) { (knownDomains + hiddenDomains).sorted() }
    var hidden by remember { mutableStateOf(hiddenDomains) }
    var selectedViewMode by remember { mutableStateOf(viewMode) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.contact_filters)) },
        text = {
            Column {
                Text(text = stringResource(R.string.view), style = MaterialTheme.typography.titleSmall)
                ContactsViewMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedViewMode = mode },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selectedViewMode == mode, onClick = { selectedViewMode = mode })
                        Text(text = stringResource(mode.title))
                    }
                }
                Text(
                    modifier = Modifier.padding(top = Spacing.regular),
                    text = stringResource(R.string.domains_to_show),
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = stringResource(R.string.domains_to_show_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary
                )
                LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                    items(domains, key = { it }) { domain ->
                        val shown = domain !in hidden
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { hidden = if (shown) hidden + domain else hidden - domain },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = shown,
                                onCheckedChange = { hidden = if (it) hidden - domain else hidden + domain }
                            )
                            Text(text = domain, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(selectedViewMode, hidden) }) {
                Text(text = stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.cancel))
            }
        }
    )
}

private val ContactsViewMode.title: Int
    get() = when (this) {
        ContactsViewMode.RECENT -> R.string.view_recent
        ContactsViewMode.BY_ALIAS -> R.string.view_by_alias
    }
