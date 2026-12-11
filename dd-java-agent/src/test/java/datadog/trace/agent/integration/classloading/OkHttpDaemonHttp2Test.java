package datadog.trace.agent.integration.classloading;

import static datadog.trace.agent.test.IntegrationTestUtils.runOnSeparateJvm;
import static java.util.Arrays.asList;
import static java.util.Collections.emptyMap;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import jvmbootstraptest.OkHttpHttp2ExitChecker;
import okhttp3.Protocol;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class OkHttpDaemonHttp2Test {

  @Test
  @Timeout(30)
  void shadedOkHttpHttp2ReaderThreadIsDaemonAndDoesNotDelayJvmExit() throws Exception {
    try (MockWebServer server = new MockWebServer()) {
      server.setProtocols(singletonList(Protocol.H2_PRIOR_KNOWLEDGE));
      server.enqueue(new MockResponse().setBody("ok"));
      server.start();

      List<String> jvmArgs =
          asList("-Ddd.service.name=okhttp-h2-exit-test", "-Ddd.writer.type=LoggingWriter");
      List<String> mainArgs = asList(server.url("/h2").toString(), server.getHostName());

      int exitCode =
          runOnSeparateJvm(
              OkHttpHttp2ExitChecker.class.getName(), jvmArgs, mainArgs, emptyMap(), true);
      assertEquals(0, exitCode);
    }
  }
}
