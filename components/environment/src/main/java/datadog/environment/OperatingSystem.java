package datadog.environment;

import static datadog.environment.OperatingSystem.Type.LINUX;
import static datadog.environment.OperatingSystem.Type.MACOS;
import static datadog.environment.OperatingSystem.Type.WINDOWS;
import static java.util.Locale.ROOT;
import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Detects operating systems and libc library.
 */
public final class OperatingSystem {
  private static final String OS_NAME_PROPERTY = "os.name";
  private static final String OS_ARCH_PROPERTY = "os.arch";
  private static final Type TYPE = Type.current();
  private static final Architecture ARCHITECTURE = Architecture.current();

  private OperatingSystem() {
  }

  /**
   * Checks whether the operating system is Linux based.
   *
   * @return @{@code true} if operating system is Linux based, {@code false} otherwise.
   */
  public static boolean isLinux() {
    return TYPE == LINUX;
  }

  /**
   * Checks whether the operating system is Windows.
   *
   * @return @{@code true} if operating system is Windows, {@code false} otherwise.
   */
  public static boolean isWindows() {
    return TYPE == WINDOWS;
  }

  /**
   * Checks whether the operating system is macOS.
   *
   * @return @{@code true} if operating system is macOS, {@code false} otherwise.
   */
  public static boolean isMacOs() {
    return TYPE == MACOS;
  }

  /**
   * Gets the operating system type.
   *
   * @return The operating system type, {@link Type#UNKNOWN} if not properly detected or supported.
   */
  public static Type type() {
    return TYPE;
  }

  /**
   * Gets the operating system architecture .
   */
  public static Architecture architecture() {
    return ARCHITECTURE;
  }

  /**
   * Gets the host charset, falling back to the JDK filesystem charset and JVM default.
   */
  public static Charset nativeCharset() {
    // native.encoding (JDK 17+) follows the host; file.encoding can select another JVM default.
    // Older OpenJDKs expose the filesystem charset through sun.jnu.encoding instead.
    for (String property : new String[] {"native.encoding", "sun.jnu.encoding"}) {
      String encoding = SystemProperties.get(property);
      if (encoding != null) {
        try {
          return Charset.forName(encoding);
        } catch (IllegalArgumentException ignored) {
        }
      }
    }
    return Charset.defaultCharset();
  }

  /**
   * Checks whether the libc is MUSL.
   *
   * @return {@code true} if the libc is MUSL, {@code false} otherwise.
   */
  public static boolean isMusl() {
    if (!isLinux()) {
      return false;
    }
    // check the Java exe then fall back to proc/self maps
    try {
      return isMuslJavaExecutable();
    } catch (IOException e) {
      try {
        return isMuslProcSelfMaps();
      } catch (IOException ignore) {
        return false;
      }
    }
  }

  private static boolean isMuslProcSelfMaps() throws IOException {
    // Only ASCII library markers matter here; ISO-8859-1 preserves arbitrary pathname bytes.
    try (BufferedReader reader = new BufferedReader(
        new InputStreamReader(new FileInputStream("/proc/self/maps"), StandardCharsets.ISO_8859_1)
    )) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (line.contains("-musl-")) {
          return true;
        }
        if (line.contains("/libc.")) {
          return false;
        }
      }
    }
    return false;
  }

  /**
   * There is information about the linking in the ELF file. Since properly parsing ELF is not
   * trivial this code will attempt a brute-force approach and will scan the first 4096 bytes of the
   * 'java' program image for anything prefixed with `/ld-` - in practice this will contain
   * `/ld-musl` for musl systems and probably something else for non-musl systems (e.g.
   * `/ld-linux-...`). However, if such string is missing should indicate that the system is not a
   * musl one.
   */
  private static boolean isMuslJavaExecutable() throws IOException {
    byte[] magic = new byte[] {(byte) 0x7f, (byte) 'E', (byte) 'L', (byte) 'F'};
    // '/ld-*'
    byte[] prefix = new byte[] {(byte) '/', (byte) 'l', (byte) 'd', (byte) '-'};
    // 'musl'
    byte[] musl = new byte[] {(byte) 'm', (byte) 'u', (byte) 's', (byte) 'l'};

    Path binary = Paths.get(SystemProperties.getOrDefault("java.home", ""), "bin", "java");
    byte[] buffer = new byte[4096];

    try (InputStream is = Files.newInputStream(binary)) {
      int read = is.read(buffer, 0, 4);
      if (read != 4 || !containsArray(buffer, 0, magic)) {
        throw new IOException(Arrays.toString(buffer));
      }
      read = is.read(buffer);
      if (read <= 0) {
        throw new IOException();
      }
      int prefixPos = 0;
      for (int i = 0; i < read; i++) {
        if (buffer[i] == prefix[prefixPos]) {
          if (++prefixPos == prefix.length) {
            return containsArray(buffer, i + 1, musl);
          }
        } else {
          prefixPos = 0;
        }
      }
    }
    return false;
  }

  private static boolean containsArray(byte[] container, int offset, byte[] contained) {
    for (int i = 0; i < contained.length; i++) {
      int leftPos = offset + i;
      if (leftPos >= container.length) {
        return false;
      }
      if (container[leftPos] != contained[i]) {
        return false;
      }
    }
    return true;
  }

  public enum Type {
    WINDOWS("Windows"),
    MACOS("MacOS"),
    LINUX("Linux"),
    UNKNOWN("unknown");
    private final String name;

    Type(String name) {
      this.name = name;
    }

    static Type current() {
      String property = SystemProperties.getOrDefault(OS_NAME_PROPERTY, "").toLowerCase(ROOT);
      // https://mkyong.com/java/how-to-detect-os-in-java-systemgetpropertyosname/
      if (property.contains("linux")) {
        return LINUX;
      } else if (property.contains("win")) {
        return WINDOWS;
      } else if (property.contains("mac")) {
        return MACOS;
      } else {
        return UNKNOWN;
      }
    }

    @Override
    public String toString() {
      return this.name;
    }
  }

  /**
   * Detects the operating system architecture.
   */
  public enum Architecture {
    X64("x86_64", "amd64", "k8"),
    X86("x86", "i386", "i486", "i586", "i686"),
    ARM("arm", "aarch32"),
    ARM64("arm64", "aarch64"),
    UNKNOWN;
    private final Set<String> identifiers;

    Architecture(String... identifiers) {
      this.identifiers = new HashSet<>(Arrays.asList(identifiers));
    }

    static Architecture of(String identifier) {
      for (Architecture architecture : Architecture.values()) {
        if (architecture.identifiers.contains(identifier)) {
          return architecture;
        }
      }
      return UNKNOWN;
    }

    static Architecture current() {
      String property = SystemProperties.getOrDefault(OS_ARCH_PROPERTY, "").toLowerCase(ROOT);
      return Architecture.of(property);
    }

    /**
     * Checks whether the architecture is arm64.
     *
     * @return {@code true} if architecture is arm64, {@code false} otherwise.
     */
    public boolean isArm64() {
      return this == ARM64;
    }
  }
}
