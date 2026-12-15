package com.music.bitchord.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.R
import com.music.bitchord.data.connector.ClaudeLink

/** The settings row's subtitle: whether the connector is on and how its link is doing. */
@Composable
internal fun claudeConnectorSubtitle(state: ClaudeLink.State): String = when {
    !state.storageAvailable -> stringResource(R.string.claude_connector_storage_unavailable)
    !state.enabled -> stringResource(R.string.claude_connector_off)
    state.connection == ClaudeLink.Connection.LIVE -> stringResource(R.string.claude_connector_live)
    state.problem == ClaudeLink.Problem.BAD_TOKEN -> stringResource(R.string.claude_connector_bad_token)
    state.problem == ClaudeLink.Problem.REPLACED -> stringResource(R.string.claude_connector_replaced)
    state.problem == ClaudeLink.Problem.UNREACHABLE -> stringResource(R.string.claude_connector_unreachable)
    else -> stringResource(R.string.claude_connector_connecting)
}

/**
 * Server address, device token and an on/off switch for [ClaudeLink].
 *
 * The saved token is never shown back: the field starts empty, and leaving it
 * empty keeps the one already saved.
 */
@Composable
internal fun ClaudeConnectorDialog(onDismiss: () -> Unit) {
    val state by ClaudeLink.state.collectAsStateWithLifecycle()
    var server by remember { mutableStateOf(state.serverUrl) }
    var token by remember { mutableStateOf("") }
    var enabled by remember { mutableStateOf(state.enabled || !state.hasToken) }
    var error by remember { mutableStateOf<ClaudeLink.ConfigError?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.claude_connector)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    stringResource(R.string.claude_connector_explainer),
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = server,
                    onValueChange = { server = it; error = null },
                    label = { Text(stringResource(R.string.claude_connector_server)) },
                    placeholder = { Text("https://music.example.com") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it; error = null },
                    label = { Text(stringResource(R.string.claude_connector_token)) },
                    placeholder = {
                        if (state.hasToken) Text(stringResource(R.string.claude_connector_token_saved))
                    },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.claude_connector_enable), modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it; error = null })
                }
                error?.let {
                    Text(
                        stringResource(
                            when (it) {
                                ClaudeLink.ConfigError.STORAGE -> R.string.claude_connector_storage_unavailable
                                ClaudeLink.ConfigError.BAD_URL -> R.string.claude_connector_bad_url
                                ClaudeLink.ConfigError.SHORT_TOKEN -> R.string.claude_connector_short_token
                            },
                        ),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (state.hasToken) {
                    TextButton(onClick = { ClaudeLink.forget(); onDismiss() }) {
                        Text(stringResource(R.string.claude_connector_forget))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                error = ClaudeLink.configure(server, token, enabled)
                if (error == null) onDismiss()
            }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
