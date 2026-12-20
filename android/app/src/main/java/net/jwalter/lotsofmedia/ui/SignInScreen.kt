package net.jwalter.lotsofmedia.ui

import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Numbers
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.MainActivity
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.PlexAccount

@Composable
fun SignInScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var working by remember { mutableStateOf(false) }
    var linkPin by remember { mutableStateOf<PlexAccount.Pin?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var poll by remember { mutableStateOf<Job?>(null) }
    var page by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { poll?.cancel() } }

    fun startPolling(pin: PlexAccount.Pin, returnToApp: Boolean) {
        poll?.cancel()
        poll = scope.launch {
            // PINs last 15 minutes; check every two seconds.
            repeat(450) {
                delay(2000)
                val token = runCatching { PlexAccount.checkPin(pin.id).authToken }.getOrNull()
                if (token != null) {
                    linkPin = null
                    // Close the browser tab by bringing the app back.
                    if (returnToApp) context.startActivity(Intent(context, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    working = true
                    AppState.signIn(token)
                    working = false
                    return@launch
                }
            }
            linkPin = null
        }
    }

    when (page) {
        "manual" -> { AddServerSheet(onClose = { page = null }); return }
        "jellyfin" -> { JellyfinSignInSheet(onClose = { page = null }); return }
    }

    Box(Modifier.fillMaxSize().background(Cinema.background).statusBarsPadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = 72.dp, bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.VideoLibrary, null, tint = Cinema.accent, modifier = Modifier.size(72.dp))
                Text("LotsOfMedia", style = MaterialTheme.typography.headlineLarge.copy(fontWeight = FontWeight.Bold), color = Color.White)
                Text("Your movies, shows and music. Connect Plex or Jellyfin to make yourself at home.",
                    color = Cinema.muted, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 32.dp))
            }
            val pin = linkPin
            if (pin != null) {
                Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().cardShape(RoundedCornerShape(16.dp)).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Go to plex.tv/link and enter", color = Cinema.muted)
                    SelectionContainer { Text(pin.code, fontSize = 44.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, letterSpacing = 6.sp, color = Color.White) }
                    TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://plex.tv/link"))) }) {
                        Text("Open plex.tv/link", color = Cinema.accent)
                    }
                    CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(24.dp))
                    TextButton(onClick = { poll?.cancel(); linkPin = null }) { Text("Cancel", color = Cinema.accent) }
                }
            } else {
                Column(Modifier.padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = {
                            working = true; error = null
                            scope.launch {
                                try {
                                    val p = PlexAccount.createPin(strong = true)
                                    startPolling(p, returnToApp = true)
                                    CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, Uri.parse(PlexAccount.authUrl(p)))
                                } catch (e: Exception) { error = e.message }
                                working = false
                            }
                        },
                        enabled = !working, modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Cinema.accent, contentColor = Color.Black),
                    ) { Icon(Icons.Default.AccountCircle, null); Spacer(Modifier.size(8.dp)); Text("Sign in with Plex", fontWeight = FontWeight.SemiBold) }

                    OutlinedButton(
                        onClick = {
                            error = null
                            scope.launch {
                                try { val p = PlexAccount.createPin(strong = false); linkPin = p; startPolling(p, returnToApp = false) }
                                catch (e: Exception) { error = e.message }
                            }
                        },
                        enabled = !working, modifier = Modifier.fillMaxWidth().height(50.dp), shape = RoundedCornerShape(14.dp),
                    ) { Icon(Icons.Default.Numbers, null, tint = Cinema.accent); Spacer(Modifier.size(8.dp)); Text("Sign in with a code", color = Cinema.accent) }

                    TextButton(onClick = {
                        working = true; error = null
                        scope.launch {
                            try {
                                val p = PlexAccount.createPin(strong = true)
                                startPolling(p, returnToApp = true)
                                // A private tab doesn't reuse the browser's Plex sign-in.
                                val intent = CustomTabsIntent.Builder().setShowTitle(true).build()
                                intent.intent.putExtra("androidx.browser.customtabs.extra.ENABLE_EPHEMERAL_BROWSING", true)
                                intent.launchUrl(context, Uri.parse(PlexAccount.authUrl(p)))
                            } catch (e: Exception) { error = e.message }
                            working = false
                        }
                    }, enabled = !working) { Text("Use a different Plex account", color = Cinema.accent) }

                    OutlinedButton(onClick = { page = "jellyfin" }, enabled = !working, modifier = Modifier.fillMaxWidth().height(50.dp),
                        shape = RoundedCornerShape(14.dp)) {
                        Icon(Icons.Default.Dns, null, tint = Cinema.accent); Spacer(Modifier.size(8.dp)); Text("Sign in to Jellyfin", color = Cinema.accent)
                    }
                    TextButton(onClick = { page = "manual" }) { Text("Connect to a server manually", color = Cinema.accent) }
                    if (working) CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.size(24.dp))
                }
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 16.dp)) }
        }
    }
}
