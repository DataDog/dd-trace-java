package org.example;

import com.intuit.karate.junit5.Karate;

public class TestFailedVerySlowEfdKarate {

  @Karate.Test
  public Karate testSlowFail() {
    return Karate.run("classpath:org/example/test_efd_very_slow_fail.feature");
  }
}
