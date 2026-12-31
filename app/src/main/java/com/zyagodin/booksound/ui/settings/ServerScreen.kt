package com.zyagodin.booksound.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zyagodin.booksound.R
import com.zyagodin.booksound.api.WatchProfileDto
import com.zyagodin.booksound.server.ServerTransfer
import com.zyagodin.booksound.ui.AppNavigator
import com.zyagodin.booksound.ui.components.SectionHeader
import com.zyagodin.booksound.ui.navigation.appContainer
import com.zyagodin.booksound.ui.theme.Radii
import com.zyagodin.booksound.ui.theme.Spacing
import com.zyagodin.booksound.util.formatSize
import kotlinx.coroutines.launch

/** The optional BookSound server: account, what goes to the server and the watch, and the server's books. */
@Composable
fun ServerScreen(navigator: AppNavigator) {
    val container = appContainer()
    val server = container.server
    val account by server.account.collectAsStateWithLifecycle()
    val exchanging by server.exchanging.collectAsStateWithLifecycle()
    val reachable by server.reachable.collectAsStateWithLifecycle()
    val info by server.info.collectAsStateWithLifecycle()
    val settings by container.settings.state.collectAsStateWithLifecycle()
    val transfers by server.transfers.collectAsStateWithLifecycle()
    val serverBooks by remember { server.serverOnlyBooks() }.collectAsStateWithLifecycle(emptyList())
    val phoneBooks by remember { server.phoneOnlyBooks() }.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    var profiles by remember { mutableStateOf<List<WatchProfileDto>>(emptyList()) }

    LaunchedEffect(account?.url) {
        if (account != null) {
            container.sync.requestSync()
            profiles = runCatching { server.watchProfiles() }.getOrDefault(emptyList())
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = navigator::back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back)) }
            Text(stringResource(R.string.server_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = Spacing.sm))
        }
        LazyColumn(
            contentPadding = PaddingValues(start = Spacing.lg, end = Spacing.lg, bottom = bottom + Spacing.xl),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxSize(),
        ) {
            item {
                Column(Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
                    val current = account
                    if (current == null) {
                        SignInForm(exchanging, server::beginPhoneLogin)
                        Text(stringResource(R.string.server_about), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = Spacing.lg))
                    } else {
                        Card {
                            Column(Modifier.padding(Spacing.lg)) {
                                Text(current.userName, style = MaterialTheme.typography.titleMedium)
                                Text(current.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                info?.let { Text(stringResource(R.string.server_version, it.version), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                                if (!reachable) {
                                    Text(stringResource(R.string.server_offline), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = Spacing.sm))
                                }
                                info?.takeIf { it.incompatible }?.let {
                                    Text(
                                        stringResource(if (it.serverOutdated) R.string.server_api_outdated else R.string.server_api_app_outdated),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(top = Spacing.sm),
                                    )
                                    if (!it.serverOutdated) {
                                        TextButton(onClick = container.updates::check) { Text(stringResource(R.string.update_check)) }
                                    }
                                }
                                Row(Modifier.padding(top = Spacing.md), horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                                    OutlinedButton(onClick = { container.sync.requestSync() }) { Text(stringResource(R.string.server_sync_now)) }
                                    TextButton(onClick = { scope.launch {
                                        if (!server.signOut()) Toast.makeText(context, R.string.server_logout_unconfirmed, Toast.LENGTH_LONG).show()
                                    } }) { Text(stringResource(R.string.server_sign_out)) }
                                }
                            }
                        }
                        SectionHeader(stringResource(R.string.server_group_everything), Modifier.padding(top = Spacing.xl, start = Spacing.xs))
                        Card {
                            Column {
                                val moving = transfers.filter { it.isActive }
                                BulkRow(
                                    title = stringResource(R.string.server_upload_all),
                                    subtitle = if (phoneBooks.isEmpty()) stringResource(R.string.server_upload_all_none)
                                    else pluralStringResource(R.plurals.server_upload_all_count, phoneBooks.size, phoneBooks.size),
                                    action = stringResource(R.string.server_upload_all_action),
                                    enabled = phoneBooks.any { b -> moving.none { it.bookId == b.id && it.direction == ServerTransfer.Direction.UPLOAD } },
                                ) { server.uploadAll(phoneBooks) }
                                BulkRow(
                                    title = stringResource(R.string.server_download_all),
                                    subtitle = if (serverBooks.isEmpty()) stringResource(R.string.server_books_empty)
                                    else pluralStringResource(R.plurals.server_download_all_count, serverBooks.size, serverBooks.size, formatSize(context, serverBooks.sumOf { it.entity.sizeBytes })),
                                    action = stringResource(R.string.server_download_all_action),
                                    enabled = serverBooks.any { b -> moving.none { it.bookId == b.entity.id && it.direction == ServerTransfer.Direction.DOWNLOAD } },
                                ) { server.downloadAll(serverBooks) }
                            }
                        }
                        SectionHeader(stringResource(R.string.server_group_options), Modifier.padding(top = Spacing.xl, start = Spacing.xs))
                        Card {
                            Column {
                                ToggleRow(stringResource(R.string.server_auto_upload), stringResource(R.string.server_auto_upload_hint), settings.serverAutoUpload) {
                                    scope.launch { container.settings.setServerAutoUpload(it) }
                                }
                                WatchProfileRow(profiles, settings.serverWatchProfile) { id -> scope.launch { container.settings.setServerWatchProfile(id) } }
                                Row(Modifier.fillMaxWidth().padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(stringResource(R.string.server_connect_watch), style = MaterialTheme.typography.bodyLarge)
                                        Text(stringResource(R.string.server_connect_watch_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            val ok = runCatching { server.connectWatch(settings.serverWatchProfile) }.getOrDefault(false)
                                            Toast.makeText(context, if (ok) R.string.server_watch_connected else R.string.server_watch_not_connected, Toast.LENGTH_SHORT).show()
                                        }
                                    }) { Text(stringResource(R.string.server_connect)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(shape = Radii.card, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.fillMaxWidth()) { content() }
}

@Composable
private fun SignInForm(exchanging: Boolean, begin: suspend (String) -> String) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var url by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<Int?>(null) }
    Card {
        Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            OutlinedTextField(url, { url = it; error = null }, label = { Text(stringResource(R.string.server_address)) },
                enabled = !exchanging, placeholder = { Text("books.example.com") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
            Button(
                onClick = {
                    error = null
                    scope.launch {
                        val target = try {
                            begin(url)
                        } catch (_: IllegalArgumentException) {
                            error = R.string.server_invalid_address
                            return@launch
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: IllegalStateException) {
                            // A callback or a previous tap already started the exchange.
                            return@launch
                        } catch (_: java.io.IOException) {
                            error = R.string.server_sso_failed
                            return@launch
                        }
                        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(target))
                            .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                        // A null Custom Tabs session requests the browser UI with ordinary ACTION_VIEW as fallback.
                        intent.putExtras(android.os.Bundle().apply { putBinder("android.support.customtabs.extra.SESSION", null) })
                        try {
                            context.startActivity(intent)
                        } catch (_: android.content.ActivityNotFoundException) {
                            error = R.string.server_sso_failed
                        }
                    }
                },
                enabled = !exchanging && url.isNotBlank(),
            ) {
                if (exchanging) androidx.compose.material3.CircularProgressIndicator()
                else Text(stringResource(R.string.server_sign_in))
            }
        }
    }
}

@Composable
private fun BulkRow(title: String, subtitle: String, action: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(Spacing.md))
        OutlinedButton(onClick = onClick, enabled = enabled) { Text(action) }
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Surface(onClick = { onChange(!checked) }, color = androidx.compose.ui.graphics.Color.Transparent) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(Spacing.md))
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }
}

@Composable
private fun WatchProfileRow(profiles: List<WatchProfileDto>, selected: String?, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = profiles.firstOrNull { it.id == selected }?.name ?: stringResource(R.string.server_watch_original)
    Surface(onClick = { open = true }, color = androidx.compose.ui.graphics.Color.Transparent) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = Spacing.lg, vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.server_watch_copies), style = MaterialTheme.typography.bodyLarge)
                Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text(stringResource(R.string.server_watch_original)) }, onClick = { open = false; onSelect(null) })
                profiles.forEach { p ->
                    DropdownMenuItem(text = { Text(p.name) }, onClick = { open = false; onSelect(p.id) })
                }
            }
        }
    }
}
