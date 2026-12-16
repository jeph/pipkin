package io.jeph.pipkin.updates

import android.icu.text.NumberFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.jeph.pipkin.R
import io.jeph.pipkin.ui.components.DialogConfirm
import io.jeph.pipkin.ui.components.PillButton
import io.jeph.pipkin.ui.components.PipkinDialog
import io.jeph.pipkin.ui.components.PipkinMarkdown
import io.jeph.pipkin.ui.components.SimmeringPot
import io.jeph.pipkin.ui.components.StatusDot
import io.jeph.pipkin.ui.settings.Chevron
import io.jeph.pipkin.ui.settings.ErrorPanel
import io.jeph.pipkin.ui.settings.SettingsCaption
import io.jeph.pipkin.ui.settings.SettingsDivider
import io.jeph.pipkin.ui.settings.SettingsPage
import io.jeph.pipkin.ui.settings.SettingsRow
import io.jeph.pipkin.ui.settings.SettingsSection
import io.jeph.pipkin.ui.settings.SettingsSwitch
import io.jeph.pipkin.ui.settings.SmallButton
import io.jeph.pipkin.ui.theme.PipkinTokens
import io.jeph.pipkin.ui.theme.pipkinColors
import kotlinx.coroutines.delay

/** The dot stays on the sidebar's Settings button after the announcement has been dismissed. */
@Composable
internal fun UpdateBadge(updater: Updater) {
  val state by updater.state.collectAsStateWithLifecycle()
  val release = state.release ?: return
  val description = releaseSummary(release, state.ready)
  StatusDot(
    color = pipkinColors.accent,
    modifier = Modifier
      .padding(top = PipkinTokens.Spacing.s2, end = PipkinTokens.Spacing.s2)
      .size(8.dp)
      .semantics { contentDescription = description },
  )
}

@Composable
internal fun UpdateRow(updater: Updater, onOpen: () -> Unit) {
  val state by updater.state.collectAsStateWithLifecycle()
  SettingsRow(
    title = stringResource(R.string.updates_title),
    subtitle = state.release?.let { releaseSummary(it, state.ready) },
    onClick = onOpen,
  ) {
    if (state.release != null) StatusDot(pipkinColors.accent)
    Chevron()
  }
  SettingsDivider()
}

@Composable
internal fun UpdateAnnouncement(updater: Updater, onOpen: () -> Unit) {
  val state by updater.state.collectAsStateWithLifecycle()
  if (!state.announce) return
  val release = state.release ?: return
  PipkinDialog(
    title = releaseSummary(release, state.ready),
    icon = R.drawable.ic_lucide_refresh_cw,
    confirm = DialogConfirm(label = stringResource(R.string.updates_view), onClick = onOpen),
    dismissLabel = stringResource(R.string.updates_dismiss),
    onDismiss = updater::acknowledge,
  )
}

@Composable
private fun releaseSummary(release: GitHubRelease, ready: Boolean): String =
  stringResource(if (ready) R.string.updates_ready else R.string.updates_available, release.version)

@Composable
internal fun UpdateScreen(updater: Updater, onBack: () -> Unit) {
  val state by updater.state.collectAsStateWithLifecycle()
  val release = state.release
  // A manual check can discover a new version while this page is already open.
  LaunchedEffect(updater, release?.version) { updater.acknowledge() }
  SettingsPage(title = stringResource(R.string.updates_title), onBack = onBack) {
    InstalledVersion(state, onCheck = updater::check)
    state.error?.let {
      ErrorPanel(
        title = null,
        message = stringResource(it),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
      )
    }
    if (release != null) ReleaseSection(release, state, updater)
    UpdatePreferences(state, updater)
    if (release != null && release.notes.isNotBlank()) {
      SettingsSection(title = stringResource(R.string.updates_notes)) {
        PipkinMarkdown(markdown = release.notes, modifier = Modifier.padding(PipkinTokens.Spacing.s16))
      }
    }
  }
}

@Composable
private fun InstalledVersion(state: UpdateState, onCheck: () -> Unit) {
  val checking = state.phase == UpdatePhase.CHECKING
  val current = state.checked != null && state.release == null && state.error == null && !checking
  val title = if (current) R.string.updates_current else R.string.updates_installed
  val context = LocalContext.current
  val subtitle = when {
    checking -> stringResource(R.string.updates_checking)

    state.checked == null -> stringResource(R.string.updates_never_checked)

    else -> {
      val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
      val time = DateUtils.formatDateTime(context, state.checked, flags)
      stringResource(R.string.updates_last_checked, time)
    }
  }
  SettingsSection(title = null) {
    SettingsRow(title = stringResource(title, state.installed), subtitle = subtitle) {
      if (checking) {
        SimmeringPot()
      } else {
        CheckButton(state.nextCheck, enabled = state.phase == UpdatePhase.IDLE, onCheck = onCheck)
      }
    }
  }
}

