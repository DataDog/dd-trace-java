package datadog.trace.agent.tooling;

import static datadog.crashtracking.ConfigManager.readConfig;

import datadog.crashtracking.ConfigManager;
import datadog.crashtracking.CrashUploader;
import datadog.crashtracking.OOMENotifier;
import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers;
import datadog.trace.agent.tooling.jit.stream.StreamFusionTransformer;
import datadog.trace.agent.tooling.profiler.EnvironmentChecker;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.Agent;
import datadog.trace.bootstrap.InitializationTelemetry;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import datadog.trace.bootstrap.instrumentation.api.AgentTracer;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.jar.JarFile;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** CLI methods, used when running the agent as a sample application with -jar. */
public final class AgentCLI {

  private static final Logger log = LoggerFactory.getLogger(AgentCLI.class);

  static {
    SharedTypePools.registerIfAbsent(SharedTypePools.simpleCache());
    HierarchyMatchers.registerIfAbsent(HierarchyMatchers.simpleChecks());
  }

  /** Prints all known integrations in alphabetical order. */
  @SuppressForbidden
  public static void printIntegrationNames() {
    Set<String> names = new TreeSet<>();
    for (InstrumenterModule module : InstrumenterIndex.readIndex().modules()) {
      names.add(module.name());
    }
    for (String name : names) {
      System.out.println(name);
    }
  }

  /**
   * Sends sample traces at a regular interval for diagnostic purposes.
   *
   * @param count how many traces to send, negative means send forever
   * @param interval the interval (in seconds) to wait for each trace
   */
  @SuppressForbidden
  public static void sendSampleTraces(final int count, final double interval) throws Exception {
    Agent.startDatadogTracer(InitializationTelemetry.noOpInstance());

    int numTraces = 0;
    while (++numTraces <= count || count < 0) {
      AgentSpan span = AgentTracer.startSpan("datadog", "sample");
      try {
        Thread.sleep(Math.max((long) (1000.0 * interval), 1L));
      } catch (InterruptedException ignore) {
      } finally {
        span.finish();
      }
      if (count < 0) {
        System.out.print("... completed " + numTraces + (numTraces < 2 ? " trace\r" : " traces\r"));
      } else {
        System.out.print("... completed " + numTraces + "/" + count + " traces\r");
      }
    }
  }

  public static void uploadCrash(final String configFile, final String file) throws Exception {
    String error = null;
    ConfigManager.StoredConfig storedConfig = null;
    if (configFile != null) {
      File configFilePath = new File(configFile);
      if (!configFilePath.exists()) {
        log.error("Config file {} does not exist", configFile);
        error = "Config file does not exist";
      }
      storedConfig = readConfig(Config.get(), configFilePath);
      if (storedConfig == null) {
        log.error("Unable to parse config file {}", configFile);
        if (error == null) {
          error = "Unable to parse config file";
        } else {
          error += ", Unable to parse config file";
        }
      }
    }
    if (storedConfig == null) {
      // if the PID is not provided, the config file will be null
      storedConfig = new ConfigManager.StoredConfig.Builder(Config.get()).build();
    }

    final Path path = Paths.get(file);
    if (!Files.exists(path)) {
      log.error("Crash log {} does not exist", file);
      if (error == null) {
        error = "Crash log does not exist";
      } else {
        error = ", Crash log does not exist";
      }
    }

    final CrashUploader crashUploader = new CrashUploader(storedConfig);
    // send the crash ping
    crashUploader.notifyCrashStarted(error);

    if (error != null) {
      System.exit(1);
    }
    crashUploader.upload(path);
  }

  public static void sendOomeEvent(String taglist) throws Exception {
    OOMENotifier.sendOomeEvent(taglist);
  }

