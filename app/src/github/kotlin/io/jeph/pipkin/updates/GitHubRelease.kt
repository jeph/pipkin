package io.jeph.pipkin.updates

import org.json.JSONException
import org.json.JSONObject

private const val MAX_APK_BYTES = 512L * 1024 * 1024
private val sha256Pattern = Regex("[0-9a-f]{64}")

internal data class GitHubRelease(val code: Int, val size: Long, val sha256: String, val notes: String) {
  val version: String = "0.0.$code"

  init {
    if (code <= 0 || size !in 1..MAX_APK_BYTES || !sha256Pattern.matches(sha256)) {
      throw SecurityException("Invalid Pipkin APK metadata")
    }
  }
}

/** release.yml uses the same number for the tag's last component and the APK's version code. */
internal fun parseRelease(metadata: String, installedCode: Long): GitHubRelease? {
  try {
    val release = JSONObject(metadata)
    val tag = release.getString("tag_name")
    val code = tag.removePrefix("v0.0.").toIntOrNull()
    val stable = release.opt("draft") == false && release.opt("prerelease") == false
    if (!stable || code == null || code <= 0 || tag != "v0.0.$code") {
      throw SecurityException("Expected a stable Pipkin release")
    }
    if (code <= installedCode) return null

    val assets = release.getJSONArray("assets")
    val name = "pipkin-$tag.apk"
    val apk = (0 until assets.length()).asSequence()
      .map(assets::getJSONObject)
      .singleOrNull { it.opt("name") == name }
      ?: throw SecurityException("Missing or ambiguous Pipkin APK")
    // JSONObject.getLong would also accept a string or silently round a fractional size.
    val size = when (val bytes = apk.get("size")) {
      is Int -> bytes.toLong()
      is Long -> bytes
      else -> throw SecurityException("Invalid APK size")
    }
    val digest = apk.getString("digest")
    if (!digest.startsWith("sha256:")) throw SecurityException("Expected a SHA-256 digest")
    return GitHubRelease(code, size, digest.substringAfter(':').lowercase(), notes(release.opt("body") as? String))
  } catch (e: JSONException) {
    throw SecurityException("Invalid GitHub release", e)
  }
}

// gh release create --generate-notes may produce only a comparison link when there were no pull requests.
private fun notes(body: String?): String = body.orEmpty().trim()
  .removePrefix("## What's Changed")
  .substringBefore("## New Contributors")
  .substringBefore("**Full Changelog**")
  .trim()
  .take(4000)
