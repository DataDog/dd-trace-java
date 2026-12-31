package datadog.trace.api.civisibility;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves JPMS modules requiring {@code --add-reads <module>=ALL-UNNAMED} when compiling with the
 * Datadog compiler plugin.
 */
public final class JavaModuleUtils {
  private static final Logger LOGGER = LoggerFactory.getLogger(JavaModuleUtils.class);
  private static final Pattern PATH_SEP = Pattern.compile(Pattern.quote(File.pathSeparator));
  private static final Pattern COMMA = Pattern.compile(",");
  private static final String MODULE_INFO_CLASS = "module-info.class";
  private static final String VERSIONS_PREFIX = "META-INF/versions/";
  private static final String MODULE_INFO_SUFFIX = "/module-info.class";
  private static final int CURRENT_JAVA_VERSION =
      parseJavaMajorVersion(System.getProperty("java.specification.version"));
  // Constant-pool payload sizes by tag (0 = unsupported, -1 = Utf8, -2 = Module, 8 = Long/Double)
  private static final int[] CP_SIZES =
      {0, -1, 0, 4, 4, 8, 8, 2, 2, 4, 4, 4, 4, 0, 0, 3, 2, 4, 4, -2, 2};

  private JavaModuleUtils() {
  }

  public static final class ModuleInfo {
    public final String name;
    public final List<String> requires;

    ModuleInfo(String name, List<String> requires) {
      this.name = name;
      this.requires = requires;
    }
  }

  public static final class ParsedCompilerArgs {
    public final Set<String> patchedModules = new LinkedHashSet<>();
    public final List<File> explicitModulePath = new ArrayList<>();
    public final Set<String> addedModules = new LinkedHashSet<>();
    public final Set<String> limitModules = new LinkedHashSet<>();
    public final Set<String> existingAllUnnamedReads = new HashSet<>();
    public boolean addAllModulePath;
    public int releaseVersion = -1;
    public int targetVersion = -1;
  }

  /**
   * Computes the ordered set of JPMS module names for which {@code --add-reads
   * <module>=ALL-UNNAMED} should be passed to {@code javac} for a single compilation task.
   *
   * <p>Returns an empty set for pure classpath compilations (no {@code module-info.java}, {@code
   * --patch-module}, or explicitly {@code --add-modules} roots on {@code --module-path}) so {@code
   * javac} does not emit {@code warning: module name in --add-reads option not found}, which fails
   * {@code -Werror} builds.
   */
  public static Set<String> resolveModulesRequiringUnnamedRead(
      Iterable<File> moduleInfoSourceFiles,
      Iterable<File> classpathFiles,
      boolean inferModulePath,
      Iterable<String> existingCompilerArgs
  ) {
    return resolveModulesRequiringUnnamedRead(
        moduleInfoSourceFiles,
        classpathFiles,
        inferModulePath,
        existingCompilerArgs,
        -1
    );
  }

