package com.openminis.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.openminis.app.R
import com.openminis.app.tools.WebSearchSettings
import com.openminis.app.ui.components.DialogTextField

/**
 * [T-android-web-search] Settings › Web search: which backend `web_search` uses,
 * and its credentials.
 *
 * Ported from tall-1997/OpenMinis-Linux and extended to Kelivo's full provider
 * set. Engine NAMES come from [WebSearchSettings.Engine.displayName] rather than
 * one string resource per provider: they are product names ("Tavily", "Kagi",
 * "You.com"), so translating them would be 26 keys of nothing in 18 locales.
 *
 * Keyed backends take a BATCH of keys — one per line, or pasted from a column —
 * and [com.openminis.app.tools.SearchKeyRotator] rotates them per request. The
 * list below the field shows each key masked, so a user can see how many are
 * configured without the screen displaying any of them.
 */
@Composable
fun WebSearchSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    // [T-coding-m13-websearch] An ordered list of providers, each on or off,
    // replaces the single chosen engine.
    var providers by remember { mutableStateOf(WebSearchSettings.providers(context)) }
    val saveProviders: (List<com.openminis.app.tools.WebSearchMulti.ProviderEntry>) -> Unit = { next ->
        providers = next
        WebSearchSettings.setProviders(context, next)
        com.openminis.app.tools.WebSearchTool.clearSearchCache()
    }
    var searx by remember { mutableStateOf(WebSearchSettings.searxngUrl(context)) }
    var searxAuth by remember { mutableStateOf(WebSearchSettings.searxngAuth(context)) }
    var customUrl by remember { mutableStateOf(WebSearchSettings.customUrl(context)) }
    var customKey by remember { mutableStateOf(WebSearchSettings.customKey(context)) }
    var customHeader by remember { mutableStateOf(WebSearchSettings.customKeyHeader(context)) }
    var detail by remember { mutableStateOf<WebSearchSettings.Engine?>(null) }
    // [T-websearch-scroll-jump] One scroll state per page. The list and the
    // provider detail used to share the scaffold's single state: opening a
    // provider (a short page) clamped the shared offset to that page's
    // max, so coming back landed at the top of the 30-row list.
    val listScroll = rememberScrollState()
    val detailScroll = rememberScrollState()

    BackHandler(enabled = detail != null) { detail = null }

    val title = detail?.displayName ?: stringResource(R.string.settings_web_search)

    SettingsScaffold(
        title = title,
        // List is a first-level settings page (no back arrow). Engine
        // detail keeps the arrow to pop back to the list.
        onBack = if (detail != null) {
            { detail = null }
        } else {
            null
        },
        scrollState = if (detail == null) listScroll else detailScroll,
    ) {
        val current = detail
        if (current == null) {
            // [T-coding-m13-websearch] Mode + ordered provider list (WebSearchProvidersUi.kt).
            WebSearchProvidersPage(
                entries = providers,
                onEntriesChange = saveProviders,
                onOpen = { detail = it },
            )
        } else {
            SettingsSection(footer = detailFooter(current)) {
                SettingsSwitchRow(
                    title = stringResource(R.string.web_search_use_engine),
                    checked = providers.any { it.id == current.id && it.enabled },
                    onCheckedChange = { on ->
                        saveProviders(
                            com.openminis.app.tools.WebSearchMulti.setEnabled(providers, current.id, on),
                        )
                    },
                    showDivider = current.needsKey,
                )
                if (current.needsKey) {
                    KeysEditor(current)
                }
            }

            when (current) {
                WebSearchSettings.Engine.SEARXNG -> SettingsSection {
                    CredentialField(
                        label = stringResource(R.string.web_search_searxng_url),
                        value = searx,
                        placeholder = "https://searx.example",
                    ) {
                        searx = it
                        WebSearchSettings.setSearxngUrl(context, it)
                    }
                    CredentialField(
                        label = stringResource(R.string.web_search_searxng_auth),
                        value = searxAuth,
                        placeholder = "user:password",
                    ) {
                        searxAuth = it
                        WebSearchSettings.setSearxngAuth(context, it)
                    }
                }
                WebSearchSettings.Engine.CUSTOM -> SettingsSection {
                    CredentialField(
                        label = stringResource(R.string.web_search_custom_url),
                        value = customUrl,
                        placeholder = "https://example.com/search?q={query}",
                    ) {
                        customUrl = it
                        WebSearchSettings.setCustomUrl(context, it)
                    }
                    CredentialField(
                        label = stringResource(R.string.web_search_custom_key),
                        value = customKey,
                        placeholder = stringResource(R.string.web_search_custom_key_placeholder),
                    ) {
                        customKey = it
                        WebSearchSettings.setCustomKey(context, it)
                    }
                    CredentialField(
                        label = stringResource(R.string.web_search_custom_key_header),
                        value = customHeader,
                        placeholder = "Authorization",
                    ) {
                        customHeader = it
                        WebSearchSettings.setCustomKeyHeader(context, it)
                    }
                }
                else -> {
                    // Endpoints the user may point elsewhere (Kelivo exposes the
                    // same fields): a self-hosted gateway, a proxy, a mirror.
                    val urlKey = current.urlKey
                    if (urlKey != null) {
                        var override by remember(current) {
                            mutableStateOf(current.urlOverride(context))
                        }
                        SettingsSection(footer = stringResource(R.string.web_search_url_override_footer)) {
                            CredentialField(
                                label = stringResource(R.string.web_search_url_override),
                                value = override,
                                placeholder = current.defaultUrl.orEmpty(),
                            ) {
                                override = it
                                WebSearchSettings.setUrlOverride(context, current, it)
                            }
                        }
                    }
                }
            }

            // [T-coding-m13-websearch] One small query with the saved settings.
            WebSearchProviderTestSection(current)
        }
    }


}

