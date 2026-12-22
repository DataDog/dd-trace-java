import datadog.trace.instrumentation.jbossmodules.ModuleNameHelper
import org.jboss.modules.DependencySpec
import org.jboss.modules.Module
import org.jboss.modules.ModuleIdentifier
import org.jboss.modules.ModuleSpec
import spock.lang.Specification

class ModuleNameExtractionTest extends Specification {
  def "should be able to extract a module name"() {
    given:
    ModuleIdentifier id = ModuleIdentifier.fromString("dummy")

    ModuleSpec spec = ModuleSpec.build(id)
      .addDependency(DependencySpec.createLocalDependencySpec())
      .create()

    Module module = new Module(spec, Module.getBootModuleLoader())

    expect:
    module != null
    module.getIdentifier().getName() == ModuleNameHelper.extractModuleName(module)
  }
}
