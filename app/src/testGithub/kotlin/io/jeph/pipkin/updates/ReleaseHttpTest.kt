package io.jeph.pipkin.updates

import java.io.ByteArrayOutputStream
import java.io.InterruptedIOException
import java.net.URI
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseHttpTest {
  @Test
  fun onlyHttpsRedirectsWithinTheGitHubAssetHostsAreAccepted() {
    val source = URI("https://github.com/jeph/pipkin/releases/download/v0.0.10/pipkin-v0.0.10.apk")
    val target = URI("https://release-assets.githubusercontent.com/asset?key=a%2Fb")
    assertEquals(target, source.assetRedirect(target.toString()))
    val unsafe = listOf(
      null,
      "http://github.com/asset",
      "//github.com.example.org/asset",
      "https://github.com@evil.example/asset",
      "https://evil.example@github.com/asset",
      "https://github.com:8080/asset",
      "https://github.com/bad%",
    )
    for (location in unsafe) {
      assertThrows(SecurityException::class.java) { source.assetRedirect(location) }
    }
  }

  @Test
  fun enforcesTheActualResponseLengthWithoutRelyingOnContentLength() {
    val output = ByteArrayOutputStream()
    assertThrows(SecurityException::class.java) { "extra".byteInputStream().copyResponse(output, 1L..4L) }
    assertTrue(output.size() <= 4)
    assertThrows(SecurityException::class.java) { "cut".byteInputStream().copyResponse(output, 4L..4L) }
  }

  @Test
  fun cancellationCanInterruptTheTransferBeforeTheFirstPercent() {
    val output = ByteArrayOutputStream()
    assertThrows(InterruptedIOException::class.java) {
      "abc".byteInputStream().copyResponse(output, 1000L..1000L) { percent ->
        assertEquals(0, percent)
        throw InterruptedIOException()
      }
    }
  }
}