  public static Set<String> resolveModulesRequiringUnnamedRead(
      Iterable<File> moduleInfoSourceFiles,
      Iterable<File> classpathFiles,
      boolean inferModulePath,
      Iterable<String> existingCompilerArgs,
      int compilerJavaVersion
  ) {
    Set<String> modulesToRead = new LinkedHashSet<>();
    Queue<String> pendingRequires = new ArrayDeque<>();
    Map<String, ModuleInfo> sourceModules = new LinkedHashMap<>();

    if (moduleInfoSourceFiles != null) {
      for (File f : moduleInfoSourceFiles) {
        if (f != null && f.isFile()) {
          ModuleInfo info = readModuleInfoFromSource(f.toPath());
          if (info != null) {
            sourceModules.put(info.name, info);
            modulesToRead.add(info.name);
            pendingRequires.addAll(info.requires);
          }
        }
      }
    }

    ParsedCompilerArgs parsed = parseCompilerArgs(existingCompilerArgs);
    modulesToRead.addAll(parsed.patchedModules);
    boolean hasAddedModules = !parsed.addedModules.isEmpty() || parsed.addAllModulePath;
    if (modulesToRead.isEmpty() && (!hasAddedModules || parsed.explicitModulePath.isEmpty())) {
      return Collections.emptySet();
    }

    if (!pendingRequires.isEmpty() || !parsed.patchedModules.isEmpty() || hasAddedModules) {
      int targetJavaVersion =
          effectiveJavaVersion(compilerJavaVersion, parsed.releaseVersion, parsed.targetVersion);
      Map<String, ModuleInfo> allAvailable = collectExplicitModules(
          parsed.explicitModulePath,
          !sourceModules.isEmpty() && inferModulePath ? classpathFiles : null,
          targetJavaVersion
      );
      allAvailable.putAll(sourceModules);
      Map<String, ModuleInfo> observable = parsed.limitModules.isEmpty()
          ? allAvailable
          : restrictToObservableModules(allAvailable, parsed.limitModules);
      for (String patched : parsed.patchedModules) {
        ModuleInfo info = allAvailable.get(patched);
        if (info != null) {
          pendingRequires.addAll(info.requires);
        }
      }
      if (parsed.addAllModulePath) {
        pendingRequires.addAll(observable.keySet());
      }
      for (String added : parsed.addedModules) {
        ModuleInfo info = allAvailable.get(added);
        if (info != null) {
          modulesToRead.add(added);
          pendingRequires.addAll(info.requires);
        }
      }
      while (!pendingRequires.isEmpty()) {
        String req = pendingRequires.poll();
        ModuleInfo dep = modulesToRead.contains(req) ? null : observable.get(req);
        if (dep != null) {
          modulesToRead.add(req);
          pendingRequires.addAll(dep.requires);
        }
      }
    }

    modulesToRead.removeAll(parsed.existingAllUnnamedReads);
    return modulesToRead;
  }

  public static ParsedCompilerArgs parseCompilerArgs(Iterable<String> args) {
    ParsedCompilerArgs parsed = new ParsedCompilerArgs();
    if (args == null) {
      return parsed;
    }
    List<String> list = new ArrayList<>();
    addStringArguments(list, args);

    for (int i = 0; i < list.size(); i++) {
      String arg = list.get(i);
      String val = nextValue(list, i, "--patch-module", null);
      if (val != null) {
        int eq = val.indexOf('=');
        if (eq > 0) {
          String mod = val.substring(0, eq).trim();
          if (!mod.isEmpty()) {
            parsed.patchedModules.add(mod);
          }
        }
        i += arg.indexOf('=') < 0 ? 1 : 0;
        continue;
      }
      val = nextValue(list, i, "--module-path", "-p");
      if (val != null) {
        for (String entry : PATH_SEP.split(val)) {
          if (!entry.isEmpty()) {
            parsed.explicitModulePath.add(new File(entry));
          }
        }
        i += arg.indexOf('=') < 0 ? 1 : 0;
        continue;
      }
      val = nextValue(list, i, "--add-modules", null);
      if (val != null) {
        for (String raw : COMMA.split(val)) {
          String name = raw.trim();
          if ("ALL-MODULE-PATH".equals(name)) {
            parsed.addAllModulePath = true;
          } else if (!name.isEmpty() && !name.startsWith("ALL-")) {
            parsed.addedModules.add(name);
          }
        }
        i += arg.indexOf('=') < 0 ? 1 : 0;
        continue;
      }
      val = nextValue(list, i, "--limit-modules", null);
      if (val != null) {
        parsed.limitModules.clear();
        for (String raw : COMMA.split(val)) {
          String name = raw.trim();
          if (!name.isEmpty()) {
            parsed.limitModules.add(name);
          }
        }
        i += arg.indexOf('=') < 0 ? 1 : 0;
        continue;
      }
      val = nextValue(list, i, "--release", null);
      if (val != null) {
        int ver = parseJavaMajorVersion(val);
        if (ver > 0) {
          parsed.releaseVersion = ver;
        }
        i += arg.indexOf('=') < 0 ? 1 : 0;
        continue;
      }
      val = nextValue(list, i, "--target", "-target");
      if (val != null) {
        int ver = parseJavaMajorVersion(val);
        if (ver > 0) {
          parsed.targetVersion = ver;
        }
        i += arg.indexOf('=') < 0 ? 1 : 0;
        continue;
      }
      val = nextValue(list, i, "--add-reads", null);
      if (val != null) {
        int eq = val.indexOf('=');
        if (eq > 0 && eq + 1 < val.length()) {
          String src = val.substring(0, eq).trim();
          for (String target : COMMA.split(val.substring(eq + 1))) {
            if ("ALL-UNNAMED".equals(target.trim()) && !src.isEmpty()) {
              parsed.existingAllUnnamedReads.add(src);
              break;
            }
          }
        }
        i += arg.indexOf('=') < 0 ? 1 : 0;
      }
    }
    return parsed;
  }

