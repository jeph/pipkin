package io.jeph.pipkin.updates

import android.content.Context
import androidx.core.content.edit
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

internal enum class UpdatePhase { IDLE, CHECKING, DOWNLOADING, VERIFYING, INSTALLING }

internal data class UpdateState(
  val installed: String,
  val checks: Boolean,
  val downloads: Boolean,
  val checked: Long?,
  val nextCheck: Long,
  val release: GitHubRelease?,
  val ready: Boolean,
  val announce: Boolean,
  val phase: UpdatePhase = UpdatePhase.IDLE,
  val progress: Int = 0,
  val error: Int? = null,
) {
  val downloadPending: Boolean get() = checks && downloads && release != null && !ready
}

internal fun nextManualCheck(last: Long, now: Long): Long {
  val next = last + TimeUnit.MINUTES.toMillis(1)
  return if (last > 0 && now in last until next) next else 0
}

internal class UpdateStore(context: Context) {
  private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
  private val installed = context.packageManager.getPackageInfo(context.packageName, 0)
  val installedCode = installed.longVersionCode
  private val directory = File(context.cacheDir, "updates")

  fun restore(): UpdateState {
    val code = prefs.getInt("code", 0)
    val release = if (code > installedCode) {
      GitHubRelease(
        code,
        prefs.getLong("size", 0),
        prefs.getString("digest", null).orEmpty(),
        prefs.getString("notes", null).orEmpty(),
      )
    } else {
      null
    }
    val retained = release?.let(::apk)
    directory.listFiles()?.forEach { if (it != retained) it.delete() }
    val checks = prefs.getBoolean("checks", true)
    return UpdateState(
      installed = installed.versionName.orEmpty(),
      checks = checks,
      downloads = prefs.getBoolean("downloads", true),
      checked = prefs.getLong("checked", 0).takeIf { it > 0 && prefs.getLong("installed", 0) == installedCode },
      nextCheck = nextManualCheck(prefs.getLong("manual", 0), System.currentTimeMillis()),
      release = release,
      ready = retained?.isFile == true,
      announce = checks && release != null && !seen(release),
    )
  }

  fun configure(checks: Boolean, downloads: Boolean) = prefs.edit {
    putBoolean("checks", checks)
    putBoolean("downloads", downloads)
  }

  fun manual(now: Long) = prefs.edit { putLong("manual", now) }

  fun seen(release: GitHubRelease): Boolean = prefs.getInt("seen", 0) == release.code

  fun acknowledge(release: GitHubRelease) = prefs.edit { putInt("seen", release.code) }

  fun save(release: GitHubRelease?, now: Long) = prefs.edit {
    putLong("installed", installedCode)
    putLong("checked", now)
    putInt("code", release?.code ?: 0)
    putLong("size", release?.size ?: 0)
    putString("digest", release?.sha256)
    putString("notes", release?.notes)
  }

  fun apk(release: GitHubRelease): File = File(directory, "${release.sha256}.apk")

  /** A stopped job or a failed verification must never leave an installable file. */
  fun stage(release: GitHubRelease, write: (File) -> Unit) {
    directory.mkdirs()
    val partial = File.createTempFile("update", ".apk", directory)
    try {
      write(partial)
      if (!partial.renameTo(apk(release))) throw IOException("Cannot save update")
    } finally {
      partial.delete()
    }
  }
}
