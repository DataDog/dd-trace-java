package org.example

import org.scalatest.ParallelTestExecution
import org.scalatest.funsuite.AnyFunSuite

class TestParallelSucceed extends AnyFunSuite with ParallelTestExecution {
  test("Example.add adds two numbers") {
    assert(2 + 2 === 4)
  }

  test("Example.multiply multiplies two numbers") {
    assert(2 * 3 === 6)
  }
}
