package org.example

import org.scalatest.funsuite.AnyFunSuite

class TestFailedThenSucceedEfd extends AnyFunSuite {

  var executions = 0

  test("Example.add adds two numbers") {
    executions += 1
    assert(executions >= 2)
  }
}
