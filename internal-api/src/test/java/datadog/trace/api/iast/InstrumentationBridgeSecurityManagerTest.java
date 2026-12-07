package datadog.trace.api.iast;

import static datadog.environment.JavaVirtualMachine.isJavaVersionAtLeast;
import static datadog.trace.test.util.ForkedTestUtils.childJvmArguments;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.singletonList;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.condition.JRE.JAVA_24;

import datadog.trace.api.iast.propagation.CodecModule;
import datadog.trace.bootstrap.instrumentation.api.URIUtils;
import java.lang.reflect.Proxy;
import java.lang.reflect.ReflectPermission;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.AccessControlException;
import java.security.Permission;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledForJreRange;
import org.junit.jupiter.api.io.TempDir;

@DisabledForJreRange(
    min = JAVA_24,
    disabledReason = "SecurityManager is permanently disabled as of JDK 24")
class InstrumentationBridgeSecurityManagerTest {
  @Test
  void parsesAndPropagatesUrisWithRestrictedReflection(@TempDir Path directory) throws Exception {
    List<String> command = new ArrayList<>();
    command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
    command.addAll(childJvmArguments());
    if (isJavaVersionAtLeast(17)) {
      command.add("-Djava.security.manager=allow");
    }
    command.add("-cp");
    command.add(System.getProperty("java.class.path"));
    command.add(BridgeCheck.class.getName());

    Path output = directory.resolve("bridge-check.log");
    Process process =
        new ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(output.toFile())
            .start();
    try {
      assertTrue(process.waitFor(30, SECONDS), "Bridge check timed out");
      assertEquals(0, process.exitValue(), new String(Files.readAllBytes(output), UTF_8));
    } finally {
      process.destroyForcibly();
    }
  }

  public static class BridgeCheck {
    public static void main(String[] args) {
      List<URI> propagatedUris = new ArrayList<>();
      CodecModule codec =
          (CodecModule)
              Proxy.newProxyInstance(
                  CodecModule.class.getClassLoader(),
                  new Class<?>[] {CodecModule.class},
                  (proxy, method, arguments) -> {
                    if ("onUriCreate".equals(method.getName())) {
                      propagatedUris.add((URI) arguments[0]);
                    }
                    return null;
                  });

      URI withoutCodec;
      URI withCodec;
      System.setSecurityManager(new BridgeSecurityManager());
      try {
        withoutCodec = URIUtils.safeParse("/before-codec");
        InstrumentationBridge.registerIastModule(codec);
        withCodec = URIUtils.safeParse("/after-codec");
      } finally {
        System.setSecurityManager(null);
      }

      assertEquals(URI.create("/before-codec"), withoutCodec);
      assertEquals(URI.create("/after-codec"), withCodec);
      assertEquals(singletonList(withCodec), propagatedUris);
    }
  }

  private static final class BridgeSecurityManager extends SecurityManager {
    @Override
    public void checkPermission(Permission permission) {
      if (permission instanceof ReflectPermission
          && "suppressAccessChecks".equals(permission.getName())) {
        for (Class<?> caller : getClassContext()) {
          if (caller == InstrumentationBridge.class) {
            throw new AccessControlException(
                "Reflective access denied for the IAST bridge", permission);
          }
        }
      }
    }
  }
}
