package com.datadog.iast.sink;

import static com.datadog.iast.model.VulnerabilityType.INSECURE_JSP_LAYOUT;
import static com.datadog.iast.model.VulnerabilityType.SESSION_REWRITING;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import com.datadog.iast.IastModuleImplJavaTestBase;
import com.datadog.iast.model.Evidence;
import com.datadog.iast.model.ModelTestHelper;
import com.datadog.iast.model.Vulnerability;
import com.datadog.iast.model.VulnerabilityType;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.sink.ApplicationModule;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverter;

public class ApplicationModuleTest extends IastModuleImplJavaTestBase {
  private static final int NO_LINE = -1;
  private ApplicationModule module;

  @BeforeEach
  void setup() {
    module = new ApplicationModuleImpl(dependencies);
    InstrumentationBridge.registerIastModule(module);
  }

  @Test
  void ifRealPathIsNullDoNothing() {
    // when
    module.onRealPath(null);
    // then
    verifyNoInteractions(reporter);
  }

  // Display names of the default apps match ApplicationModuleImpl's TOMCAT_* / JETTY_* constants.
  @TableTest({
      "scenario                             | path                                       "
      + "             | expectedVulnType            | expectedEvidence                     "
      + "| line",
      "secure JSP layout                    | application/insecurejsplayout/secure       "
      + "             |                             |                                      "
      + "|     ",
      "secure verb tampering                | application/verbtampering/secure           "
      + "             |                             |                                      "
      + "|     ",
      "insecure verb tampering              | application/verbtampering/insecure         "
      + "             | VERB_TAMPERING              | http-method not defined in web.xml   "
      + "| 6   ",
      "secure session timeout               | application/sessiontimeout/secure          "
      + "             |                             |                                      "
      + "|     ",
      "insecure session timeout             | application/sessiontimeout/insecure        "
      + "             | SESSION_TIMEOUT             | 'Found vulnerable timeout value: 80' "
      + "| 7   ",
      "secure directory listing             | application/directorylistingleak/secure    "
      + "             |                             |                                      "
      + "|     ",
      "tomcat directory listing leak        | "
      + "application/directorylistingleak/insecure/tomcat        | DIRECTORY_LISTING_LEAK  "
      + "    | Directory listings configured        | 14  ",
      "weblogic directory listing leak      | "
      + "application/directorylistingleak/insecure/weblogic      | DIRECTORY_LISTING_LEAK  "
      + "    | Directory listings configured        | 17  ",
      "websphere xmi directory listing leak | "
      + "application/directorylistingleak/insecure/websphere/xmi | DIRECTORY_LISTING_LEAK  "
      + "    | Directory listings configured        | 1   ",
      "websphere xml directory listing leak | "
      + "application/directorylistingleak/insecure/websphere/xml | DIRECTORY_LISTING_LEAK  "
      + "    | Directory listings configured        | 10  ",
      "no admin console                     | application/adminconsoleactive/secure      "
      + "             |                             |                                      "
      + "|     ",
      "tomcat manager admin console         | "
      + "application/adminconsoleactive/insecure/tomcat/manager  | ADMIN_CONSOLE_ACTIVE    "
      + "    | Tomcat Manager Application           | -1  ",
      "tomcat host manager admin console    | "
      + "application/adminconsoleactive/insecure/tomcat/host     | ADMIN_CONSOLE_ACTIVE    "
      + "    | Tomcat Host Manager Application      | -1  ",
      "no default app deployed              | application/defaultappdeployed/secure      "
      + "             |                             |                                      "
      + "|     ",
      "tomcat samples app deployed          | "
      + "application/defaultappdeployed/insecure/tomcat/samples  | DEFAULT_APP_DEPLOYED    "
      + "    | Servlet and JSP Examples             | -1  ",
      "jetty async app deployed             | "
      + "application/defaultappdeployed/insecure/jetty/async     | DEFAULT_APP_DEPLOYED    "
      + "    | Async REST Webservice Example        | -1  ",
      "jetty jaas app deployed              | "
      + "application/defaultappdeployed/insecure/jetty/jaas      | DEFAULT_APP_DEPLOYED    "
      + "    | JAAS Test                            | -1  ",
      "jetty javadoc app deployed           | "
      + "application/defaultappdeployed/insecure/jetty/javadoc   | DEFAULT_APP_DEPLOYED    "
      + "    | Transparent Proxy WebApp             | -1  ",
      "jetty jndi app deployed              | "
      + "application/defaultappdeployed/insecure/jetty/jndi      | DEFAULT_APP_DEPLOYED    "
      + "    | Test JNDI WebApp                     | -1  ",
      "jetty spec app deployed              | "
      + "application/defaultappdeployed/insecure/jetty/spec      | DEFAULT_APP_DEPLOYED    "
      + "    | Test Annotations WebApp              | -1  ",
      "jetty test app deployed              | "
      + "application/defaultappdeployed/insecure/jetty/test      | DEFAULT_APP_DEPLOYED    "
      + "    | Test WebApp                          | -1  ",
      "default HTML escape set              | "
      + "application/defaulthtmlescapeinvalid/secure             |                         "
      + "    |                                      |     ",
      "default HTML escape tag true         | "
      + "application/defaulthtmlescapeinvalid/secure_tag         |                         "
      + "    |                                      |     ",
      "default HTML escape tag false        | application/defaulthtmlescapeinvalid/false_"
      + "tag          | DEFAULT_HTML_ESCAPE_INVALID | defaultHtmlEscape tag should be true "
      + "| 8   ",
      "default HTML escape tag missing (1)  | application/defaulthtmlescapeinvalid/no_"
      + "tag_1           | DEFAULT_HTML_ESCAPE_INVALID | defaultHtmlEscape tag should be "
      + "set  | -1  ",
      "default HTML escape tag missing (2)  | application/defaulthtmlescapeinvalid/no_"
      + "tag_2           | DEFAULT_HTML_ESCAPE_INVALID | defaultHtmlEscape tag should be "
      + "set  | -1  "
  })
  void checkVulnerabilities(
      String path,
      VulnerabilityType expectedVulnType,
      String expectedEvidence,
      Integer line
  ) {
    // when
    module.onRealPath(realPath(path));
    // then
    if (expectedVulnType != null) {
      Vulnerability vuln = captureReportedVulnerability();
      assertVulnerability(vuln, expectedVulnType);
      assertNotNull(vuln.getEvidence());
      assertEquals(expectedEvidence, vuln.getEvidence().getValue());
      assertEquals(line.intValue(), vuln.getLocation().getLine());
    } else {
      verifyNoInteractions(reporter);
    }
  }

