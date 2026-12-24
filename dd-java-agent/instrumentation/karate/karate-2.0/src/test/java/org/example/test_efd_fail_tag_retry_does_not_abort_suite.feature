Feature: a suppressed EFD retry leaves the rest of the suite runnable

  @fail
  Scenario: flaky fail-tag scenario
    * configure abortSuiteOnFailure = true
    * Java.type('org.example.TestFailTagRetryDoesNotAbortSuiteKarate').failFirstAttempt()

  Scenario: scenario after flaky test
    * match 1 == 1