  private static String nextValue(List<String> list, int i, String longOpt, String shortOpt) {
    String arg = list.get(i);
    if ((longOpt.equals(arg) || (shortOpt != null && shortOpt.equals(arg)))
        && i + 1 < list.size()) {
      return list.get(i + 1);
    }
    String prefix = longOpt + "=";
    return arg.startsWith(prefix) ? arg.substring(prefix.length()) : null;
  }

  public static int parseJavaMajorVersion(String version) {
    if (version == null) {
      return -1;
    }
    String s = version.trim();
    if (s.startsWith("1.")) {
      s = s.substring(2);
    }
    int end = 0;
    while (end < s.length() && s.charAt(end) >= '0' && s.charAt(end) <= '9') {
      end++;
    }
    if (end == 0) {
      return -1;
    }
    try {
      int major = Integer.parseInt(s.substring(0, end));
      return major > 0 ? major : -1;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  public static int readJavaMajorVersionFromJavaHome(File javaHome) {
    Path releaseFile = javaHome != null ? new File(javaHome, "release").toPath() : null;
    if (releaseFile == null || !Files.isRegularFile(releaseFile)) {
      return -1;
    }
    try {
      for (String line : Files.readAllLines(releaseFile, StandardCharsets.UTF_8)) {
        if (line.startsWith("JAVA_VERSION=")) {
          return parseJavaMajorVersion(line
            .substring("JAVA_VERSION=".length())
            .trim()
            .replace("\"", "")
          );
        }
      }
    } catch (IOException e) {
      LOGGER.debug("Could not read Java version from {}", releaseFile, e);
    }
    return -1;
  }

  public static int resolveEffectiveJavaVersion(int compilerJdkVersion, int taskTargetVersion) {
    int jdk = compilerJdkVersion > 0 ? compilerJdkVersion : CURRENT_JAVA_VERSION;
    if (taskTargetVersion > 0) {
      return jdk > 0 ? Math.min(jdk, taskTargetVersion) : taskTargetVersion;
    }
    return jdk;
  }

  private static int effectiveJavaVersion(
      int compilerJavaVersion,
      int argsReleaseVersion,
      int argsTargetVersion
  ) {
    int argVersion = argsReleaseVersion > 0 ? argsReleaseVersion : argsTargetVersion;
    if (argVersion > 0) {
      return argVersion;
    }
    return compilerJavaVersion > 0 ? compilerJavaVersion : CURRENT_JAVA_VERSION;
  }

  private static Map<String, ModuleInfo> restrictToObservableModules(
      Map<String, ModuleInfo> available,
      Set<String> limitModules
  ) {
    Set<String> observable = new HashSet<>();
    Queue<String> queue = new ArrayDeque<>();
    for (String root : limitModules) {
      if (available.containsKey(root) && observable.add(root)) {
        queue.add(root);
      }
    }
    while (!queue.isEmpty()) {
      for (String req : available.get(queue.poll()).requires) {
        if (available.containsKey(req) && observable.add(req)) {
          queue.add(req);
        }
      }
    }
    if (observable.isEmpty()) {
      return Collections.emptyMap();
    }
    Map<String, ModuleInfo> restricted = new LinkedHashMap<>();
    for (Map.Entry<String, ModuleInfo> entry : available.entrySet()) {
      if (observable.contains(entry.getKey())) {
        restricted.put(entry.getKey(), entry.getValue());
      }
    }
    return restricted;
  }

  private static Map<String, ModuleInfo> collectExplicitModules(
      List<File> explicitModulePath,
      Iterable<File> inferredClasspath,
      int targetJavaVersion
  ) {
    Map<String, ModuleInfo> modules = new LinkedHashMap<>();
    if (explicitModulePath != null) {
      for (File entry : explicitModulePath) {
        collectEntry(entry, true, targetJavaVersion, modules);
      }
    }
    if (inferredClasspath != null) {
      for (File entry : inferredClasspath) {
        collectEntry(entry, false, targetJavaVersion, modules);
      }
    }
    return modules;
  }

  private static void collectEntry(
      File entry,
      boolean allowDirContainer,
      int targetJavaVersion,
      Map<String, ModuleInfo> target
  ) {
    if (entry == null || !entry.exists()) {
      return;
    }
    if (entry.isDirectory()) {
      File moduleInfoClass = new File(entry, MODULE_INFO_CLASS);
      if (moduleInfoClass.isFile()) {
        ModuleInfo info = readModuleInfoFromClassFile(moduleInfoClass.toPath());
        if (info != null) {
          target.putIfAbsent(info.name, info);
        }
      } else if (allowDirContainer) {
        File[] children = entry.listFiles();
        if (children != null) {
          Arrays.sort(children);
          for (File child : children) {
            collectEntry(child, false, targetJavaVersion, target);
          }
        }
      }
    } else if (entry.isFile() && entry.getName().toLowerCase(Locale.ROOT).endsWith(".jar")) {
      ModuleInfo info = readModuleInfoFromJar(entry, targetJavaVersion);
      if (info != null) {
        target.putIfAbsent(info.name, info);
      }
    }
  }

  public static ModuleInfo readModuleInfoFromSource(Path path) {
    try {
      return parseModuleInfoSource(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
    } catch (Exception e) {
      LOGGER.debug("Could not read module descriptor from {}", path, e);
      return null;
    }
  }

  public static ModuleInfo parseModuleInfoSource(String content) {
    if (content == null || content.isEmpty()) {
      return null;
    }
    List<String> tokens = tokenizeModuleInfo(content);
    int i = 0;
    int n = tokens.size();
    while (i < n) {
      String tok = tokens.get(i);
      if ("import".equals(tok)) {
        while (i < n && !";".equals(tokens.get(i))) {
          i++;
        }
        i = Math.min(i + 1, n);
      } else if ("@".equals(tok)) {
        i = readQualifiedName(tokens, i + 1, null);
        if (i < n && "(".equals(tokens.get(i))) {
          int depth = 0;
          while (i < n) {
            String t = tokens.get(i++);
            if ("(".equals(t)) {
              depth++;
            } else if (")".equals(t) && --depth <= 0) {
              break;
            }
          }
        }
      } else if ("module".equals(tok)) {
        break;
      } else {
        i++;
      }
    }
    if (i >= n || !"module".equals(tokens.get(i))) {
      return null;
    }
    StringBuilder modName = new StringBuilder();
    i = readQualifiedName(tokens, i + 1, modName);
    if (modName.length() == 0 || i >= n || !"{".equals(tokens.get(i))) {
      return null;
    }
    i++;

    List<String> requires = new ArrayList<>();
    while (i < n && !"}".equals(tokens.get(i))) {
      if ("requires".equals(tokens.get(i))) {
        i++;
        while (i + 1 < n
            && ("transitive".equals(tokens.get(i)) || "static".equals(tokens.get(i)))
            && isIdent(tokens.get(i + 1))) {
          i++;
        }
        StringBuilder req = new StringBuilder();
        i = readQualifiedName(tokens, i, req);
        if (req.length() > 0) {
          requires.add(req.toString());
        }
      }
      while (i < n && !";".equals(tokens.get(i)) && !"}".equals(tokens.get(i))) {
        i++;
      }
      if (i < n && ";".equals(tokens.get(i))) {
        i++;
      }
    }
    return new ModuleInfo(modName.toString(), requires);
  }

  private static List<String> tokenizeModuleInfo(String s) {
    List<String> tokens = new ArrayList<>();
    int len = s.length();
    int i = 0;
    while (i < len) {
      char c = s.charAt(i);
      if (Character.isWhitespace(c) || c == '﻿') {
        i++;
      } else if (c == '/' && i + 1 < len && s.charAt(i + 1) == '/') {
        i += 2;
        while (i < len && s.charAt(i) != '\n' && s.charAt(i) != '\r') {
          i++;
        }
      } else if (c == '/' && i + 1 < len && s.charAt(i + 1) == '*') {
        int end = s.indexOf("*/", i + 2);
        i = end < 0 ? len : end + 2;
      } else if (c == '"' && i + 2 < len && s.charAt(i + 1) == '"' && s.charAt(i + 2) == '"') {
        i += 3;
        boolean closed = false;
        while (i + 2 < len) {
          if (s.charAt(i) == '\\') {
            i += 2;
          } else if (s.charAt(i) == '"' && s.charAt(i + 1) == '"' && s.charAt(i + 2) == '"') {
            i += 3;
            closed = true;
            break;
          } else {
            i++;
          }
        }
        if (!closed) {
          i = len;
        }
      } else if (c == '"' || c == '\'') {
        i = skipQuoted(s, i + 1, c);
      } else if ("{};.@()".indexOf(c) >= 0) {
        tokens.add(String.valueOf(c));
        i++;
      } else if (Character.isJavaIdentifierStart(c)) {
        int start = i++;
        while (i < len && Character.isJavaIdentifierPart(s.charAt(i))) {
          i++;
        }
        tokens.add(s.substring(start, i));
      } else {
        i++;
      }
    }
    return tokens;
  }

  private static int skipQuoted(String s, int i, char quote) {
    int len = s.length();
    while (i < len && s.charAt(i) != quote) {
      i += s.charAt(i) == '\\' ? 2 : 1;
    }
    return Math.min(i + 1, len);
  }

  private static boolean isIdent(String tok) {
    return !tok.isEmpty() && Character.isJavaIdentifierStart(tok.charAt(0));
  }

  private static int readQualifiedName(List<String> tokens, int i, StringBuilder out) {
    int n = tokens.size();
    if (i >= n || !isIdent(tokens.get(i))) {
      return i;
    }
    if (out != null) {
      out.append(tokens.get(i));
    }
    i++;
    while (i + 1 < n && ".".equals(tokens.get(i)) && isIdent(tokens.get(i + 1))) {
      if (out != null) {
        out.append('.').append(tokens.get(i + 1));
      }
      i += 2;
    }
    return i;
  }

  public static ModuleInfo readModuleInfoFromClassFile(Path classFile) {
    try (InputStream is = new BufferedInputStream(Files.newInputStream(classFile))) {
      return parseModuleInfoClass(is);
    } catch (Exception e) {
      LOGGER.debug("Could not read module-info.class from {}", classFile, e);
      return null;
    }
  }

  public static ModuleInfo readModuleInfoFromJar(File jarFile, int targetJavaVersion) {
    int effectiveVersion = targetJavaVersion > 0 ? targetJavaVersion : CURRENT_JAVA_VERSION;
    try (ZipFile zip = new ZipFile(jarFile)) {
      ZipEntry entry = findMultiReleaseModuleInfo(zip, effectiveVersion);
      if (entry == null) {
        entry = zip.getEntry(MODULE_INFO_CLASS);
      }
      if (entry == null) {
        return null;
      }
      try (InputStream is = new BufferedInputStream(zip.getInputStream(entry))) {
        return parseModuleInfoClass(is);
      }
    } catch (Exception e) {
      LOGGER.debug("Could not inspect JAR {} for module-info.class", jarFile, e);
      return null;
    }
  }

  private static ZipEntry findMultiReleaseModuleInfo(ZipFile zip, int targetJavaVersion)
      throws IOException {
    if (targetJavaVersion < 9) {
      return null;
    }
    ZipEntry mf = zip.getEntry("META-INF/MANIFEST.MF");
    if (mf == null) {
      return null;
    }
    try (InputStream is = zip.getInputStream(mf)) {
      if (!"true".equalsIgnoreCase(new Manifest(is).getMainAttributes().getValue("Multi-Release"))) {
        return null;
      }
    }
    ZipEntry best = null;
    int bestVer = -1;
    for (Enumeration<? extends ZipEntry> e = zip.entries(); e.hasMoreElements(); ) {
      ZipEntry cand = e.nextElement();
      String name = cand.getName();
      if (name.startsWith(VERSIONS_PREFIX) && name.endsWith(MODULE_INFO_SUFFIX)) {
        String verStr =
            name.substring(VERSIONS_PREFIX.length(), name.length() - MODULE_INFO_SUFFIX.length());
        int ver = parseMultiReleaseDirVersion(verStr);
        if (ver >= 9 && ver <= targetJavaVersion && ver > bestVer) {
          bestVer = ver;
          best = cand;
        }
      }
    }
    return best;
  }

  private static int parseMultiReleaseDirVersion(String verStr) {
    if (verStr.isEmpty() || verStr.charAt(0) == '0') {
      return -1;
    }
    for (int i = 0; i < verStr.length(); i++) {
      char c = verStr.charAt(i);
      if (c < '0' || c > '9') {
        return -1;
      }
    }
    try {
      return Integer.parseInt(verStr);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /**
   * Parses the JVMS §4.7.25 {@code Module} attribute without rejecting newer classfile versions.
   */
  public static ModuleInfo parseModuleInfoClass(InputStream in) throws IOException {
    DataInputStream dis = new DataInputStream(in);
    if (dis.readInt() != 0xCAFEBABE) {
      return null;
    }
    skipFully(dis, 4);

    int cpCount = dis.readUnsignedShort();
    String[] utf8 = new String[cpCount];
    int[] modIdx = new int[cpCount];
    for (int i = 1; i < cpCount; i++) {
      int tag = dis.readUnsignedByte();
      int size = tag < CP_SIZES.length ? CP_SIZES[tag] : 0;
      if (size == -1) {
        utf8[i] = dis.readUTF();
      } else if (size == -2) {
        modIdx[i] = dis.readUnsignedShort();
      } else if (size > 0) {
        skipFully(dis, size);
        if (size == 8) {
          i++;
        }
      } else {
        return null;
      }
    }
    // access_flags + this_class + super_class
    skipFully(dis, 6);
    // interfaces
    skipFully(dis, dis.readUnsignedShort() * 2);
    for (int m = 0; m < 2; m++) {
      // fields and methods
      int count = dis.readUnsignedShort();
      for (int i = 0; i < count; i++) {
        skipFully(dis, 6);
        int attrs = dis.readUnsignedShort();
        for (int a = 0; a < attrs; a++) {
          skipFully(dis, 2);
          int len = dis.readInt();
          if (len < 0) {
            return null;
          }
          skipFully(dis, len);
        }
      }
    }

    int attrs = dis.readUnsignedShort();
    for (int i = 0; i < attrs; i++) {
      int nameIdx = dis.readUnsignedShort();
      int len = dis.readInt();
      if (len < 0) {
        return null;
      }
      if ("Module".equals(utf8At(utf8, nameIdx))) {
        String modName = moduleNameAt(utf8, modIdx, dis.readUnsignedShort());
        if (modName == null || modName.isEmpty()) {
          return null;
        }
        // module_flags + module_version_index
        skipFully(dis, 4);
        int reqCount = dis.readUnsignedShort();
        List<String> requires = new ArrayList<>(reqCount);
        for (int r = 0; r < reqCount; r++) {
          String req = moduleNameAt(utf8, modIdx, dis.readUnsignedShort());
          // requires_flags + requires_version_index
          skipFully(dis, 4);
          if (req != null && !req.isEmpty()) {
            requires.add(req);
          }
        }
        return new ModuleInfo(modName, requires);
      }
      skipFully(dis, len);
    }
    return null;
  }

  private static String utf8At(String[] utf8, int idx) {
    return idx > 0 && idx < utf8.length ? utf8[idx] : null;
  }

  private static String moduleNameAt(String[] utf8, int[] modIdx, int idx) {
    return idx > 0 && idx < modIdx.length ? utf8At(utf8, modIdx[idx]) : null;
  }

  private static void skipFully(DataInputStream dis, int n) throws IOException {
    while (n > 0) {
      int skipped = dis.skipBytes(n);
      if (skipped > 0) {
        n -= skipped;
      } else if (dis.read() < 0) {
        throw new EOFException("Unexpected end of module-info.class");
      } else {
        n--;
      }
    }
  }

  public static void addStringArguments(Collection<String> target, Iterable<?> rawArgs) {
    if (rawArgs != null) {
      for (Object arg : rawArgs) {
        if (arg != null) {
          target.add(arg.toString());
        }
      }
    }
  }
}
