package io.jeph.pipkin.updates

import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.os.Build
import androidx.core.content.IntentCompat
import io.jeph.pipkin.R
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext

/** Only PackageInstaller receives the mutable PendingIntent for this private receiver. */
internal class InstallResultReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val app = context.applicationContext as ApkApplication
    app.updater.installer.onResult(intent)
  }
}

/** One install at a time, owned by the updater so rotating the screen doesn't lose Android's result. */
internal class ApkInstaller(private val app: Context) {
  private val packages = app.packageManager.packageInstaller
  private val confirmation = MutableStateFlow<Intent?>(null)
  private var active: Install? = null

  private class Install(val id: Int) {
    val result = CompletableDeferred<Int>()
  }

  /** Keep the verified APK for a retry on cancellation, insufficient space or a device restriction. */
  suspend fun install(apk: File): Int? = try {
    when (submit(apk)) {
      PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> null
      PackageInstaller.STATUS_FAILURE_BLOCKED -> R.string.apk_update_blocked
      else -> R.string.apk_update_install_failed
    }
  } catch (_: IOException) {
    R.string.apk_update_install_failed
  } catch (_: SecurityException) {
    R.string.apk_update_blocked
  }

  private suspend fun submit(apk: File): Int {
    val params = SessionParams(SessionParams.MODE_FULL_INSTALL).apply {
      setAppPackageName(app.packageName)
      setSize(apk.length())
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(SessionParams.USER_ACTION_REQUIRED)
    }
    val install = Install(withContext(Dispatchers.IO) { packages.createSession(params) })
    active = install
    try {
      withContext(Dispatchers.IO) {
        packages.openSession(install.id).use { session ->
          session.openWrite("base.apk", 0, apk.length()).use { output ->
            apk.inputStream().use { it.copyTo(output) }
            session.fsync(output)
          }
          // Android fills in the status twice, first for confirmation and then for the final outcome.
          val callback = PendingIntent.getBroadcast(
            app,
            install.id,
            Intent(app, InstallResultReceiver::class.java),
            PendingIntent.FLAG_MUTABLE,
          )
          session.commit(callback.intentSender)
        }
      }
      return install.result.await()
    } finally {
      active = null
      confirmation.value = null
      if (!install.result.isCompleted) packages.abandonSession(install.id)
    }
  }

  fun onResult(intent: Intent) {
    val install = active ?: return
    if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != install.id) return
    val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
    if (status != PackageInstaller.STATUS_PENDING_USER_ACTION) {
      install.result.complete(status)
      return
    }
    val prompt = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
    if (prompt == null) blocked(install) else confirmation.value = prompt
  }

  /** Launch only from the resumed updates page, never from a background broadcast. */
  suspend fun showConfirmation(activity: Activity) {
    confirmation.filterNotNull().collect { prompt ->
      val install = active ?: return@collect
      confirmation.value = null
      try {
        activity.startActivity(prompt)
      } catch (_: ActivityNotFoundException) {
        blocked(install)
      } catch (_: SecurityException) {
        blocked(install)
      }
    }
  }

  private fun blocked(install: Install) {
    install.result.complete(PackageInstaller.STATUS_FAILURE_BLOCKED)
    packages.abandonSession(install.id)
  }
}
