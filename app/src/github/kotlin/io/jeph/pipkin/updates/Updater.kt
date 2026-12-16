package io.jeph.pipkin.updates

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import io.jeph.pipkin.R
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield

internal class UpdateProvider : FileProvider()

/** One operation at a time across the settings page and both jobs. Only the main thread publishes state. */
internal class Updater(private val app: Context, private val scope: CoroutineScope) {
  private val store = UpdateStore(app)
  private val schedule = UpdateSchedule(app)
  private val notice = UpdateNotice(app)
  private val updates = MutableStateFlow(store.restore())
  val state = updates.asStateFlow()
  private var current: UpdateState by updates::value
  private var scheduled: Job? = null

  init {
    schedule.refresh(current)
    if (!current.announce) notice.cancel()
  }

  fun configure(checks: Boolean, downloads: Boolean) {
    store.configure(checks, downloads)
    current = current.copy(checks = checks, downloads = downloads, announce = checks && current.announce)
    if (!checks) notice.cancel()
    if (!checks || (!downloads && current.phase == UpdatePhase.DOWNLOADING)) scheduled?.cancel()
    schedule.refresh(current)
  }

  fun acknowledge() {
    current.release?.let(store::acknowledge)
    current = current.copy(announce = false)
    notice.cancel()
  }

  fun startScheduled(download: Boolean, finished: (Boolean) -> Unit): Boolean {
    if (!current.checks || (download && !current.downloadPending)) return false
    val blocked = if (download) !schedule.onWifi() else current.nextCheck > System.currentTimeMillis()
    if (current.phase != UpdatePhase.IDLE || blocked) {
      scope.launch {
        yield()
        finished(true)
      }
    } else if (download) {
      download(finished)
    } else {
      check(finished)
    }
    return true
  }

  fun stopScheduled(download: Boolean) {
    if (download == (current.phase == UpdatePhase.DOWNLOADING)) scheduled?.cancel()
  }

  fun check(finished: ((Boolean) -> Unit)? = null) {
    val started = System.currentTimeMillis()
    if (current.phase != UpdatePhase.IDLE || started < current.nextCheck) return
    if (finished == null) {
      store.manual(started)
      current = current.copy(nextCheck = nextManualCheck(started, started))
    }
    operate(UpdatePhase.CHECKING, finished) {
      val latest = withContext(Dispatchers.IO) { latestRelease(store.installedCode) }
      val previous = current.release
      if (previous != null && previous.sha256 != latest?.sha256) store.apk(previous).delete()
      val now = System.currentTimeMillis()
      store.save(latest, now)
      val announce = latest != null && finished != null && current.checks && !store.seen(latest)
      current = current.copy(
        checked = now,
        release = latest,
        ready = latest != null && store.apk(latest).isFile,
        announce = announce,
      )
      if (latest != null && announce) notice.show(latest) else acknowledge()
      schedule.refresh(current)
    }
  }

  fun download(finished: ((Boolean) -> Unit)? = null) {
    val release = current.release ?: return
    if (current.ready) return
    operate(UpdatePhase.DOWNLOADING, finished) {
      withContext(Dispatchers.IO) {
        store.stage(release) { partial ->
          var last = -1
          release.download(partial) { percent ->
            ensureActive()
            if (percent != last) {
              if (finished != null && !schedule.onWifi()) throw InterruptedIOException()
              last = percent
              launch(Dispatchers.Main) { current = current.copy(progress = percent) }
            }
          }
          release.verify(app, partial)
          ensureActive()
        }
      }
      current = current.copy(ready = true)
      if (finished == null) schedule.refresh(current)
    }
  }

  fun install(context: Context) {
    val release = current.release ?: return
    if (!current.ready || current.phase != UpdatePhase.IDLE) return
    if (!app.packageManager.canRequestPackageInstalls()) {
      open(context, Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${app.packageName}".toUri()))
      return
    }
    operate(UpdatePhase.VERIFYING, null) {
      val apk = store.apk(release)
      withContext(Dispatchers.IO) { release.verify(app, apk) }
      if (context is Activity && context.hasWindowFocus()) open(context, installer(apk))
    }
  }

  private fun installer(apk: File): Intent {
    val uri = FileProvider.getUriForFile(app, "${app.packageName}.updates", apk)
    return Intent(Intent.ACTION_VIEW)
      .setDataAndType(uri, "application/vnd.android.package-archive")
      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
  }

  private fun open(context: Context, intent: Intent) {
    try {
      context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
      current = current.copy(error = R.string.apk_update_blocked)
    } catch (_: SecurityException) {
      current = current.copy(error = R.string.apk_update_blocked)
    }
  }

  private fun operate(phase: UpdatePhase, finished: ((Boolean) -> Unit)?, action: suspend () -> Unit) {
    if (current.phase != UpdatePhase.IDLE) return
    current = current.copy(phase = phase, error = null)
    val operation = scope.launch {
      var retry = false
      try {
        action()
      } catch (_: IOException) {
        retry = true
        if (isActive) failed(phase, integrityFailure = false)
      } catch (_: SecurityException) {
        if (isActive) failed(phase, integrityFailure = true)
      } finally {
        scheduled = null
        current = current.copy(phase = UpdatePhase.IDLE, progress = 0)
        if (isActive) finished?.invoke(retry)
      }
    }
    if (finished != null) scheduled = operation
  }

  private fun failed(phase: UpdatePhase, integrityFailure: Boolean) {
    if (phase == UpdatePhase.VERIFYING) {
      current.release?.let { store.apk(it).delete() }
      current = current.copy(ready = false)
    }
    val message = when {
      integrityFailure -> R.string.apk_update_unverified
      phase == UpdatePhase.CHECKING -> R.string.apk_update_check_failed
      phase == UpdatePhase.DOWNLOADING -> R.string.apk_update_download_failed
      else -> R.string.apk_update_missing
    }
    current = current.copy(error = message)
  }
}
