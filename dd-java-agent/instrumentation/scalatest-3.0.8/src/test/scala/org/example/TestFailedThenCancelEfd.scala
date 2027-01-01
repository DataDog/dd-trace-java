package org.example

import org.scalatest.funsuite.AnyFunSuite

class TestFailedThenCancelEfd extends AnyFunSuite {

  var executions = 0

  test("Example.add adds two numbers") {
    executions += 1
    if (executions == 1) {
      fail("first attempt failed")
    }
    cancel("second attempt canceled")
  }
}