  @SuppressForbidden
  public static void scanDependencies(final String[] args) throws Exception {
    Class depClass =
        Class.forName(
            "datadog.telemetry.dependency.DependencyService",
            true,
            AgentCLI.class.getClassLoader());
    Object depService = depClass.getConstructor().newInstance();
    Method addUrlMethod = depService.getClass().getMethod("addURL", URL.class);
    Method resolveOne = depService.getClass().getMethod("resolveOneDependency");

    Consumer<File> invoker =
        file -> {
          try {
            addUrlMethod.invoke(depService, file.toURI().toURL());
            resolveOne.invoke(depService);
          } catch (Exception e) {
            log.error("Error invoking dependencies service", e);
          }
        };
    File origin = new File(args[0]);
    if (origin.isFile()) {
      recursiveDependencySearch(invoker, origin);
    } else if (origin.isDirectory()) {
      File[] files = origin.listFiles();
      for (File file : files) {
        recursiveDependencySearch(invoker, file);
      }
    } else {
      System.err.println("Invalid path found:" + origin.getAbsolutePath());
    }

    System.out.println("Scan finished");
  }

  /**
   * Lists the stream pipelines that stream fusion would rewrite in the given jars, wars or class
   * directories (including nested jars), and the stream terminal calls it would leave as they are,
   * with why. Nothing runs or is rewritten.
   */
  @SuppressForbidden
  public static void scanStreams(final String[] args) throws Exception {
    String tsv = null;
    List<File> roots = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      if ("--tsv".equals(args[i]) && i + 1 < args.length) {
        tsv = args[++i];
      } else {
        roots.add(new File(args[i]));
      }
    }
    StreamScan scan = new StreamScan();
    for (File root : roots) {
      scan.scanFile(root, root.getName());
    }
    scan.report(System.out);
    if (tsv != null) {
      try (PrintStream out = new PrintStream(new FileOutputStream(tsv), false, "UTF-8")) {
        scan.writeTsv(out);
      }
      System.out.println("Wrote every finding to " + tsv);
    }
  }

  /** Collects {@link StreamFusionTransformer#scan} findings across class files and archives. */
  static final class StreamScan {
    int classes;
    int archives;
    final List<StreamFusionTransformer.Finding> findings = new ArrayList<>();
    final List<String> origins = new ArrayList<>();

    void scanFile(File file, String origin) throws IOException {
      if (file.isDirectory()) {
        File[] children = file.listFiles();
        if (children != null) {
          for (File child : children) {
            scanFile(child, origin);
          }
        }
      } else if (isArchive(file.getName())) {
        try (InputStream in = new FileInputStream(file)) {
          scanArchive(in, file.getName());
        }
      } else if (file.getName().endsWith(".class")) {
        try (InputStream in = new FileInputStream(file)) {
          scanClass(readAll(in), origin);
        }
      }
    }

    private void scanArchive(InputStream in, String origin) throws IOException {
      archives++;
      ZipInputStream zip = new ZipInputStream(in);
      for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
        String name = entry.getName();
        if (name.endsWith(".class") && !name.endsWith("module-info.class")) {
          scanClass(readAll(zip), origin);
        } else if (isArchive(name)) {
          scanArchive(new NonClosingInputStream(zip), origin + "!/" + name);
        }
      }
    }

    private void scanClass(byte[] bytes, String origin) {
      classes++;
      for (StreamFusionTransformer.Finding finding : StreamFusionTransformer.scan(bytes)) {
        findings.add(finding);
        origins.add(origin);
      }
    }

    private static boolean isArchive(String name) {
      return name.endsWith(".jar") || name.endsWith(".war") || name.endsWith(".zip");
    }

    void report(PrintStream out) {
      int fusable = 0;
      Map<String, Integer> shapes = new TreeMap<>();
      Map<String, Integer> reasons = new TreeMap<>();
      Map<String, Integer> unsupported = new TreeMap<>();
      for (StreamFusionTransformer.Finding finding : findings) {
        if (finding.fusable) {
          fusable++;
          shapes.merge(finding.detail, 1, Integer::sum);
        } else {
          reasons.merge(finding.reason, 1, Integer::sum);
          for (String api : finding.unsupported) {
            unsupported.merge(api, 1, Integer::sum);
          }
        }
      }
      out.println(
          "Scanned "
              + classes
              + " classes in "
              + archives
              + " archives: "
              + findings.size()
              + " stream terminal calls, "
              + fusable
              + " fusable.");
      out.println();
      out.println("Fusable pipelines by shape:");
      printCounts(out, shapes);
      out.println();
      out.println("Not fused, by reason:");
      printCounts(out, reasons);
      out.println();
      out.println(
          "Unsupported stream APIs in methods with unfused calls (the coverage to-do list):");
      printCounts(out, unsupported);
      out.println();
      out.println("Fusable pipelines (class.method:line  shape):");
      for (StreamFusionTransformer.Finding finding : findings) {
        if (finding.fusable) {
          out.println(
              "  "
                  + finding.className.replace('/', '.')
                  + "."
                  + finding.method
                  + ":"
                  + finding.line
                  + "  "
                  + finding.detail);
        }
      }
    }

    private static void printCounts(PrintStream out, Map<String, Integer> counts) {
      List<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
      entries.sort((a, b) -> b.getValue() - a.getValue());
      for (Map.Entry<String, Integer> entry : entries) {
        out.println(String.format(Locale.ROOT, "  %6d  %s", entry.getValue(), entry.getKey()));
      }
    }

    void writeTsv(PrintStream out) {
      out.println("status\tclass\tmethod\tline\tdetail\treason\tunsupported\torigin");
      for (int i = 0; i < findings.size(); i++) {
        StreamFusionTransformer.Finding f = findings.get(i);
        out.println(
            (f.fusable ? "fusable" : "unfused")
                + "\t"
                + f.className.replace('/', '.')
                + "\t"
                + f.method
                + "\t"
                + f.line
                + "\t"
                + f.detail
                + "\t"
                + (f.reason == null ? "" : f.reason)
                + "\t"
                + String.join(",", f.unsupported)
                + "\t"
                + origins.get(i));
      }
    }

    private static byte[] readAll(InputStream in) throws IOException {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      byte[] buffer = new byte[8192];
      for (int n; (n = in.read(buffer)) > 0; ) {
        out.write(buffer, 0, n);
      }
      return out.toByteArray();
    }
  }

  /** Lets a nested archive be read entry by entry without closing the outer one. */
  private static final class NonClosingInputStream extends FilterInputStream {
    NonClosingInputStream(InputStream in) {
      super(in);
    }

    @Override
    public void close() {}
  }

  public static void checkProfilerEnv(String temp) {
    if (!EnvironmentChecker.checkEnvironment(temp)) {
      System.exit(1);
    }
  }

  private static void recursiveDependencySearch(Consumer<File> invoker, File origin)
      throws IOException {
    invoker.accept(origin);
    unzipJar(invoker, origin);
  }

  private static void unzipJar(Consumer<File> invoker, File file) throws IOException {
    try (JarFile jar = new JarFile(file)) {
      log.debug("Finding entries in file: {}", file.getName());

      jar.stream()
          .forEach(e -> {
            if (e.getName().endsWith(".jar") || e.getName().endsWith(".war")) {
              try {
                log.debug("Jar entry found in file: {} entry: {}", file.getName(), e.getName());
                File temp = File.createTempFile("internal", ".jar");
                try (InputStream is = jar.getInputStream(e);
                    OutputStream out = new FileOutputStream(temp)) {
                  int read;
                  while ((read = is.read()) != -1) {
                    out.write(read);
                  }
                }
                log.debug("Adding new jar: {}", temp.getAbsolutePath());
                recursiveDependencySearch(invoker, temp);
                if (!temp.delete()) {
                  log.error("Error deleting temp file: {}", temp.getAbsolutePath());
                }
              } catch (Exception ex) {
                log.error("Error unzipping file", ex);
              }
            } else {
              log.debug("Entry: {} ignored in file: {}", e.getName(), file.getAbsolutePath());
            }
          });
    }
  }
}
