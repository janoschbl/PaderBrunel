package dev.padermodern.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.rounded.Place
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.padermodern.data.RouteStyle
import dev.padermodern.data.Station
import dev.padermodern.data.ThemeMode
import dev.padermodern.data.hhmm
import dev.padermodern.ui.AppViewModel
import dev.padermodern.ui.components.PageHeader
import dev.padermodern.ui.components.Segmented
import dev.padermodern.ui.components.RouteText
import dev.padermodern.ui.components.StatusBarScrim
import kotlin.math.abs

private val TransferOptions = listOf(0, 3, 5, 8, 10)
/** 0 is "Aus": the trip bar is off. */
private val LeadOptions = listOf(0, 10, 30, 60)
private val Inset = 20.dp
private val PillModifier = Modifier.fillMaxWidth().padding(horizontal = Inset, vertical = 8.dp)

/** Section title on the same 20 dp inset as the page title. */
@Composable
private fun ProfileSection(text: String, first: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = Inset, end = Inset, top = if (first) 4.dp else 28.dp, bottom = 4.dp),
    )
}

@Composable
private fun ProfileHint(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier.padding(horizontal = Inset, vertical = 4.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** One row: optional icon, title with supporting text, trailing control. Text starts on the 20 dp inset when there is no icon. */
@Composable
private fun SettingRow(
    title: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    icon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 64.dp).padding(start = Inset, end = if (trailing != null) 16.dp else Inset, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            ProvideTextStyle(MaterialTheme.typography.bodyLarge) { title() }
            if (supporting != null) Text(supporting, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
    }
}

@Composable
private fun SettingRow(title: String, modifier: Modifier = Modifier, supporting: String? = null, icon: ImageVector? = null, trailing: (@Composable () -> Unit)? = null) =
    SettingRow({ Text(title) }, modifier, supporting, icon, trailing)

@Composable
fun ProfileScreen(vm: AppViewModel, onInfo: () -> Unit, onTrip: (String) -> Unit, onStation: (Station) -> Unit) {
    val store = vm.store
    val trips by store.savedTrips.collectAsState()
    val favorites by store.favorites.collectAsState()
    var settings by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = settings) { settings = false }

    if (settings) {
        SettingsPage(vm, onInfo) { settings = false }
        return
    }

    val remove: @Composable (() -> Unit) -> Unit = { onClick ->
        IconButton(onClick = onClick) { Icon(Icons.Rounded.Close, "Entfernen", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().testTag("saved_list"), contentPadding = PaddingValues(bottom = 24.dp)) {
            item {
                PageHeader(
                    "Profil",
                    actions = { IconButton(onClick = { settings = true }, Modifier.testTag("open_settings")) { Icon(Icons.Rounded.Settings, "Einstellungen") } },
                    subtitle = { Text("Gemerktes", maxLines = 1) },
                )
            }
            item { ProfileSection("Fahrten", first = true) }
            if (trips.isEmpty()) item { ProfileHint("Noch nichts gemerkt. Tippe in den Verbindungsdetails auf den Stern.") }
            else items(trips, key = { "trip_${it.id}" }) { t ->
                val r = vm.routeFor(t)
                SettingRow(
                    title = { RouteText(t.fromName, t.toName, fontWeight = FontWeight.Medium) },
                    supporting = "${dayLabel(r.departureDate)} · ${r.departureDate.hhmm()} – ${r.arrivalDate.hhmm()}",
                    icon = Icons.Rounded.Star,
                    trailing = { remove { store.removeTrip(t.id) } },
                    modifier = Modifier.clickable { onTrip(t.id) },
                )
            }
            item { ProfileSection("Haltestellen") }
            if (favorites.isEmpty()) item { ProfileHint("Noch keine Favoriten. Tippe in den Abfahrten einer Haltestelle auf den Stern.") }
            else items(favorites, key = { "stop_${it.key}" }) { s ->
                SettingRow(
                    title = { Text(s.name.orEmpty(), fontWeight = FontWeight.Medium, maxLines = 1) },
                    supporting = s.locality,
                    icon = Icons.Rounded.Place,
                    trailing = { remove { store.toggleFavorite(s) } },
                    modifier = Modifier.clickable(enabled = s.isRealStop) { onStation(s) },
                )
            }
        }
        StatusBarScrim()
    }
}

@Composable
private fun SettingsPage(vm: AppViewModel, onInfo: () -> Unit, onBack: () -> Unit) {
    val store = vm.store
    val theme by store.themeMode.collectAsState()
    val bar by store.tripBar.collectAsState()
    val lead by store.leadMinutes.collectAsState()
    val prefs by store.tripPrefs.collectAsState()
    val recents by store.recents.collectAsState()
    // older builds stored 15 or 45 from a slider, show the nearest option
    val leadShown = LeadOptions.drop(1).minBy { abs(it - lead) }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().testTag("settings_list"), contentPadding = PaddingValues(bottom = 24.dp)) {
            item { PageHeader("Einstellungen", "App und Verbindungssuche", onBack = onBack) }

            // every setting: title, one pill, a line of explanation
            item { ProfileSection("Darstellung", first = true) }
            item { Segmented(ThemeMode.entries, theme, { it.label }, { store.setThemeMode(it) }, { "theme_${it.name}" }, PillModifier) }

            item { ProfileSection("Verbindungssuche") }
            item { Segmented(RouteStyle.entries, prefs.style, { it.label }, { store.setTripPrefs(prefs.copy(style = it)) }, { "style_${it.name}" }, PillModifier) }
            item { ProfileHint(prefs.style.hint) }

            item { ProfileSection("Umstiegszeit") }
            item {
                // older builds allowed any minute, show the nearest option
                val shown = TransferOptions.minBy { abs(it - prefs.minTransferMin) }
                Segmented(
                    TransferOptions, shown, { "$it" }, { store.setTripPrefs(prefs.copy(minTransferMin = it)) },
                    { "transfer_$it" }, PillModifier, accessibilityLabel = { "$it Minuten" },
                )
                if (shown != prefs.minTransferMin) ProfileHint("Gespeicherter Puffer: ${prefs.minTransferMin} Minuten.")
            }
            item { ProfileHint("Minuten Puffer zwischen Ankunft und Weiterfahrt. Knappere Verbindungen werden nicht angezeigt.") }

            item { ProfileSection("Reisebegleiter") }
            item {
                Segmented(
                    LeadOptions, if (bar) leadShown else 0, { if (it == 0) "Aus" else "$it" },
                    store::setTripBarOption,
                    { "lead_$it" }, PillModifier,
                    accessibilityLabel = { if (it == 0) "Aus" else "$it Minuten vor Abfahrt" },
                )
            }
            item { ProfileHint(if (bar) "Zeigt eine gemerkte Fahrt $lead Minuten vor Abfahrt über der Navigation." else "Gemerkte Fahrten erscheinen nicht über der Navigation.") }

            item { ProfileSection("Mehr") }
            item {
                SettingRow(
                    "Störungen & Liniennetz", icon = Icons.Rounded.Warning,
                    modifier = Modifier.clickable(onClick = onInfo).testTag("open_info"),
                ) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.padding(end = 4.dp)) }
            }
            item {
                SettingRow(
                    "Suchverlauf löschen", supporting = if (recents.isEmpty()) "Leer" else "${recents.size} Orte", icon = Icons.Rounded.History,
                    modifier = Modifier.clickable(enabled = recents.isNotEmpty()) { store.clearRecents() },
                )
            }
            item { SettingRow("PaderModern", supporting = "Inoffizieller Client für die PaderSprinter-Fahrplandaten", icon = Icons.Rounded.Info) }
        }
        StatusBarScrim()
    }
}
