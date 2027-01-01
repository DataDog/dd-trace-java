Feature: test efd very slow fail

  Scenario: slow failing scenario
    * Java.type('org.example.Flaky').failVerySlow()
