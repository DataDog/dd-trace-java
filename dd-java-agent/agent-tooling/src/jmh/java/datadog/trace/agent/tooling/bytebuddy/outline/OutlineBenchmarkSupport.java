package datadog.trace.agent.tooling.bytebuddy.outline;

import datadog.instrument.classmatch.ClassFile;
import datadog.instrument.classmatch.ClassOutline;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import net.bytebuddy.description.type.TypeDescription;

/** Corpus and outline access for benchmarks outside this package. */
public final class OutlineBenchmarkSupport {
  /** Spring classes in the benchmark jar (a fat jar holding the agent and its dependencies). */
  private static final String CORPUS_PREFIX = "org/springframework/";

  private OutlineBenchmarkSupport() {}

  /** Parsed outlines of the Spring classes on the benchmark classpath. */
  public static ClassOutline[] springClassOutlines() throws Exception {
    List<ClassOutline> parsed = new ArrayList<>();
    String jar =
        Class.forName("org.springframework.web.servlet.DispatcherServlet")
            .getProtectionDomain()
            .getCodeSource()
            .getLocation()
            .getPath();
    try (JarFile jarFile = new JarFile(jar)) {
      for (Enumeration<JarEntry> e = jarFile.entries(); e.hasMoreElements(); ) {
        String name = e.nextElement().getName();
        if (name.startsWith(CORPUS_PREFIX) && name.endsWith(".class")) {
          try (InputStream in = jarFile.getInputStream(jarFile.getEntry(name))) {
            parsed.add(ClassFile.outline(readAll(in)));
          }
        }
      }
    }
    System.out.println("Benchmark corpus: " + parsed.size() + " classes");
    return parsed.toArray(new ClassOutline[0]);
  }

  /** Type outlines of the Spring classes on the benchmark classpath, members not yet adapted. */
  public static TypeDescription[] springOutlines() throws Exception {
    ClassOutline[] outlines = springClassOutlines();
    TypeDescription[] types = new TypeDescription[outlines.length];
    for (int i = 0; i < outlines.length; i++) {
      types[i] = new TypeOutline(outlines[i]);
    }
    return types;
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
