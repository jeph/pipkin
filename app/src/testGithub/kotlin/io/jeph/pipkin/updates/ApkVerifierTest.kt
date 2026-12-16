package io.jeph.pipkin.updates

import java.security.MessageDigest
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkVerifierTest {
  @get:Rule
  val folder = TemporaryFolder()

  @Test
  fun rejectsAnIncorrectSizeAndDetectsSameLengthChangesToAStagedApk() {
    val bytes = ByteArray(131_073) { it.toByte() }
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    val release = GitHubRelease(10, bytes.size.toLong(), hash, "")
    val file = folder.newFile()
    file.writeBytes(bytes)
    release.verifyContents(file)
    assertThrows(SecurityException::class.java) { release.copy(size = release.size + 1).verifyContents(file) }
    bytes[bytes.lastIndex]++
    file.writeBytes(bytes)
    assertThrows(SecurityException::class.java) { release.verifyContents(file) }
  }
}
