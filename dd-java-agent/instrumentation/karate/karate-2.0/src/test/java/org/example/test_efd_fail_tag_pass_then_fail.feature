Feature: test efd fail tag pass then fail

  @fail
  Scenario: flaky fail-tag scenario
    * Java.type('org.example.Flaky').failThenPass()
