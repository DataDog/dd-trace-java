package org.example;

import com.intuit.karate.junit5.Karate;

public class TestFailedThenAbortEfdKarate {

  @Karate.Test
  public Karate testFailThenAbort() {
    return Karate.run("classpath:org/example/test_efd_fail_then_abort.feature");
  }
}
