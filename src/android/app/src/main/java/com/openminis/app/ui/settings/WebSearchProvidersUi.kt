package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.openminis.app.tools.WebSearchMulti
import com.openminis.app.tools.WebSearchSettings
import com.openminis.app.tools.WebSearchTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * [T-coding-m13-websearch] Settings › Web search, the multi-provider part:
 * the ordered provider list (on/off + reorder), the mode (fallback in order /
 * parallel + fusion) and the per-provider "Test" button.
 *
 * Strings here are hardcoded English, like the fork's other own screens.
 */

/** "Configured" / "Not configured" / "No API key needed" / "3 keys", in English. */
internal fun webSearchProviderStatus(
    needsKey: Boolean,
    configured: Boolean,
    keyCount: Int,
    needsUrl: Boolean,
    keylessTier: Boolean = false,
): String = when {
    needsUrl -> if (configured) "Configured" else "Not configured — needs a URL"
    keylessTier && keyCount <= 0 -> "Free, no key needed"
    keylessTier && keyCount == 1 -> "Free tier + API key"
    keylessTier -> "Free tier + $keyCount keys, rotated"
    !needsKey -> "Free, no key needed"
    keyCount <= 0 -> "Not configured — needs an API key"
    keyCount == 1 -> "Configured"
    else -> "$keyCount keys, rotated"
}

private fun statusFor(context: android.content.Context, engine: WebSearchSettings.Engine): String =
    webSearchProviderStatus(
        needsKey = engine.needsKey,
        configured = WebSearchSettings.isConfigured(context, engine),
        keyCount = if (engine.needsKey) WebSearchSettings.keys(context, engine).size else 0,
        needsUrl = engine == WebSearchSettings.Engine.SEARXNG || engine == WebSearchSettings.Engine.CUSTOM,
        keylessTier = engine.keylessTier,
    )

/**
 * The list page: mode, enabled providers in order (arrows reorder, switch
 * turns off, tap opens the provider), then every other provider.
 */
