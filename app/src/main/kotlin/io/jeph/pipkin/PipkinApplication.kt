package io.jeph.pipkin

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import io.jeph.pipkin.ui.theme.LauncherIcon
import io.jeph.pipkin.ui.theme.PipkinFonts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Only the standalone APK supplies these entry points. */
internal interface AppUpdates {
  @Composable
  fun SettingsRow()

  @Composable
  fun Badge()

  @Composable
  fun Announcement()
}

internal val Context.appUpdates: AppUpdates? get() = applicationContext as? AppUpdates

open class PipkinApplication : Application() {
  internal lateinit var graph: AppGraph
    private set

  override fun onCreate() {
    super.onCreate()
    // The :inference process only hosts a local model and builds none of the app.
    if (getProcessName() != packageName) return
    AppStrings.init(this)
    graph = AppGraph(this)
    // Started with the process rather than the activity, so the fonts are usually loaded by the first frame.
    graph.scope.launch(Dispatchers.Default) { PipkinFonts.preload(this@PipkinApplication) }
    graph.scope.launch(Dispatchers.IO) { LauncherIcon.follow(this@PipkinApplication, graph.preferences.theme) }
  }
}
