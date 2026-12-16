package io.jeph.pipkin.updates

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class GitHubReleaseTest {
  private val hash = "a9".repeat(32)

  private fun apk() = JSONObject()
    .put("name", "pipkin-v0.0.10.apk")
    .put("size", 123)
    .put("digest", "sha256:$hash")

  private fun metadata(asset: JSONObject = apk()) = JSONObject()
    .put("draft", false)
    .put("prerelease", false)
    .put("tag_name", "v0.0.10")
    .put("assets", JSONArray().put(JSONObject().put("name", "SHA256SUMS")).put(asset))

  @Test
  fun comparesCodesNumericallyAndKeepsTheChangesFromGeneratedNotes() {
    val notes = "## What's Changed\r\n* Fix uploads\r\n\r\n## New Contributors\r\n* @user\r\n**Full Changelog**: link"
    val json = metadata().put("body", notes).toString()
    assertEquals(GitHubRelease(10, 123, hash, "* Fix uploads"), parseRelease(json, 9))
    assertNull(parseRelease(json, 10))
    assertNull(parseRelease(json, Long.MAX_VALUE))
    val linkOnly = metadata().put("body", "**Full Changelog**: link")
    assertEquals("", parseRelease(linkOnly.toString(), 9)?.notes)
  }

  @Test
  fun onlyExplicitlyStableCanonicalVersionsQualify() {
    for (tag in listOf("v0.0.0", "v0.0.01", "0.0.1", "v0.0.1-beta", "v0.1.1", "v0.0.2147483648")) {
      val json = metadata(apk().put("name", "pipkin-$tag.apk")).put("tag_name", tag)
      assertThrows(tag, SecurityException::class.java) { parseRelease(json.toString(), 0) }
    }
    for (flag in listOf("draft", "prerelease")) {
      for (value in listOf(true, "false", JSONObject.NULL)) {
        val json = metadata().put(flag, value)
        assertThrows(SecurityException::class.java) { parseRelease(json.toString(), 9) }
      }
    }
  }

  @Test
  fun requiresOneExactApkEvenWhenOtherAssetsExist() {
    val missing = metadata(apk().put("name", "pipkin-v0.0.9.apk"))
    val duplicate = metadata()
    duplicate.getJSONArray("assets").put(apk())
    for (text in listOf("{", missing.toString(), duplicate.toString())) {
      assertThrows(SecurityException::class.java) { parseRelease(text, 9) }
    }
  }

  @Test
  fun rejectsUnboundedOrCoercedSizesAndMissingOrMalformedDigests() {
    for (size in listOf(0, -1, 123.5, "123", 512L * 1024 * 1024 + 1, Long.MAX_VALUE)) {
      val json = metadata(apk().put("size", size))
      assertThrows(SecurityException::class.java) { parseRelease(json.toString(), 9) }
    }
    for (digest in listOf(JSONObject.NULL, hash, "sha1:$hash", "sha256:abc", "sha256:${"g".repeat(64)}")) {
      val json = metadata(apk().put("digest", digest))
      assertThrows(SecurityException::class.java) { parseRelease(json.toString(), 9) }
    }
  }
}
