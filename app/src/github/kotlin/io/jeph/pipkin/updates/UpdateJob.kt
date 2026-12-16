package io.jeph.pipkin.updates

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import java.util.concurrent.TimeUnit

private const val DAILY_CHECK = 1
private const val WIFI_DOWNLOAD = 2

internal class UpdateSchedule(context: Context) {
  private val scheduler = context.getSystemService(JobScheduler::class.java)
  private val connectivity = context.getSystemService(ConnectivityManager::class.java)
  private val service = ComponentName(context, UpdateJob::class.java)
  private val wifi = NetworkRequest.Builder()
    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    .build()

  // JobScheduler can find eligible Wi-Fi while the app's default connection is still cellular.
  fun onWifi(): Boolean {
    val capabilities = connectivity.getNetworkCapabilities(connectivity.activeNetwork) ?: return false
    return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
      capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
  }

  fun refresh(state: UpdateState) {
    schedule(DAILY_CHECK, state.checks) {
      setPeriodic(TimeUnit.DAYS.toMillis(1))
      setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
    }
    schedule(WIFI_DOWNLOAD, state.downloadPending) { setRequiredNetwork(wifi) }
  }

  private fun schedule(id: Int, enabled: Boolean, configure: JobInfo.Builder.() -> Unit) {
    if (!enabled) {
      scheduler.cancel(id)
    } else if (scheduler.getPendingJob(id) == null) {
      scheduler.schedule(JobInfo.Builder(id, service).setPersisted(true).apply(configure).build())
    }
  }
}

internal class UpdateJob : JobService() {
  private val updater get() = (application as ApkApplication).updater

  override fun onStartJob(params: JobParameters): Boolean =
    updater.startScheduled(params.jobId == WIFI_DOWNLOAD) { retry -> jobFinished(params, retry) }

  override fun onStopJob(params: JobParameters): Boolean {
    updater.stopScheduled(params.jobId == WIFI_DOWNLOAD)
    return true
  }
}