/** Count down only while visible, rounding up until the instant another check is allowed. */
@Composable
private fun CheckButton(nextCheck: Long, enabled: Boolean, onCheck: () -> Unit) {
  val owner = LocalLifecycleOwner.current
  var remaining by remember(nextCheck) { mutableLongStateOf(nextCheck - System.currentTimeMillis()) }
  LaunchedEffect(owner, nextCheck) {
    owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
      remaining = nextCheck - System.currentTimeMillis()
      while (remaining > 0) {
        delay(minOf(remaining, DateUtils.SECOND_IN_MILLIS))
        remaining = nextCheck - System.currentTimeMillis()
      }
    }
  }
  val label = if (remaining > 0) {
    val seconds = (remaining - 1) / DateUtils.SECOND_IN_MILLIS + 1
    stringResource(R.string.updates_check_in, DateUtils.formatElapsedTime(seconds))
  } else {
    stringResource(R.string.updates_check)
  }
  SmallButton(label = label, onClick = onCheck, enabled = enabled && remaining <= 0)
}

@Composable
private fun ReleaseSection(release: GitHubRelease, state: UpdateState, updater: Updater) {
  val context = LocalContext.current
  val spacing = PipkinTokens.Spacing
  val size = Formatter.formatShortFileSize(context, release.size)
  val detail = when (state.phase) {
    UpdatePhase.DOWNLOADING -> {
      val format = NumberFormat.getPercentInstance(LocalConfiguration.current.locales[0])
      val percent = format.format(state.progress / 100.0)
      stringResource(R.string.updates_downloading, percent, size)
    }

    UpdatePhase.VERIFYING -> stringResource(R.string.updates_verifying)

    UpdatePhase.INSTALLING -> stringResource(R.string.apk_update_installing)

    UpdatePhase.CHECKING, UpdatePhase.IDLE -> size
  }
  val installing = state.phase == UpdatePhase.VERIFYING || state.phase == UpdatePhase.INSTALLING
  SettingsSection(title = null) {
    SettingsRow(title = releaseSummary(release, state.ready), subtitle = detail) {
      if (installing) SimmeringPot()
    }
    val inset = Modifier.fillMaxWidth().padding(start = spacing.s16, end = spacing.s16, bottom = spacing.s12)
    if (state.phase == UpdatePhase.DOWNLOADING) {
      LinearProgressIndicator(
        progress = { state.progress / 100f },
        modifier = inset,
        color = pipkinColors.accent,
        trackColor = pipkinColors.surface3,
        drawStopIndicator = {},
      )
    } else if (!installing) {
      if (state.ready) InstallPermission()
      PillButton(
        label = stringResource(if (state.ready) R.string.updates_install else R.string.updates_download),
        onClick = { if (state.ready) updater.install(context) else updater.download() },
        modifier = inset,
        enabled = state.phase == UpdatePhase.IDLE,
      )
    }
  }
}

/** Android returns here after the permission screen. Installation still needs a second tap. */
@Composable
private fun InstallPermission() {
  val context = LocalContext.current
  var needsPermission by remember { mutableStateOf(false) }
  LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
    needsPermission = !context.packageManager.canRequestPackageInstalls()
  }
  if (needsPermission) {
    val spacing = PipkinTokens.Spacing
    SettingsCaption(
      text = stringResource(R.string.updates_permission),
      modifier = Modifier.padding(start = spacing.s12, end = spacing.s12, bottom = spacing.s12),
    )
  }
}

@Composable
private fun UpdatePreferences(state: UpdateState, updater: Updater) {
  SettingsSection(title = stringResource(R.string.updates_automatic)) {
    SettingsRow(
      title = stringResource(R.string.updates_checks),
      subtitle = stringResource(R.string.updates_checks_summary),
      modifier = Modifier.toggleable(
        value = state.checks,
        role = Role.Switch,
        onValueChange = { updater.configure(checks = it, downloads = state.downloads) },
      ),
    ) {
      SettingsSwitch(checked = state.checks)
    }
    SettingsDivider()
    val downloads = state.checks && state.downloads
    SettingsRow(
      title = stringResource(R.string.updates_downloads),
      subtitle = stringResource(R.string.updates_downloads_summary),
      enabled = state.checks,
      modifier = Modifier.toggleable(
        value = downloads,
        enabled = state.checks,
        role = Role.Switch,
        onValueChange = { updater.configure(checks = state.checks, downloads = it) },
      ),
    ) {
      SettingsSwitch(checked = downloads)
    }
  }
  SettingsCaption(text = stringResource(R.string.updates_manual_summary))
}
