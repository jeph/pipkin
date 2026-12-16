package io.jeph.pipkin.updates

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI

private val latest = URI("https://api.github.com/repos/jeph/pipkin/releases/latest")
private val assetHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com")

internal fun latestRelease(installedCode: Long): GitHubRelease? = github(latest) { input ->
  val metadata = ByteArrayOutputStream()
  input.copyResponse(metadata, 1L..1024L * 1024)
  parseRelease(metadata.toString("UTF-8"), installedCode)
}

internal fun GitHubRelease.download(destination: File, progress: (Int) -> Unit) {
  progress(0)
  // Derive the download URL from the version even when the release came from disk.
  github(URI("https://github.com/jeph/pipkin/releases/download/v$version/pipkin-v$version.apk")) { input ->
    destination.outputStream().use { input.copyResponse(it, size..size, progress) }
  }
  progress(100)
}

private inline fun <T> github(source: URI, read: (InputStream) -> T): T? {
  var uri = source
  repeat(5) {
    val connection = uri.toURL().openConnection() as HttpURLConnection
    try {
      connection.instanceFollowRedirects = false
      connection.useCaches = false
      connection.connectTimeout = 15_000
      connection.readTimeout = 30_000
      connection.setRequestProperty("User-Agent", "Pipkin-Android")
      when (val status = connection.responseCode) {
        200 -> return connection.inputStream.use(read)

        301, 302, 303, 307, 308 -> {
          if (source == latest) throw SecurityException("Unexpected release API redirect")
          uri = uri.assetRedirect(connection.getHeaderField("Location"))
        }

        404 -> if (source == latest) return null else throw IOException("APK unavailable")

        else -> throw IOException("GitHub returned HTTP $status")
      }
    } finally {
      connection.disconnect()
    }
  }
  throw SecurityException("Too many APK redirects")
}

internal fun URI.assetRedirect(location: String?): URI {
  if (location.isNullOrBlank()) throw SecurityException("Missing APK redirect")
  val target = try {
    resolve(location)
  } catch (e: IllegalArgumentException) {
    throw SecurityException("Malformed APK redirect", e)
  }
  // Match the entire authority to exclude credentials and alternate ports as well as foreign hosts.
  if (target.scheme != "https" || target.rawAuthority !in assetHosts) throw SecurityException("Unsafe APK redirect")
  return target
}

internal fun InputStream.copyResponse(output: OutputStream, bytes: LongRange, progress: ((Int) -> Unit)? = null) {
  val buffer = ByteArray(64 * 1024)
  var received = 0L
  while (true) {
    val count = read(buffer)
    if (count < 0) break
    received += count
    if (received > bytes.last) throw SecurityException("Oversized GitHub response")
    output.write(buffer, 0, count)
    // Even an unchanged percentage lets a scheduled download stop promptly when it loses Wi-Fi.
    if (received < bytes.last) progress?.invoke((received * 100 / bytes.last).toInt())
  }
  if (received < bytes.first) throw SecurityException("Incomplete GitHub response")
}
