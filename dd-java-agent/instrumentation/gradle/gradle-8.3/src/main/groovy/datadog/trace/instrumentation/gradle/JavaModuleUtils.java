package datadog.trace.instrumentation.gradle;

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
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves JPMS module names that need {@code --add-reads <module>=ALL-UNNAMED} when compiling a
 * {@code JavaCompile} task with the Datadog compiler plugin.
 */
final class JavaModuleUtils {

  private static final Logger LOGGER = LoggerFactory.getLogger(JavaModuleUtils.class);

  private static final int CLASS_FILE_MAGIC = 0xCAFEBABE;
  private static final String MODULE_INFO_CLASS = "module-info.class";
  private static final String META_INF_VERSIONS_PREFIX = "META-INF/versions/";
  private static final String MODULE_INFO_SUFFIX = "/module-info.class";
  private static final String PATCH_MODULE_OPTION = "--patch-module";
  private static final String PATCH_MODULE_PREFIX = "--patch-module=";
  private static final String MODULE_PATH_OPTION = "--module-path";
  private static final String MODULE_PATH_PREFIX = "--module-path=";
  private static final String SHORT_MODULE_PATH_OPTION = "-p";
  private static final String ADD_MODULES_OPTION = "--add-modules";
  private static final String ADD_MODULES_PREFIX = "--add-modules=";
  private static final String ADD_READS_OPTION = "--add-reads";
  private static final String ADD_READS_PREFIX = "--add-reads=";

  private JavaModuleUtils() {}

  static final class ModuleInfo {
    final String name;
    final List<String> requires;

    ModuleInfo(String name, List<String> requires) {
      this.name = name;
      this.requires = requires;
    }
  }

  static final class ParsedCompilerArgs {
    final Set<String> patchedModules = new LinkedHashSet<>();
    final List<File> explicitModulePath = new ArrayList<>();
    final Set<String> addedModules = new LinkedHashSet<>();
    final Set<String> existingAllUnnamedReads = new HashSet<>();
  }

  /**
   * Computes the ordered set of JPMS module names for which {@code --add-reads
   * <module>=ALL-UNNAMED} should be passed to {@code javac} for a single compilation task.
   *
   * <p>Returns an empty set for classpath (unnamed-module) compilations so {@code javac} does not
   * emit {@code warning: module name in --add-reads option not found}, which fails {@code -Werror}
   * builds.
   */
  static Set<String> resolveModulesRequiringUnnamedRead(
      Iterable<File> moduleInfoSourceFiles,
      Iterable<File> classpathFiles,
      boolean inferModulePath,
      Iterable<String> existingCompilerArgs) {
    Set<String> modulesToRead = new LinkedHashSet<>();
    Queue<String> pendingRequires = new ArrayDeque<>();
    boolean hasModuleInfoSource = false;

    if (moduleInfoSourceFiles != null) {
      for (File moduleInfoFile : moduleInfoSourceFiles) {
        if (moduleInfoFile != null && moduleInfoFile.isFile()) {
          ModuleInfo info = readModuleInfoFromSource(moduleInfoFile.toPath());
          if (info != null) {
            hasModuleInfoSource = true;
            modulesToRead.add(info.name);
            pendingRequires.addAll(info.requires);
          }
        }
      }
    }

    ParsedCompilerArgs parsedArgs = parseCompilerArgs(existingCompilerArgs);
    modulesToRead.addAll(parsedArgs.patchedModules);

    if (modulesToRead.isEmpty()) {
      return Collections.emptySet();
    }

    boolean needsModulePathScan =
        !pendingRequires.isEmpty()
            || !parsedArgs.patchedModules.isEmpty()
            || !parsedArgs.addedModules.isEmpty();

    if (needsModulePathScan) {
      Map<String, ModuleInfo> availableModules =
          collectExplicitModules(
              parsedArgs.explicitModulePath,
              hasModuleInfoSource && inferModulePath ? classpathFiles : null);

      for (String patchedModule : parsedArgs.patchedModules) {
        ModuleInfo patchedInfo = availableModules.get(patchedModule);
        if (patchedInfo != null) {
          pendingRequires.addAll(patchedInfo.requires);
        }
      }
      for (String addedModule : parsedArgs.addedModules) {
        if (availableModules.containsKey(addedModule)) {
          pendingRequires.add(addedModule);
        }
      }

      while (!pendingRequires.isEmpty()) {
        String requiredModule = pendingRequires.poll();
        if (modulesToRead.contains(requiredModule)) {
          continue;
        }
        ModuleInfo dependency = availableModules.get(requiredModule);
        if (dependency == null) {
          continue;
        }
        modulesToRead.add(requiredModule);
        pendingRequires.addAll(dependency.requires);
      }
    }

    modulesToRead.removeAll(parsedArgs.existingAllUnnamedReads);
    return modulesToRead;
  }

