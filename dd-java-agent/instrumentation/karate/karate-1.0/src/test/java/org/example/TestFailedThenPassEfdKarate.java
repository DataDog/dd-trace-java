package org.example;

import com.intuit.karate.junit5.Karate;

public class TestFailedThenPassEfdKarate {

  @Karate.Test
  public Karate testFlaky() {
    return Karate.run("classpath:org/example/test_efd_fail_then_pass.feature");
  }
}
