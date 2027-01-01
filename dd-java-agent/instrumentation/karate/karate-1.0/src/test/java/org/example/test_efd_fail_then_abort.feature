Feature: test efd fail then abort

  Scenario: fail then abort scenario
    * def stepBeforeAbort = 1
    * eval if (Java.type('org.example.Flaky').nextEfdAttempt() == 1) karate.fail('first attempt failed'); else karate.abort();