/**
 * [T-android-web-search] Batch key editor: one field, one key per line (or any
 * whitespace/comma/semicolon), plus the masked list of what is stored.
 */
@Composable
private fun KeysEditor(engine: WebSearchSettings.Engine) {
    val context = LocalContext.current
    var raw by remember(engine) {
        mutableStateOf(WebSearchSettings.keys(context, engine).joinToString("\n"))
    }
    val stored = remember(raw) { WebSearchSettings.parseKeyBatch(raw) }

    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            stringResource(R.string.web_search_api_keys),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DialogTextField(
            value = raw,
            onValueChange = {
                raw = it
                WebSearchSettings.setKeys(context, engine, it)
            },
            placeholder = stringResource(R.string.web_search_api_key_placeholder),
            singleLine = false,
            maxLines = 6,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
        )
        if (stored.size > 1) {
            Text(
                stringResource(R.string.web_search_keys_rotate, stored.size),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        stored.forEach { key ->
            Text(
                WebSearchSettings.maskKey(key),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

@Composable
private fun CredentialField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DialogTextField(
            value = value,
            onValueChange = onValueChange,
            placeholder = placeholder,
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
        )
    }
}

/** [T-android-web-search] The footer on an engine's detail page. */
@Composable
private fun detailFooter(engine: WebSearchSettings.Engine): String = when (engine) {
    WebSearchSettings.Engine.DDG -> stringResource(R.string.web_search_ddg_detail)
    WebSearchSettings.Engine.BING_LOCAL -> stringResource(R.string.web_search_bing_local_detail)
    WebSearchSettings.Engine.SEARXNG -> stringResource(R.string.web_search_searxng_detail)
    WebSearchSettings.Engine.CUSTOM -> stringResource(R.string.web_search_custom_detail)
    else -> if (engine.keylessTier) {
        "${engine.displayName} works free without a key (metered free tier, used by Auto). " +
            "Adding an API key raises the limits; outside Auto the key is used when present."
    } else {
        stringResource(R.string.web_search_keyed_detail, engine.displayName)
    }
}