@Composable
internal fun WebSearchProvidersPage(
    entries: List<WebSearchMulti.ProviderEntry>,
    onEntriesChange: (List<WebSearchMulti.ProviderEntry>) -> Unit,
    onOpen: (WebSearchSettings.Engine) -> Unit,
) {
    val context = LocalContext.current
    var mode by remember { mutableStateOf(WebSearchSettings.mode(context)) }
    var timeout by remember { mutableStateOf(WebSearchSettings.parallelTimeoutSeconds(context)) }
    var lastResort by remember { mutableStateOf(WebSearchSettings.lastResortEnabled(context)) }
    var readerFallback by remember { mutableStateOf(WebSearchSettings.readerFallbackEnabled(context)) }

    val enabled = entries.filter { it.enabled }
    val disabled = entries.filter { !it.enabled }
    // [T-websearch-scroll-jump] Statuses read SharedPreferences per engine;
    // computing them inline re-read 30 engines on every recomposition of
    // this page (scroll frames included, via the glass bar). Once per
    // entries change is enough: a key/URL edit happens on the detail page,
    // which also toggles entries or returns through a fresh composition.
    val statuses = remember(entries) {
        entries.associate { entry ->
            entry.id to WebSearchSettings.Engine.entries
                .firstOrNull { it.id == entry.id }
                ?.let { statusFor(context, it) }
                .orEmpty()
        }
    }
    val parallel = mode == WebSearchMulti.MODE_PARALLEL
    val auto = mode == WebSearchMulti.MODE_AUTO

    SettingsSection(
        header = "Mode",
        footer = when {
            auto -> "Auto picks from the free no-key pool (Parallel, Firecrawl, TinyFish, AnySearch, " +
                "Keenable, Exa and Tavily free tiers, Bing/DuckDuckGo/Mojeek/Wikipedia, your SearXNG) by " +
                "query language, recency and observed speed/success, asks the first few at once and merges. " +
                "Configured API keys are only spent when the free results are thin — unless you enabled that " +
                "provider below, which promotes it. The on/off list is a preference in Auto, not a hard limit; " +
                "use Fallback or Parallel for exact control. Free tiers are metered per IP and can rate-limit."
            parallel -> "Parallel asks every enabled provider at the same time (at most " +
                "${WebSearchMulti.MAX_PARALLEL_PROVIDERS}), merges the lists and marks each result with the " +
                "providers that returned it. A provider that fails or is slower than the timeout is left out. " +
                "Every search spends quota on every enabled keyed provider."
            else -> "Fallback asks the first enabled provider and moves to the next one only when it fails or returns nothing. " +
                "Providers marked free work without a key; a key only raises their limits."
        },
    ) {
        ModeRow(
            title = "Auto (free first)",
            subtitle = "Best free providers for the query, merged; keys only when thin",
            selected = auto,
            showDivider = true,
        ) {
            mode = WebSearchMulti.MODE_AUTO
            WebSearchSettings.setMode(context, mode)
            WebSearchTool.clearSearchCache()
        }
        ModeRow(
            title = "Fallback in order",
            subtitle = "One provider per search; the next one only on failure",
            selected = mode == WebSearchMulti.MODE_FALLBACK,
            showDivider = true,
        ) {
            mode = WebSearchMulti.MODE_FALLBACK
            WebSearchSettings.setMode(context, mode)
            WebSearchTool.clearSearchCache()
        }
        ModeRow(
            title = "Parallel, merged",
            subtitle = "All enabled providers at once, results fused",
            selected = parallel,
            showDivider = parallel,
        ) {
            mode = WebSearchMulti.MODE_PARALLEL
            WebSearchSettings.setMode(context, mode)
            WebSearchTool.clearSearchCache()
        }
        if (parallel) {
            SettingsRow(
                title = "Timeout per provider",
                subtitle = "$timeout s",
                showChevron = false,
                showDivider = false,
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            enabled = timeout > WebSearchMulti.MIN_TIMEOUT_SECONDS,
                            onClick = {
                                timeout = WebSearchMulti.clampTimeoutSeconds(timeout - 1)
                                WebSearchSettings.setParallelTimeoutSeconds(context, timeout)
                            },
                        ) { Text("−") }
                        TextButton(
                            enabled = timeout < WebSearchMulti.MAX_TIMEOUT_SECONDS,
                            onClick = {
                                timeout = WebSearchMulti.clampTimeoutSeconds(timeout + 1)
                                WebSearchSettings.setParallelTimeoutSeconds(context, timeout)
                            },
                        ) { Text("+") }
                    }
                },
            )
        }
    }

    SettingsSection(
        header = "Enabled providers",
        footer = if (enabled.isEmpty()) {
            if (auto) {
                "Nothing is enabled; Auto still uses the free pool. Enable a keyed provider to promote it."
            } else {
                "Nothing is enabled, so DuckDuckGo is used. Turn on a provider below."
            }
        } else {
            "Order matters: the top provider is asked first (fallback) and wins ties (parallel). " +
                "Tap a provider for its keys, URL and a Test button."
        },
    ) {
        enabled.forEachIndexed { index, entry ->
            val engine = WebSearchSettings.Engine.entries.firstOrNull { it.id == entry.id }
            if (engine != null) {
              // [T-websearch-scroll-jump] Stable identity per provider, so
              // toggling/reordering moves rows instead of rebinding the
              // row (and its Switch) that happens to sit at that index.
              key(entry.id) {
                SettingsRow(
                    title = "${index + 1}. ${engine.displayName}",
                    subtitle = statuses[entry.id].orEmpty(),
                    showChevron = false,
                    showDivider = index < enabled.lastIndex,
                    onClick = { onOpen(engine) },
                    trailing = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                enabled = index > 0,
                                onClick = { onEntriesChange(WebSearchMulti.move(entries, entry.id, -1)) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Move ${engine.displayName} up")
                            }
                            IconButton(
                                enabled = index < enabled.lastIndex,
                                onClick = { onEntriesChange(WebSearchMulti.move(entries, entry.id, 1)) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Move ${engine.displayName} down")
                            }
                            SettingsSwitch(
                                checked = true,
                                onCheckedChange = { onEntriesChange(WebSearchMulti.setEnabled(entries, entry.id, false)) },
                                enabled = true,
                                colors = SwitchDefaults.colors(),
                            )
                        }
                    },
                )
              }
            }
        }
    }

    SettingsSection(header = "Other providers") {
        disabled.forEachIndexed { index, entry ->
            val engine = WebSearchSettings.Engine.entries.firstOrNull { it.id == entry.id }
            if (engine != null) {
              key(entry.id) {
                SettingsRow(
                    title = engine.displayName,
                    subtitle = statuses[entry.id].orEmpty(),
                    showChevron = false,
                    showDivider = index < disabled.lastIndex,
                    onClick = { onOpen(engine) },
                    trailing = {
                        SettingsSwitch(
                            checked = false,
                            onCheckedChange = { onEntriesChange(WebSearchMulti.setEnabled(entries, entry.id, true)) },
                            enabled = true,
                            colors = SwitchDefaults.colors(),
                        )
                    },
                )
              }
            }
        }
    }

    SettingsSection(
        footer = "When every enabled provider comes back empty, ask the public Bing page, Mojeek and Wikipedia " +
            "before giving up. Turn this off if searches must only go to the providers you enabled " +
            "(for example a self-hosted SearXNG).",
    ) {
        SettingsSwitchRow(
            title = "Last-resort public engines",
            subtitle = "Bing HTML, Mojeek, Wikipedia — no key",
            checked = lastResort,
            onCheckedChange = {
                lastResort = it
                WebSearchSettings.setLastResortEnabled(context, it)
                WebSearchTool.clearSearchCache()
            },
            showDivider = false,
        )
    }

    SettingsSection(
        footer = "When web_fetch gets a JavaScript shell, a bot-wall (403) or a PDF, it retries through a " +
            "public reader service (Jina Reader, then Parallel fetch) and labels the result. Only the bare " +
            "public URL is sent — never headers, POST bodies, credentialed URLs or private hosts.",
    ) {
        SettingsSwitchRow(
            title = "Reader fallback for web_fetch",
            subtitle = "Jina Reader / Parallel fetch for shells, 403s and PDFs",
            checked = readerFallback,
            onCheckedChange = {
                readerFallback = it
                WebSearchSettings.setReaderFallbackEnabled(context, it)
            },
            showDivider = false,
        )
    }
}

