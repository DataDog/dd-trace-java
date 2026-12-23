import java.io.File;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.jar.JarFile;

/**
 * Runs N copies of an extracted Spring Boot app in one JVM, each in its own class loader and on its
 * own port, as a multi-tenant app server hosts several webapps: {@code java MultiTenant.java
 * <app.jar> <tenants> <first-port> [app args...]}.
 *
 * <p>Each tenant loads its own copies of the framework classes (Spring, Tomcat, Thymeleaf), so a
 * late transformation matches and invalidates them once per tenant, all at the same moment.
 *
 * <p>The class path is the app jar plus every jar in the {@code lib/} directory next to it (the
 * layout of {@code java -Djarmode=tools -jar app.jar extract}). Tenant loaders have the platform
 * loader as parent, so nothing of the app is shared between tenants.
 */
public class MultiTenant {
  public static void main(String[] args) throws Exception {
    File app = new File(args[0]).getAbsoluteFile();
    int tenants = Integer.parseInt(args[1]);
    int firstPort = Integer.parseInt(args[2]);
    String[] appArgs = java.util.Arrays.copyOfRange(args, 3, args.length);

    List<URL> classPath = new ArrayList<>();
    classPath.add(app.toURI().toURL());
    File[] libs = new File(app.getParentFile(), "lib").listFiles((d, n) -> n.endsWith(".jar"));
    if (libs != null) {
      java.util.Arrays.sort(libs);
      for (File lib : libs) {
        classPath.add(lib.toURI().toURL());
      }
    }
    String mainClass;
    try (JarFile jar = new JarFile(app)) {
      mainClass = jar.getManifest().getMainAttributes().getValue("Main-Class");
    }

    // Started one at a time, so tenants don't race through framework initialization together.
    for (int t = 0; t < tenants; t++) {
      int port = firstPort + t;
      URLClassLoader loader =
          new URLClassLoader(
              "tenant-" + t, classPath.toArray(new URL[0]), ClassLoader.getPlatformClassLoader());
      String[] tenantArgs = new String[appArgs.length + 3];
      System.arraycopy(appArgs, 0, tenantArgs, 0, appArgs.length);
      tenantArgs[appArgs.length] = "--server.port=" + port;
      // JVM-wide registrations that a second copy of the app would collide with.
      tenantArgs[appArgs.length + 1] = "--spring.jmx.enabled=false";
      tenantArgs[appArgs.length + 2] = "--spring.application.admin.enabled=false";
      CountDownLatch started = new CountDownLatch(1);
      Thread thread =
          new Thread(
              () -> {
                try {
                  // Embedded Tomcat registers a URL stream handler factory, which a JVM allows only
                  // once; a standalone Tomcat registers it once for the whole server. It only
                  // serves war: URLs, which these tenants don't use.
                  loader
                      .loadClass("org.apache.catalina.webresources.TomcatURLStreamHandlerFactory")
                      .getMethod("disable")
                      .invoke(null);
                  Method main = loader.loadClass(mainClass).getMethod("main", String[].class);
                  main.invoke(null, (Object) tenantArgs);
                } catch (Throwable e) {
                  System.err.println("[multitenant] tenant on port " + port + " failed: " + e);
                  e.printStackTrace();
                } finally {
                  started.countDown();
                }
              },
              "tenant-" + t + "-main");
      thread.setContextClassLoader(loader);
      thread.start();
      started.await();
      System.err.println("[multitenant] tenant " + t + " started on port " + port);
    }
    // The tenants' non-daemon server threads keep the JVM running.
  }

  private MultiTenant() {}
}
