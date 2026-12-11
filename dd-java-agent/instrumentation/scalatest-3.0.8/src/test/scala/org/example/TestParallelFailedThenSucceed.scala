package org.example

import java.util.concurrent.atomic.AtomicInteger
import org.scalatest.ParallelTestExecution
import org.scalatest.funsuite.AnyFunSuite

object TestParallelFailedThenSucceed {
  val executions = new AtomicInteger(0)
}

class TestParallelFailedThenSucceed extends AnyFunSuite with ParallelTestExecution {
  test("Example.add adds two numbers") {
    if (TestParallelFailedThenSucceed.executions.incrementAndGet() == 1) {
      assert(2 + 2 === 5)
    } else {
      assert(2 + 2 === 4)
    }
  }
}
