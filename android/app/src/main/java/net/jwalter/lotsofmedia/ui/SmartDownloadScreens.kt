package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.downloads.SmartDownloadRule
import net.jwalter.lotsofmedia.downloads.SmartDownloads
import net.jwalter.lotsofmedia.plex.Kind
import net.jwalter.lotsofmedia.plex.PlexMetadata

/** Per-show "keep the next N episodes downloaded" control, on show and season pages. */
@Composable
fun SmartDownloadControl(item: PlexMetadata) {
    val sid = AppState.selectedServerID ?: return
    val showKey = (if (item.kind == Kind.SHOW) item.ratingKey else item.parentRatingKey) ?: return
    val showTitle = if (item.kind == Kind.SHOW) item.title else item.parentTitle ?: item.title
    val rule = SmartDownloads.rules.let { SmartDownloads.rule(sid, showKey) }
    var open by remember { mutableStateOf(false) }
    fun check(on: Boolean): @Composable (() -> Unit)? = if (on) ({ Icon(Icons.Default.Check, null, tint = Cinema.accent) }) else null
    Box(Modifier.padding(top = 4.dp)) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Cinema.surface).clickable { open = true }.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.AutoFixHigh, null, tint = if (rule == null) Cinema.muted else Cinema.accent)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("Smart Download", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Text(rule?.let { r -> "Keeping next ${r.keepCount} unwatched" + (if (r.includeSpecials) " incl. specials" else "") + (if (r.deleteWatched) " · deletes watched" else "") }
                    ?: "Automatically keep upcoming episodes downloaded", color = Cinema.muted, fontSize = 12.sp)
            }
            Icon(Icons.Default.UnfoldMore, null, tint = Cinema.muted, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(open, { open = false }) {
            Text("KEEP DOWNLOADED", color = Cinema.muted, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            DropdownMenuItem(text = { Text("Off") }, trailingIcon = check(rule == null), onClick = { open = false; rule?.let { SmartDownloads.remove(it.id) } })
            SmartDownloads.keepChoices.forEach { n ->
                DropdownMenuItem(text = { Text("Next $n unwatched episode${if (n == 1) "" else "s"}") }, trailingIcon = check(rule?.keepCount == n), onClick = {
                    open = false
                    SmartDownloads.set(SmartDownloadRule(sid, showKey, showTitle, if (item.kind == Kind.SHOW) item.thumb else item.parentThumb, n,
                        rule?.deleteWatched ?: true, rule?.includeSpecials ?: false))
                })
            }
            if (rule != null) {
                HorizontalDivider()
                DropdownMenuItem(text = { Text("Delete After Watching") }, trailingIcon = check(rule.deleteWatched),
                    onClick = { open = false; SmartDownloads.set(rule.copy(deleteWatched = !rule.deleteWatched)) })
                DropdownMenuItem(text = { Text("Include Specials") }, trailingIcon = check(rule.includeSpecials),
                    onClick = { open = false; SmartDownloads.set(rule.copy(includeSpecials = !rule.includeSpecials)) })
            }
        }
    }
}

@Composable
fun SmartDownloadsScreen() {
    val rules = SmartDownloads.all()
    Column(Modifier.fillMaxSize()) {
        PageBar("Smart Downloads")
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            if (rules.isEmpty()) item {
                EmptyState("No Smart Downloads", Icons.Default.AutoFixHigh, "Open a TV show and tap Smart Download to keep its next episodes downloaded automatically.")
            }
            items(rules, key = { it.id }) { rule ->
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PlexImage(rule.showThumb, 120, 180, Modifier.size(40.dp, 60.dp).clip(RoundedCornerShape(4.dp)), icon = Icons.Default.Tv)
                        Spacer(Modifier.width(12.dp))
                        Text(rule.showTitle, color = Color.White, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        IconButton(onClick = { SmartDownloads.remove(rule.id) }) { Icon(Icons.Default.Delete, "Remove", tint = Color(0xFFFF6B6B)) }
                    }
                    Spacer(Modifier.size(8.dp))
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        SmartDownloads.keepChoices.forEachIndexed { i, n ->
                            SegmentedButton(selected = rule.keepCount == n, onClick = { SmartDownloads.set(rule.copy(keepCount = n)) },
                                shape = SegmentedButtonDefaults.itemShape(i, SmartDownloads.keepChoices.size),
                                colors = SegmentedButtonDefaults.colors(activeContainerColor = Cinema.accent, activeContentColor = Color.Black,
                                    inactiveContainerColor = Color.Transparent, inactiveContentColor = Color.White,
                                    activeBorderColor = Cinema.border, inactiveBorderColor = Cinema.border)) { Text("Next $n") }
                        }
                    }
                    Row(Modifier.fillMaxWidth().clickable { SmartDownloads.set(rule.copy(deleteWatched = !rule.deleteWatched)) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("Delete after watching", color = Color.White, modifier = Modifier.weight(1f))
                        Switch(rule.deleteWatched, { SmartDownloads.set(rule.copy(deleteWatched = it)) },
                            colors = SwitchDefaults.colors(checkedTrackColor = Cinema.accent, checkedThumbColor = Color.Black))
                    }
                }
                HorizontalDivider(color = Cinema.border)
            }
        }
    }
}
