Feature: test efd fail tag abort suite on failure

  @fail
  Scenario: fail-tag scenario with abortSuiteOnFailure
    * configure abortSuiteOnFailure = true
    * match 1 == 1
