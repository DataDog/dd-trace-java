package datadog.smoke;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class TestB {
  @Test
  public void test_hello() {
    assertEquals("B", Shared.hello());
  }

  @Test
  public void test_extra() {
    assertEquals(1, Shared.extra(1));
  }
}
