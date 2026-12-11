package datadog.smoke;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class TestA {
  @Test
  public void test_hello() {
    assertEquals("A", Shared.hello());
  }
}
