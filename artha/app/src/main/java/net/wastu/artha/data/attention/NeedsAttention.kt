package net.wastu.artha.data.attention

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import net.wastu.artha.core.model.Provider
import net.wastu.artha.data.providers.JagoPinCheck
import net.wastu.artha.data.providers.JagoPinStatus
import net.wastu.artha.data.providers.ProviderPreferences

/** Something the user should fix on a source's page. Shown as a card there and on the rows leading to it. */
data class NeedsAttention(
    val provider: Provider,
    /** Short, fits a list row: "Background PIN not set". */
    val title: String,
    /** One or two sentences on what happens if it stays this way. */
    val message: String,
    /** The card's button, which opens the PIN dialog. */
    val actionLabel: String,
) {
    /** Title with its source, for rows outside that source (e.g. Settings). */
    val label: String get() = "${provider.displayName}: ${title.replaceFirstChar { it.lowercase() }}"
}

/** The Bank Jago PIN problem that needs the user, if there is one. */
internal fun jagoAttention(importEnabled: Set<Provider>, jagoPinSet: Boolean, jagoPinCheck: JagoPinCheck = JagoPinCheck()): List<NeedsAttention> = when {
    Provider.JAGO !in importEnabled -> emptyList()
    !jagoPinSet -> listOf(NeedsAttention(
        Provider.JAGO,
        title = "Background PIN not set",
        message = "Without it, Bank Jago only syncs when you open its app. " +
            "Set the PIN and Artha fetches new transactions on its own.",
        actionLabel = "Set PIN",
    ))
    jagoPinCheck.status == JagoPinStatus.WRONG -> listOf(NeedsAttention(
        Provider.JAGO,
        title = "Incorrect background PIN",
        message = "Artha was unable to unlock Bank Jago with this PIN. Update your 6-digit PIN so background syncing can resume.",
        actionLabel = "Update PIN",
    ))
    else -> emptyList()
}

/** Everything that currently needs attention, kept up to date as settings change. */
class AttentionRepository(providerPreferences: ProviderPreferences, scope: CoroutineScope) {
    val items: StateFlow<List<NeedsAttention>> = combine(
        providerPreferences.importEnabled,
        providerPreferences.jagoPinSet,
        providerPreferences.jagoPinCheck,
        ::jagoAttention,
    ).stateIn(
        scope,
        SharingStarted.Eagerly,
        jagoAttention(providerPreferences.importEnabled.value, providerPreferences.jagoPinSet.value, providerPreferences.jagoPinCheck.value),
    )
}

fun List<NeedsAttention>.forSource(provider: Provider): List<NeedsAttention> = filter { it.provider == provider }
