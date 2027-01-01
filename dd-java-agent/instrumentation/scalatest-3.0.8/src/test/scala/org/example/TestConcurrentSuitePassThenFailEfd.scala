package org.example

import java.util.concurrent.{CountDownLatch, TimeUnit}
import org.scalatest.Suites
import org.scalatest.funsuite.AnyFunSuite

object TestConcurrentSuitePassThenFailEfd {
  @volatile var firstAttemptEntered: CountDownLatch = new CountDownLatch(2)

  def reset(): Unit = {
    firstAttemptEntered = new CountDownLatch(2)
  }
}

class TestConcurrentSuitePassThenFailChild(shouldFail: Boolean) extends AnyFunSuite {
  private var attempts = 0

  test("Example.add adds two numbers") {
    attempts += 1
    if (attempts == 1) {
      TestConcurrentSuitePassThenFailEfd.firstAttemptEntered.countDown()
      assert(
        TestConcurrentSuitePassThenFailEfd.firstAttemptEntered.await(5, TimeUnit.SECONDS),
        "Both concurrent suites should overlap on the first attempt"
      )
    }
    if (shouldFail) {
      fail("concurrent suite failed")
    }
    assert(2 + 2 === 4)
  }
}

class TestConcurrentSuitePassThenFailEfd
    extends Suites(
      new TestConcurrentSuitePassThenFailChild(false),
      new TestConcurrentSuitePassThenFailChild(true)
    )
