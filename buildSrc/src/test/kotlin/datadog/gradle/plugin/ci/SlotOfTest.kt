package datadog.gradle.plugin.ci

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import kotlin.math.abs

class SlotOfTest {
  private val jdbc = ":dd-java-agent:instrumentation:jdbc"
  private val ratpack = ":dd-java-agent:instrumentation:ratpack-1.5"
  private val webflux = ":dd-java-agent:instrumentation:spring:spring-webflux:spring-webflux-5.0"
  private val other = ":dd-java-agent:instrumentation:pekko:pekko-http-1.0"

  private fun hashed(path: String, totalSlots: Int) = abs(path.hashCode() % totalSlots) + 1

  @Test
  fun `pinned projects get their fixed slot out of 6`() {
    assertThat(slotOf(jdbc, 6)).isEqualTo(4)
    assertThat(slotOf(ratpack, 6)).isEqualTo(4)
    assertThat(slotOf(webflux, 6)).isEqualTo(6)
  }

  @Test
  fun `pins move the projects off their hashed slot`() {
    assertThat(hashed(jdbc, 6)).isEqualTo(3)
    assertThat(hashed(ratpack, 6)).isEqualTo(5)
    assertThat(hashed(webflux, 6)).isEqualTo(5)
  }

  @Test
  fun `other projects and other slot counts keep the hashed slot`() {
    assertThat(slotOf(other, 6)).isEqualTo(hashed(other, 6))
    for (totalSlots in listOf(1, 2, 4, 8, 12)) {
      for (path in listOf(jdbc, ratpack, webflux, other)) {
        assertThat(slotOf(path, totalSlots)).isEqualTo(hashed(path, totalSlots))
      }
    }
  }

  @Test
  fun `every slot is within range`() {
    for (totalSlots in 1..12) {
      for (path in listOf(jdbc, ratpack, webflux, other)) {
        assertThat(slotOf(path, totalSlots)).isBetween(1, totalSlots)
      }
    }
  }
}