  static ParsedCompilerArgs parseCompilerArgs(Iterable<String> args) {
    ParsedCompilerArgs parsed = new ParsedCompilerArgs();
    if (args == null) {
      return parsed;
    }

    List<String> list = new ArrayList<>();
    for (String arg : args) {
      if (arg != null) {
        list.add(arg);
      }
    }

    for (int i = 0; i < list.size(); i++) {
      String arg = list.get(i);
      if (PATCH_MODULE_OPTION.equals(arg) && i + 1 < list.size()) {
        addPatchedModule(parsed.patchedModules, list.get(++i));
      } else if (arg.startsWith(PATCH_MODULE_PREFIX)) {
        addPatchedModule(parsed.patchedModules, arg.substring(PATCH_MODULE_PREFIX.length()));
      } else if ((MODULE_PATH_OPTION.equals(arg) || SHORT_MODULE_PATH_OPTION.equals(arg))
          && i + 1 < list.size()) {
        addModulePathEntries(parsed.explicitModulePath, list.get(++i));
      } else if (arg.startsWith(MODULE_PATH_PREFIX)) {
        addModulePathEntries(parsed.explicitModulePath, arg.substring(MODULE_PATH_PREFIX.length()));
      } else if (ADD_MODULES_OPTION.equals(arg) && i + 1 < list.size()) {
        addModuleNames(parsed.addedModules, list.get(++i));
      } else if (arg.startsWith(ADD_MODULES_PREFIX)) {
        addModuleNames(parsed.addedModules, arg.substring(ADD_MODULES_PREFIX.length()));
      } else if (ADD_READS_OPTION.equals(arg) && i + 1 < list.size()) {
        addExistingAllUnnamedRead(parsed.existingAllUnnamedReads, list.get(++i));
      } else if (arg.startsWith(ADD_READS_PREFIX)) {
        addExistingAllUnnamedRead(
            parsed.existingAllUnnamedReads, arg.substring(ADD_READS_PREFIX.length()));
      }
    }

    return parsed;
  }

  private static void addPatchedModule(Set<String> target, String value) {
    int eq = value.indexOf('=');
    if (eq > 0) {
      String moduleName = value.substring(0, eq).trim();
      if (!moduleName.isEmpty()) {
        target.add(moduleName);
      }
    }
  }

  private static void addModulePathEntries(List<File> target, String pathValue) {
    if (pathValue == null || pathValue.isEmpty()) {
      return;
    }
    String separator = File.pathSeparator;
    int start = 0;
    while (start <= pathValue.length()) {
      int sepIdx = pathValue.indexOf(separator, start);
      String entry = sepIdx < 0 ? pathValue.substring(start) : pathValue.substring(start, sepIdx);
      if (!entry.isEmpty()) {
        target.add(new File(entry));
      }
      if (sepIdx < 0) {
        break;
      }
      start = sepIdx + separator.length();
    }
  }

