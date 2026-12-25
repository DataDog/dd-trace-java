package org.example

import org.scalatest.funsuite.AnyFunSuite

class TestFailedVerySlow extends AnyFunSuite {
  test("Example.add adds two numbers") {
    Thread.sleep(2100)
    assert(2 + 2 === 5)
  }
}