  /**
   * Row of {@code checkVulnerabilities} split out because its evidence is a list of paths.
   */
  @Test
  void checkVulnerabilitiesInsecureJspLayout() {
    List<String> expectedEvidence = asList("/nestedinsecure", "/nestedinsecure/nestedinsecure", "/");
    // when
    module.onRealPath(realPath("application/insecurejsplayout/insecure"));
    // then
    Vulnerability vuln = captureReportedVulnerability();
    assertVulnerability(vuln, INSECURE_JSP_LAYOUT);
    // some of the nested paths can be dropped by the file visitor
    String[] parts = vuln.getEvidence().getValue().split("\n");
    for (int i = 0; i < parts.length; i++) {
      parts[i] = parts[i].trim();
    }
    List<String> trimmedParts = asList(parts);
    assertTrue(
        expectedEvidence.stream().anyMatch(trimmedParts::contains),
        "Unexpected evidence parts: " + trimmedParts
    );
    assertEquals(NO_LINE, vuln.getLocation().getLine());
  }

  @TableTest({
    "scenario       | sessionTrackingModes | expected                         ",
    "no mode        | {}                   |                                  ",
    "cookie only    | {COOKIE}             |                                  ",
    "URL only       | {URL}                | Servlet URL Session Tracking Mode",
    "cookie and URL | {COOKIE, URL}        | Servlet URL Session Tracking Mode"
  })
  void iastModuleDetectsSessionRewritingOnSessionTrackingModes(
      Set<String> sessionTrackingModes,
      String expected
  ) {
    // when
    module.checkSessionTrackingModes(sessionTrackingModes);
    // then
    if (expected != null) {
      Vulnerability vuln = captureReportedVulnerability();
      assertVulnerability(vuln, SESSION_REWRITING);
      Evidence evidence = vuln.getEvidence();
      assertEquals(expected, evidence.getValue());
    } else {
      verifyNoInteractions(reporter);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void insecureJspVisitorHandlesRootDirectoryWithoutName()
      throws ReflectiveOperationException,
      IOException {
    // given
    Class<?> visitorClass = Arrays
      .stream(ApplicationModuleImpl.class.getDeclaredClasses())
      .filter(it -> it.getSimpleName().equals("InsecureJspFolderVisitor"))
      .findFirst()
      .orElseThrow(() -> new AssertionError("InsecureJspFolderVisitor not found"));
    Constructor<?> constructor = visitorClass.getDeclaredConstructor();
    constructor.setAccessible(true);
    FileVisitor<Path> visitor = (FileVisitor<Path>) constructor.newInstance();
    // when
    FileVisitResult result = visitor.preVisitDirectory(Paths.get(File.separator), null);
    // then
    assertEquals(FileVisitResult.CONTINUE, result);
  }

  /**
   * Converts a cell to the {@link VulnerabilityType} constant with that name.
   */
  @TypeConverter
  public static VulnerabilityType toVulnerabilityType(String name)
      throws ReflectiveOperationException {
    return ModelTestHelper.vulnerabilityType(name);
  }

  private Vulnerability captureReportedVulnerability() {
    ArgumentCaptor<Vulnerability> captor = ArgumentCaptor.forClass(Vulnerability.class);
    verify(reporter).report(any(), captor.capture());
    return captor.getValue();
  }

  private static String realPath(String path) {
    return ClassLoader.getSystemResource(path).getPath();
  }

  private static void assertVulnerability(Vulnerability vuln, VulnerabilityType expectedVulnType) {
    assertNotNull(vuln);
    assertEquals(expectedVulnType, vuln.getType());
    assertNotNull(vuln.getLocation());
  }
}