  private static void addModuleNames(Set<String> target, String csv) {
    if (csv == null || csv.isEmpty()) {
      return;
    }
    int start = 0;
    while (start <= csv.length()) {
      int commaIdx = csv.indexOf(',', start);
      String name = (commaIdx < 0 ? csv.substring(start) : csv.substring(start, commaIdx)).trim();
      if (!name.isEmpty() && !name.startsWith("ALL-")) {
        target.add(name);
      }
      if (commaIdx < 0) {
        break;
      }
      start = commaIdx + 1;
    }
  }

  private static void addExistingAllUnnamedRead(Set<String> target, String value) {
    int eq = value.indexOf('=');
    if (eq <= 0 || eq + 1 >= value.length()) {
      return;
    }
    String sourceModule = value.substring(0, eq).trim();
    String targets = value.substring(eq + 1);
    int start = 0;
    while (start <= targets.length()) {
      int commaIdx = targets.indexOf(',', start);
      String t =
          (commaIdx < 0 ? targets.substring(start) : targets.substring(start, commaIdx)).trim();
      if ("ALL-UNNAMED".equals(t) && !sourceModule.isEmpty()) {
        target.add(sourceModule);
        return;
      }
      if (commaIdx < 0) {
        break;
      }
      start = commaIdx + 1;
    }
  }

  private static Map<String, ModuleInfo> collectExplicitModules(
      List<File> explicitModulePath, Iterable<File> inferredClasspath) {
    Map<String, ModuleInfo> modules = new HashMap<>();
    if (explicitModulePath != null) {
      for (File entry : explicitModulePath) {
        collectExplicitModuleEntry(entry, true, modules);
      }
    }
    if (inferredClasspath != null) {
      for (File entry : inferredClasspath) {
        collectExplicitModuleEntry(entry, false, modules);
      }
    }
    return modules;
  }

