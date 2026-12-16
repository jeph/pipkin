package io.jeph.pipkin.updates

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.jeph.pipkin.AppUpdates
import io.jeph.pipkin.PipkinApplication
import io.jeph.pipkin.appGraph
import io.jeph.pipkin.ui.theme.PipkinTheme
import kotlinx.coroutines.launch

internal class ApkApplication :
  PipkinApplication(),
  AppUpdates {
  lateinit var updater: Updater
    private set

  override fun onCreate() {
    super.onCreate()
    if (getProcessName() == packageName) updater = Updater(this, graph.scope)
  }

  @Composable
  override fun SettingsRow() {
    val context = LocalContext.current
    UpdateRow(updater) { context.startActivity(Intent(context, UpdateActivity::class.java)) }
  }

  @Composable
  override fun Badge() = UpdateBadge(updater)

  @Composable
  override fun Announcement() {
    val context = LocalContext.current
    UpdateAnnouncement(updater) { context.startActivity(Intent(context, UpdateActivity::class.java)) }
  }
}

/** Both Settings and the notification open this page, even before Termux setup. */
internal class UpdateActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    val updater = (application as ApkApplication).updater
    lifecycleScope.launch {
      repeatOnLifecycle(Lifecycle.State.RESUMED) { updater.installer.showConfirmation(this@UpdateActivity) }
    }
    setContent {
      val theme by appGraph.preferences.theme.collectAsStateWithLifecycle()
      PipkinTheme(theme) { UpdateScreen(updater, onBack = ::finish) }
    }
  }
}
