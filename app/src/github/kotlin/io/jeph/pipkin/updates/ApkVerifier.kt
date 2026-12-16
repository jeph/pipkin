package io.jeph.pipkin.updates

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import java.io.File
import java.security.MessageDigest

/** Check again before handing a previously downloaded APK to the installer. */
internal fun GitHubRelease.verify(context: Context, file: File) {
  verifyContents(file)
  val packages = context.packageManager
  val flags = PackageManager.GET_SIGNING_CERTIFICATES
  val apk = packages.getPackageArchiveInfo(file.absolutePath, flags)
    ?: throw SecurityException("Unreadable or unsigned APK")
  if (apk.packageName != context.packageName || apk.longVersionCode != code.toLong() || apk.versionName != version) {
    throw SecurityException("APK does not match the Pipkin release")
  }
  val installed = try {
    packages.getPackageInfo(context.packageName, flags)
  } catch (e: PackageManager.NameNotFoundException) {
    throw SecurityException("Cannot read installed Pipkin package", e)
  }
  if (apk.longVersionCode <= installed.longVersionCode) throw SecurityException("APK is no longer an update")
  if (apk.signers() != installed.signers()) throw SecurityException("Pipkin signing certificates differ")
}

// Compare all current signers. A previously trusted certificate in the rotation history isn't sufficient.
private fun PackageInfo.signers(): Set<Signature> = signingInfo?.apkContentsSigners?.toSet()?.takeIf { it.isNotEmpty() }
  ?: throw SecurityException("Missing signing certificates")

internal fun GitHubRelease.verifyContents(file: File) {
  if (file.length() != size) throw SecurityException("Unexpected APK size")
  val digest = MessageDigest.getInstance("SHA-256")
  file.forEachBlock(64 * 1024) { bytes, count -> digest.update(bytes, 0, count) }
  if (digest.digest().toHexString() != sha256) throw SecurityException("Unexpected APK digest")
}
