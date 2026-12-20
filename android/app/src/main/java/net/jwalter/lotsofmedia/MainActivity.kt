package net.jwalter.lotsofmedia

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import net.jwalter.lotsofmedia.app.AppState
import net.jwalter.lotsofmedia.ui.CinemaTheme
import net.jwalter.lotsofmedia.ui.RootScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG && intent.getBooleanExtra("liveSample", false)) net.jwalter.lotsofmedia.livetv.LiveTVStore.sampleRequested = true
        if (savedInstanceState == null) AppState.bootstrap()
        if (BuildConfig.DEBUG && intent.getBooleanExtra("autoProbe", false)) runCatching {
            Class.forName("net.jwalter.lotsofmedia.AutoProbe").getMethod("start", android.content.Context::class.java).invoke(null, applicationContext)
        }
        if (savedInstanceState == null) net.jwalter.lotsofmedia.app.LinkRouter.open(intent?.data)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { AppState.refreshContentIfStale() }
        })
        setContent { CinemaTheme { RootScreen() } }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        net.jwalter.lotsofmedia.app.LinkRouter.open(intent.data)
    }
}
