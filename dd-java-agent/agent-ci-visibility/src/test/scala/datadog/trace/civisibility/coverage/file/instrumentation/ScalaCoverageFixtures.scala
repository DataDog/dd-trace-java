package datadog.trace.civisibility.coverage.file.instrumentation

trait ScalaLoggingTrait {
  val logName: String             = getClass.getName
  def format(msg: String): String = logName + ":" + msg
}

class ScalaDependency {
  def value(): Int = 42
}

class ScalaInjectedService(val dep: ScalaDependency = new ScalaDependency())
    extends ScalaLoggingTrait {
  private val prefix: String = "svc-"
  var mutableTag: String     = "init"

  def this(label: String) = {
    this(new ScalaDependency())
  }

  def work(): String = prefix + dep.value()
}

object ScalaInjectedService {
  val DefaultTag: String = "default"
  def helper(): String   = DefaultTag
}

class ScalaFixtureRunner {
  trait Fixture {
    val tag: String = "fixture"
  }

  def runInsideAnonymousConstructor(service: ScalaInjectedService): String = {
    var result: String = null
    new Fixture {
      result = service.work()
    }
    result
  }

  def readExternalFieldInsideAnonymousConstructor(): Object = {
    var result: Object = null
    new Fixture {
      result = CoverageClassTransformerTest.JavaSampleService.STATIC_TOKEN
    }
    result
  }
}
