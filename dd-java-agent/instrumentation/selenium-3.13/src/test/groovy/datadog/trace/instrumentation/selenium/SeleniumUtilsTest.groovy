package datadog.trace.instrumentation.selenium

import datadog.trace.agent.test.InstrumentationSpecification
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.openqa.selenium.SearchContext
import spock.lang.TempDir

class SeleniumUtilsTest extends InstrumentationSpecification {

  @TempDir
  Path tempDir

  def "test IPv4 address detection: #host"() {
    expect:
    SeleniumUtils.isIPV4Address(host) == expectedValue

    where:
    host                     | expectedValue
    null                     | false
    ""                       | false
    "localhost"              | false
    "google.com"             | false
    "sub.domain.website.com" | false
    "1.2.3"                  | false
    "1.2.3.4.5"              | false
    "192.168.0.abc"          | false
    "192.168.0.999"          | false
    "192.168.0.1"            | true
    "255.255.255.255"        | true
  }

  def "test cookie domain extraction: #host"() {
    expect:
    SeleniumUtils.getCookieDomain(host) == expectedValue

    where:
    host                                                  | expectedValue
    "http://192.168.0.1"                                  | null
    "http://localhost:8080"                               | null
    "http://website.com"                                  | null
    "http://website.com:8080/path?param=value"            | null
    "http://domain.website.com"                           | "website.com"
    "http://sub.domain.website.com:8080/path?param=value" | "website.com"
  }

  def "test Selenium version extraction"() {
    expect:
    SeleniumUtils.readSeleniumVersion(input == null ? null : new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8))) == expectedVersion

    where:
    input                                                                    | expectedVersion
    null                                                                     | null
    ""                                                                       | null
    "Manifest-Version: 1.0\nCreated-By: mergejars\n"                         | null
    "Selenium-Version =   \n"                                                | null
    "Selenium-Version = 4.54.0 \nBuild-Revision = f37502c\n"                 | "4.54.0"
    "Manifest-Version: 1.0\n\nName: Build-Info\nSelenium-Version: 3.141.59\n" | "3.141.59"
  }

  def "test Selenium version is read from the JAR that loaded WebDriver"() {
    given:
    String classPath = SearchContext.name.replace('.', '/') + ".class"
    byte[] classBytes = SearchContext.getResourceAsStream('/' + classPath).withCloseable { it.bytes }

    Path oldJar = createJar("selenium-old.jar", [
      (classPath): classBytes,
      "META-INF/MANIFEST.MF": "Manifest-Version: 1.0\n\nName: Build-Info\nSelenium-Version: 3.141.59\n".getBytes(StandardCharsets.UTF_8),
    ])
    Path newJar = createJar("selenium-new.jar", [
      (classPath): classBytes,
      "META-INF/MANIFEST.MF": "Manifest-Version: 1.0\nCreated-By: mergejars\n".getBytes(StandardCharsets.UTF_8),
      "META-INF/selenium-build.properties": "Selenium-Version = 4.54.0\n".getBytes(StandardCharsets.UTF_8),
    ])

    when:
    String oldFirstVersion = new URLClassLoader([oldJar.toUri().toURL(), newJar.toUri().toURL()] as URL[], (ClassLoader) null).withCloseable { cl ->
      SeleniumUtils.getSeleniumVersion(Class.forName(SearchContext.name, false, cl))
    }
    String newFirstVersion = new URLClassLoader([newJar.toUri().toURL(), oldJar.toUri().toURL()] as URL[], (ClassLoader) null).withCloseable { cl ->
      SeleniumUtils.getSeleniumVersion(Class.forName(SearchContext.name, false, cl))
    }

    then:
    oldFirstVersion == "3.141.59"
    newFirstVersion == "4.54.0"
  }

  private Path createJar(String name, Map<String, byte[]> entries) {
    Path jarPath = tempDir.resolve(name)
    new JarOutputStream(Files.newOutputStream(jarPath)).withCloseable { jos ->
      entries.each { entryName, content ->
        jos.putNextEntry(new JarEntry(entryName))
        jos.write(content)
        jos.closeEntry()
      }
    }
    return jarPath
  }
}