@Composable
private fun ModeRow(
    title: String,
    subtitle: String,
    selected: Boolean,
    showDivider: Boolean,
    onClick: () -> Unit,
) {
    SettingsRow(
        title = title,
        subtitle = subtitle,
        showChevron = false,
        showDivider = showDivider,
        onClick = onClick,
        trailing = {
            if (selected) {
                Icon(
                    Icons.Default.Check,
                    contentDescription = "Selected",
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        },
    )
}

/**
 * "Test" for one provider: one small query with the stored credentials, off
 * the main thread. Shows result count + latency, or the error. The text comes
 * from [WebSearchTool.testProvider], which blanks out credentials.
 */
@Composable
internal fun WebSearchProviderTestSection(engine: WebSearchSettings.Engine) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val scope = rememberCoroutineScope()
    var running by remember(engine) { mutableStateOf(false) }
    var outcome by remember(engine) { mutableStateOf<WebSearchTool.ProviderTest?>(null) }

    SettingsSection(
        footer = "Sends one small search (“wikipedia”) to this provider with the saved settings. " +
            "Free providers are tested on their free tier; keyed ones use one request of quota.",
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    enabled = !running,
                    onClick = {
                        running = true
                        outcome = null
                        scope.launch {
                            val result = try {
                                withContext(Dispatchers.IO) { WebSearchTool.testProvider(appContext, engine) }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                WebSearchTool.ProviderTest(false, 0, 0L, "Failed: the test could not run")
                            }
                            outcome = result
                            running = false
                        }
                    },
                ) { Text(if (running) "Testing…" else "Test") }
            }
            val shown = outcome
            if (shown != null) {
                Text(
                    text = shown.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (shown.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                )
            }
        }
    }
}
