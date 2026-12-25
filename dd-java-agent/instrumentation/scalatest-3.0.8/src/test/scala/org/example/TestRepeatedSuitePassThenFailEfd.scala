package org.example

import org.scalatest.Suites
import org.scalatest.funsuite.AnyFunSuite

class TestRepeatedSuitePassThenFailChild(shouldFail: Boolean) extends AnyFunSuite {
  test("Example.add adds two numbers") {
    if (shouldFail) {
      fail("second suite failed")
    }
    assert(2 + 2 === 4)
  }
}

class TestRepeatedSuitePassThenFailEfd
    extends Suites(
      new TestRepeatedSuitePassThenFailChild(false),
      new TestRepeatedSuitePassThenFailChild(true)
    )
