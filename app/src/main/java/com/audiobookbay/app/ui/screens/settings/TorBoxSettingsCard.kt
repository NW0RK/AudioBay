package com.audiobookbay.app.ui.screens.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.audiobookbay.app.R
import com.audiobookbay.app.data.storage.ApiKeyFailure
import com.audiobookbay.app.ui.components.EditorialPanel
import com.audiobookbay.app.ui.components.EditorialSwitch
import com.audiobookbay.app.ui.components.SectionHeading

/**
 * TorBox debrid settings: an encrypted API key, an account check and the switch that sends new
 * downloads through TorBox. The switch stays disabled until a key is stored.
 */
@Composable
fun TorBoxSettingsCard(
    input: String,
    configured: Boolean,
    enabled: Boolean,
    busy: Boolean,
    saved: Boolean,
    failure: ApiKeyFailure?,
    status: TorBoxStatus,
    onChange: (String) -> Unit,
    onSave: () -> Unit,
    onRemove: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    EditorialPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionHeading(stringResource(R.string.torbox_section))
            Text(stringResource(R.string.torbox_description), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(if (configured) R.string.torbox_key_configured else R.string.torbox_key_missing))
            OutlinedTextField(
                value = input, onValueChange = onChange,
                label = { Text(stringResource(R.string.torbox_key_label)) },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                singleLine = true, enabled = !busy, modifier = Modifier.fillMaxWidth().testTag("torbox_api_key"),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(shape = MaterialTheme.shapes.small, onClick = onSave, enabled = !busy && input.isNotBlank()) {
                    Text(stringResource(R.string.torbox_key_save))
                }
                TextButton(shape = MaterialTheme.shapes.small, onClick = onRemove, enabled = !busy && configured) {
                    Text(stringResource(R.string.torbox_key_remove))
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when (status) {
                TorBoxStatus.Idle -> Unit
                TorBoxStatus.Checking -> Text(stringResource(R.string.torbox_checking), style = MaterialTheme.typography.bodySmall)
                TorBoxStatus.Missing -> Unit
                TorBoxStatus.Invalid -> Text(stringResource(R.string.torbox_invalid_key), color = MaterialTheme.colorScheme.error)
                TorBoxStatus.Unreachable -> Text(stringResource(R.string.torbox_unreachable), color = MaterialTheme.colorScheme.error)
                is TorBoxStatus.Ready -> Text(
                    if (status.expires != null) stringResource(R.string.torbox_ready, status.plan, status.expires)
                    else stringResource(R.string.torbox_ready_no_expiry, status.plan),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (failure != null) Text(stringResource(when (failure) {
                ApiKeyFailure.FORMAT -> R.string.torbox_key_format_error
                ApiKeyFailure.ENCRYPTION -> R.string.api_key_encryption_error
                ApiKeyFailure.STORAGE -> R.string.api_key_storage_error
            }), color = MaterialTheme.colorScheme.error)
            if (saved && failure == null) Text(stringResource(R.string.torbox_key_saved), style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Row(
                Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch, enabled = configured && !busy,
                    onValueChange = onToggle),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.torbox_enable_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(if (configured) R.string.torbox_enable_description else R.string.torbox_enable_needs_key),
                        style = MaterialTheme.typography.bodySmall)
                }
                EditorialSwitch(checked = enabled, onCheckedChange = null)
            }
        }
    }
}
