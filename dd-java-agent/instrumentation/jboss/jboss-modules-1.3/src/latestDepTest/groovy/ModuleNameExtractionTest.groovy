import datadog.trace.instrumentation.jbossmodules.ModuleNameHelper
import org.jboss.modules.DependencySpec
import org.jboss.modules.Module
import org.jboss.modules.ModuleSpec
import spock.lang.Specification

class ModuleNameExtractionTest extends Specification {
  def "should be able to extract a module name"() {
    given:

    ModuleSpec spec = ModuleSpec.build("dummy")
      .addDependency(DependencySpec.createLocalDependencySpec())
      .create()

    Module module = new Module(spec, Module.getBootModuleLoader())

    expect:
    module != null
    module.getName() == ModuleNameHelper.extractModuleName(module)
  }
}