  private static void collectExplicitModuleEntry(
      File entry, boolean allowModuleDirContainer, Map<String, ModuleInfo> target) {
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
      } else if (allowModuleDirContainer) {
        // Explicit --module-path may point to a directory containing modular JARs or exploded
        // modules
        File[] children = entry.listFiles();
        if (children != null) {
          for (File child : children) {
            collectExplicitModuleEntry(child, false, target);
          }
        }
      }
    } else if (entry.isFile() && entry.getName().toLowerCase(Locale.ROOT).endsWith(".jar")) {
      ModuleInfo info = readModuleInfoFromJar(entry);
      if (info != null) {
        target.putIfAbsent(info.name, info);
      }
    }
  }

  static ModuleInfo readModuleInfoFromSource(Path moduleInfoPath) {
    try {
      byte[] bytes = Files.readAllBytes(moduleInfoPath);
      return parseModuleInfoSource(new String(bytes, StandardCharsets.UTF_8));
    } catch (Exception e) {
      LOGGER.debug("Could not read module descriptor from {}", moduleInfoPath, e);
      return null;
    }
  }

  static ModuleInfo parseModuleInfoSource(String content) {
    if (content == null || content.isEmpty()) {
      return null;
    }
    List<String> tokens = tokenizeModuleInfo(content);
    int i = 0;
    int n = tokens.size();

    while (i < n) {
      String token = tokens.get(i);
      if ("import".equals(token)) {
        i++;
        while (i < n && !";".equals(tokens.get(i))) {
          i++;
        }
        if (i < n) {
          i++;
        }
      } else if ("@".equals(token)) {
        i++;
        i = skipQualifiedName(tokens, i);
        if (i < n && "(".equals(tokens.get(i))) {
          i = skipBalancedParens(tokens, i);
        }
      } else if ("open".equals(token)) {
        if (i + 1 < n && "module".equals(tokens.get(i + 1))) {
          i++;
          break;
        }
        i++;
      } else if ("module".equals(token)) {
        break;
      } else {
        i++;
      }
    }

    if (i >= n || !"module".equals(tokens.get(i))) {
      return null;
    }
    i++; // consume "module"

    StringBuilder nameBuilder = new StringBuilder();
    i = readQualifiedName(tokens, i, nameBuilder);
    if (nameBuilder.length() == 0 || i >= n || !"{".equals(tokens.get(i))) {
      return null;
    }
    String moduleName = nameBuilder.toString();
    i++; // consume "{"

    List<String> requires = new ArrayList<>();
    while (i < n && !"}".equals(tokens.get(i))) {
      if ("requires".equals(tokens.get(i))) {
        i++;
        while (i < n
            && ("transitive".equals(tokens.get(i)) || "static".equals(tokens.get(i)))
            && i + 1 < n
            && isIdentifierToken(tokens.get(i + 1))) {
          i++;
        }
        StringBuilder reqBuilder = new StringBuilder();
        i = readQualifiedName(tokens, i, reqBuilder);
        if (reqBuilder.length() > 0) {
          requires.add(reqBuilder.toString());
        }
      }
      while (i < n && !";".equals(tokens.get(i)) && !"}".equals(tokens.get(i))) {
        i++;
      }
      if (i < n && ";".equals(tokens.get(i))) {
        i++;
      }
    }

    return new ModuleInfo(moduleName, requires);
  }

  private static List<String> tokenizeModuleInfo(String content) {
    List<String> tokens = new ArrayList<>();
    int len = content.length();
    int i = 0;

    while (i < len) {
      char c = content.charAt(i);
      if (Character.isWhitespace(c) || c == '\uFEFF') {
        i++;
      } else if (c == '/' && i + 1 < len && content.charAt(i + 1) == '/') {
        i += 2;
        while (i < len && content.charAt(i) != '\n' && content.charAt(i) != '\r') {
          i++;
        }
      } else if (c == '/' && i + 1 < len && content.charAt(i + 1) == '*') {
        i += 2;
        while (i + 1 < len && !(content.charAt(i) == '*' && content.charAt(i + 1) == '/')) {
          i++;
        }
        i = i + 1 < len ? i + 2 : len;
      } else if (c == '"') {
        if (i + 2 < len && content.charAt(i + 1) == '"' && content.charAt(i + 2) == '"') {
          i += 3;
          boolean closed = false;
          while (i + 2 < len) {
            if (content.charAt(i) == '\\') {
              i += 2;
            } else if (content.charAt(i) == '"'
                && content.charAt(i + 1) == '"'
                && content.charAt(i + 2) == '"') {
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
        } else {
          i++;
          while (i < len && content.charAt(i) != '"') {
            if (content.charAt(i) == '\\') {
              i += 2;
            } else {
              i++;
            }
          }
          if (i < len) {
            i++;
          }
        }
      } else if (c == '\'') {
        i++;
        while (i < len && content.charAt(i) != '\'') {
          if (content.charAt(i) == '\\') {
            i += 2;
          } else {
            i++;
          }
        }
        if (i < len) {
          i++;
        }
      } else if (c == '{' || c == '}' || c == ';' || c == '.' || c == '@' || c == '(' || c == ')') {
        tokens.add(String.valueOf(c));
        i++;
      } else if (Character.isJavaIdentifierStart(c)) {
        int start = i;
        i++;
        while (i < len && Character.isJavaIdentifierPart(content.charAt(i))) {
          i++;
        }
        tokens.add(content.substring(start, i));
      } else {
        i++;
      }
    }

    return tokens;
  }

  private static boolean isIdentifierToken(String token) {
    return !token.isEmpty() && Character.isJavaIdentifierStart(token.charAt(0));
  }

  private static int readQualifiedName(List<String> tokens, int index, StringBuilder out) {
    int n = tokens.size();
    if (index >= n || !isIdentifierToken(tokens.get(index))) {
      return index;
    }
    out.append(tokens.get(index++));
    while (index + 1 < n
        && ".".equals(tokens.get(index))
        && isIdentifierToken(tokens.get(index + 1))) {
      out.append('.').append(tokens.get(index + 1));
      index += 2;
    }
    return index;
  }

  private static int skipQualifiedName(List<String> tokens, int index) {
    int n = tokens.size();
    if (index >= n || !isIdentifierToken(tokens.get(index))) {
      return index;
    }
    index++;
    while (index + 1 < n
        && ".".equals(tokens.get(index))
        && isIdentifierToken(tokens.get(index + 1))) {
      index += 2;
    }
    return index;
  }

  private static int skipBalancedParens(List<String> tokens, int index) {
    int n = tokens.size();
    int depth = 0;
    while (index < n) {
      String token = tokens.get(index++);
      if ("(".equals(token)) {
        depth++;
      } else if (")".equals(token)) {
        depth--;
        if (depth <= 0) {
          break;
        }
      }
    }
    return index;
  }

  static ModuleInfo readModuleInfoFromClassFile(Path classFile) {
    try (InputStream is = new BufferedInputStream(Files.newInputStream(classFile))) {
      return parseModuleInfoClass(is);
    } catch (Exception e) {
      LOGGER.debug("Could not read module-info.class from {}", classFile, e);
      return null;
    }
  }

  static ModuleInfo readModuleInfoFromJar(File jarFile) {
    try (ZipFile zipFile = new ZipFile(jarFile)) {
      ZipEntry entry = zipFile.getEntry(MODULE_INFO_CLASS);
      if (entry == null) {
        entry = findMultiReleaseModuleInfoEntry(zipFile);
      }
      if (entry == null) {
        return null;
      }
      try (InputStream is = new BufferedInputStream(zipFile.getInputStream(entry))) {
        return parseModuleInfoClass(is);
      }
    } catch (Exception e) {
      LOGGER.debug("Could not inspect JAR {} for module-info.class", jarFile, e);
      return null;
    }
  }

  private static ZipEntry findMultiReleaseModuleInfoEntry(ZipFile zipFile) throws IOException {
    ZipEntry manifestEntry = zipFile.getEntry("META-INF/MANIFEST.MF");
    if (manifestEntry == null) {
      return null;
    }
    try (InputStream is = zipFile.getInputStream(manifestEntry)) {
      Manifest manifest = new Manifest(is);
      if (!"true".equalsIgnoreCase(manifest.getMainAttributes().getValue("Multi-Release"))) {
        return null;
      }
    }

    ZipEntry best = null;
    int bestVersion = -1;
    Enumeration<? extends ZipEntry> entries = zipFile.entries();
    while (entries.hasMoreElements()) {
      ZipEntry candidate = entries.nextElement();
      String name = candidate.getName();
      if (name.startsWith(META_INF_VERSIONS_PREFIX) && name.endsWith(MODULE_INFO_SUFFIX)) {
        String versionPart =
            name.substring(
                META_INF_VERSIONS_PREFIX.length(), name.length() - MODULE_INFO_SUFFIX.length());
        try {
          int version = Integer.parseInt(versionPart);
          if (version > bestVersion) {
            bestVersion = version;
            best = candidate;
          }
        } catch (NumberFormatException ignored) {
          // ignore non-numeric entries under META-INF/versions/
        }
      }
    }
    return best;
  }

  /**
   * Parses the {@code Module} attribute from a {@code module-info.class} stream (JVMS §4.7.25)
   * without rejecting newer classfile major versions (e.g., when a Gradle daemon runs on an older
   * JDK than the compilation toolchain).
   */
  static ModuleInfo parseModuleInfoClass(InputStream in) throws IOException {
    DataInputStream dis = new DataInputStream(in);
    if (dis.readInt() != CLASS_FILE_MAGIC) {
      return null;
    }
    skipFully(dis, 4); // minor_version + major_version

    int cpCount = dis.readUnsignedShort();
    String[] utf8 = new String[cpCount];
    int[] moduleNameIndices = new int[cpCount];

    for (int i = 1; i < cpCount; i++) {
      int tag = dis.readUnsignedByte();
      switch (tag) {
        case 1: // CONSTANT_Utf8
          utf8[i] = dis.readUTF();
          break;
        case 3: // CONSTANT_Integer
        case 4: // CONSTANT_Float
        case 9: // CONSTANT_Fieldref
        case 10: // CONSTANT_Methodref
        case 11: // CONSTANT_InterfaceMethodref
        case 12: // CONSTANT_NameAndType
        case 17: // CONSTANT_Dynamic
        case 18: // CONSTANT_InvokeDynamic
          skipFully(dis, 4);
          break;
        case 5: // CONSTANT_Long
        case 6: // CONSTANT_Double
          skipFully(dis, 8);
          i++; // takes two constant pool entries
          break;
        case 7: // CONSTANT_Class
        case 8: // CONSTANT_String
        case 16: // CONSTANT_MethodType
        case 20: // CONSTANT_Package
          skipFully(dis, 2);
          break;
        case 15: // CONSTANT_MethodHandle
          skipFully(dis, 3);
          break;
        case 19: // CONSTANT_Module
          moduleNameIndices[i] = dis.readUnsignedShort();
          break;
        default:
          return null;
      }
    }

    skipFully(dis, 6); // access_flags + this_class + super_class
    int interfacesCount = dis.readUnsignedShort();
    skipFully(dis, interfacesCount * 2);
    skipMembers(dis); // fields
    skipMembers(dis); // methods

    int attributesCount = dis.readUnsignedShort();
    for (int i = 0; i < attributesCount; i++) {
      int attrNameIndex = dis.readUnsignedShort();
      int attrLength = dis.readInt();
      if (attrLength < 0) {
        return null;
      }
      if ("Module".equals(resolveUtf8(utf8, attrNameIndex))) {
        int moduleNameIdx = dis.readUnsignedShort();
        String moduleName = resolveModuleName(utf8, moduleNameIndices, moduleNameIdx);
        if (moduleName == null || moduleName.isEmpty()) {
          return null;
        }
        skipFully(dis, 4); // module_flags + module_version_index
        int requiresCount = dis.readUnsignedShort();
        List<String> requires = new ArrayList<>(requiresCount);
        for (int r = 0; r < requiresCount; r++) {
          int reqIdx = dis.readUnsignedShort();
          skipFully(dis, 4); // requires_flags + requires_version_index
          String reqName = resolveModuleName(utf8, moduleNameIndices, reqIdx);
          if (reqName != null && !reqName.isEmpty()) {
            requires.add(reqName);
          }
        }
        return new ModuleInfo(moduleName, requires);
      } else {
        skipFully(dis, attrLength);
      }
    }
    return null;
  }

  private static String resolveUtf8(String[] utf8, int index) {
    return index > 0 && index < utf8.length ? utf8[index] : null;
  }

  private static String resolveModuleName(String[] utf8, int[] moduleNameIndices, int moduleIndex) {
    if (moduleIndex <= 0 || moduleIndex >= moduleNameIndices.length) {
      return null;
    }
    return resolveUtf8(utf8, moduleNameIndices[moduleIndex]);
  }

  private static void skipMembers(DataInputStream dis) throws IOException {
    int count = dis.readUnsignedShort();
    for (int i = 0; i < count; i++) {
      skipFully(dis, 6); // access_flags + name_index + descriptor_index
      int attrCount = dis.readUnsignedShort();
      for (int a = 0; a < attrCount; a++) {
        skipFully(dis, 2); // attribute_name_index
        int attrLen = dis.readInt();
        if (attrLen < 0) {
          throw new EOFException("Negative attribute length");
        }
        skipFully(dis, attrLen);
      }
    }
  }

  private static void skipFully(DataInputStream dis, int bytesToSkip) throws IOException {
    int remaining = bytesToSkip;
    while (remaining > 0) {
      int skipped = dis.skipBytes(remaining);
      if (skipped <= 0) {
        if (dis.read() < 0) {
          throw new EOFException("Unexpected end of module-info.class");
        }
        remaining--;
      } else {
        remaining -= skipped;
      }
    }
  }

  static void addStringArguments(Collection<String> target, Iterable<?> rawArgs) {
    if (rawArgs == null) {
      return;
    }
    for (Object arg : rawArgs) {
      if (arg != null) {
        target.add(arg.toString());
      }
    }
  }
}
