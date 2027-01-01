package org.example;

import com.intuit.karate.junit5.Karate;

public class TestSucceedThenFailEfdKarate {

  @Karate.Test
  public Karate testFlaky() {
    return Karate.run("classpath:org/example/test_efd_pass_then_fail.feature");
  }
}
