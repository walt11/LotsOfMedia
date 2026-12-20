package net.jwalter.lotsofmedia.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.plex.JellyfinAuth

/** Sign in to a Jellyfin server: find it by address, then a username and password or Quick Connect. */
@Composable
fun JellyfinSignInSheet(onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var address by remember { mutableStateOf("") }
    var info by remember { mutableStateOf<JellyfinAuth.ServerInfo?>(null) }
    var quickConnect by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var code by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var poll by remember { mutableStateOf<Job?>(null) }
    DisposableEffect(Unit) { onDispose { poll?.cancel() } }

    fun run(block: suspend () -> Unit) {
        working = true; error = null
        scope.launch {
            try { block() } catch (e: Exception) { error = e.message ?: "Something went wrong." }
            working = false
        }
    }
    fun finish(server: net.jwalter.lotsofmedia.plex.PlexServer) = scope.launch { AppState.addJellyfinServer(server); onClose() }

    Column(Modifier.fillMaxSize().background(Cinema.background)) {
        PageBar("Jellyfin", onBack = onClose)
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            val server = info
            if (server == null) {
                FormSection("Server", "The address of your Jellyfin server, such as 192.168.1.20:8096 or https://jellyfin.example.com.") {
                    FormColumn { FormField(address, { address = it }, "Address", keyboard = KeyboardType.Uri) }
                }
                FormSection {
                    FormRow("Continue", color = Cinema.accent, enabled = address.isNotBlank() && !working, onClick = {
                        run {
                            val i = JellyfinAuth.info(address)
                            quickConnect = false
                            info = i
                        }
                    })
                }
            } else {
                FormSection("Server") {
                    FormRow(server.name, value = "Jellyfin ${server.version}")
                    FormDivider()
                    FormRow("Change Server", color = Cinema.accent, onClick = { poll?.cancel(); info = null; code = null })
                }
                FormSection {
                    FormToggle("Use Quick Connect", quickConnect) { quickConnect = it; code = null; poll?.cancel() }
                }
                if (!quickConnect) {
                    FormSection("Account") {
                        FormColumn {
                            FormField(username, { username = it }, "Username")
                            FormField(password, { password = it }, "Password", secret = true)
                        }
                    }
                    FormSection {
                        FormRow("Sign In", color = Cinema.accent, enabled = username.isNotBlank() && !working, onClick = {
                            run { finish(JellyfinAuth.signIn(server, username.trim(), password)) }
                        })
                    }
                } else {
                    FormSection(footer = "Enter this code in the Jellyfin app or web page under your profile → Quick Connect.") {
                        val c = code
                        if (c == null) FormRow("Get Code", color = Cinema.accent, enabled = !working, onClick = {
                            run {
                                if (!JellyfinAuth.quickConnectEnabled(server)) throw Exception("Quick Connect is turned off on this server.")
                                val qc = JellyfinAuth.startQuickConnect(server)
                                code = qc.code
                                poll = scope.launch {
                                    try {
                                        while (true) {
                                            delay(2_000)
                                            if (JellyfinAuth.checkQuickConnect(server, qc)) { finish(JellyfinAuth.signIn(server, qc)); break }
                                        }
                                    } catch (e: Exception) { if (e !is kotlinx.coroutines.CancellationException) { error = e.message; code = null } }
                                }
                            }
                        })
                        else Text(c, color = Color.White, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 34.sp,
                            modifier = Modifier.fillMaxWidth().padding(20.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
            }
            if (working) CircularProgressIndicator(color = Cinema.accent, modifier = Modifier.padding(16.dp).size(24.dp).align(Alignment.CenterHorizontally))
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 28.dp)) }
        }
    }
}
