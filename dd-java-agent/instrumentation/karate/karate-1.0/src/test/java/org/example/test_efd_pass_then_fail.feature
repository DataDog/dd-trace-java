Feature: test efd pass then fail

  Scenario: flaky scenario
    * Java.type('org.example.Flaky').passThenFail()
