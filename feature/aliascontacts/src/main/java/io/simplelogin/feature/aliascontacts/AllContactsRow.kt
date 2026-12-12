package io.simplelogin.feature.aliascontacts

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Email
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import io.simplelogin.core.common.relativeDateTime
import io.simplelogin.core.designsystem.theme.SlColor
import io.simplelogin.core.designsystem.theme.Spacing
import io.simplelogin.core.model.api.Contact
import io.simplelogin.core.model.ui.ContactUiAction

/**
 * A contact in the all-contacts list.
 * - Tapping the row opens the default email client with a `mailto:` to the contact's reverse-alias,
 *   so the email is sent from the alias and the contact never sees the real mailbox address.
 * - The switch blocks or unblocks the contact, like the toggle on the web app.
 */
@Composable
internal fun AllContactsRow(
    modifier: Modifier = Modifier,
    clipShape: Shape,
    contact: Contact,
    onAction: (ContactUiAction) -> Unit
) {
    val context = LocalContext.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(clipShape)
            .background(SlColor.ContentContainerBackgroundColor)
            .clickable { onAction(ContactUiAction.OPEN_DEFAULT_EMAIL_CLIENT) }
            .padding(horizontal = Spacing.regular)
            .padding(vertical = Spacing.medium),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (contact.blockForward) Icons.Default.Block else Icons.Default.Email,
            contentDescription = null,
            tint = if (contact.blockForward) SlColor.Red else MaterialTheme.colorScheme.primary
        )

        Spacer(modifier = Modifier.width(Spacing.regular))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = contact.email,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
                color = if (contact.blockForward) {
                    MaterialTheme.colorScheme.secondary
                } else {
                    MaterialTheme.colorScheme.primary
                },
                textDecoration = if (contact.blockForward) null else TextDecoration.Underline
            )
            Text(
                text = if (contact.blockForward) {
                    stringResource(R.string.blocked)
                } else {
                    val lastEmail = contact.lastEmailSentTimestamp ?: contact.creationTimestamp
                    lastEmail.relativeDateTime(context)
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (contact.blockForward) SlColor.Red else MaterialTheme.colorScheme.secondary
            )
        }

        Spacer(modifier = Modifier.width(Spacing.medium))

        val toggleDescription = stringResource(R.string.forward_emails_from, contact.email)
        Switch(
            modifier = Modifier.semantics { contentDescription = toggleDescription },
            checked = !contact.blockForward,
            onCheckedChange = { enabled ->
                onAction(if (enabled) ContactUiAction.UNBLOCK else ContactUiAction.BLOCK)
            }
        )
    }
}
