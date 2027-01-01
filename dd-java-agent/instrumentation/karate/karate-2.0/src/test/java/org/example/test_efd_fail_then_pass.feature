Feature: test efd fail then pass

  Scenario: flaky scenario
    * Java.type('org.example.Flaky').failThenPass()
