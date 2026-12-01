package datadog.trace.agent.tooling;

import static datadog.trace.agent.tooling.InstrumenterModuleFilter.ALL_MODULES;
import static datadog.trace.agent.tooling.InstrumenterModuleFilter.forTargetSystemsOrNeedToEarlyLoad;
import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Arrays.asList;
import static java.util.Collections.disjoint;
import static java.util.Collections.emptyList;
import static java.util.Collections.singleton;
import static java.util.Collections.singletonList;

import datadog.trace.agent.tooling.bytebuddy.SharedTypePools;
import datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyMatchers;
import datadog.trace.agent.tooling.bytebuddy.matcher.HierarchyTriggers;
import datadog.trace.agent.tooling.bytebuddy.matcher.MemoizedMarkers;
import datadog.trace.util.Strings;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import javax.annotation.Nullable;
import net.bytebuddy.matcher.ElementMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Maintains an index of known {@link InstrumenterModule}s and their expected transformations.
 *
 * <p>This index is not thread-safe; it expects only one thread to iterate over it at a time. It
 * also assumes indexed types have simple ASCII names which are less than 256 characters long. Also,
 * because it encodes enabled systems as a 2-byte bitset, it can support at most 16 distinct
 * TargetSystem values.
 */
final class InstrumenterIndex {
  private static final Logger log = LoggerFactory.getLogger(InstrumenterIndex.class);

  private static final String INSTRUMENTER_INDEX_NAME = "instrumenter.index";

  // Special memberCount that indicates a module contains itself as a transformation
  private static final int SELF_MEMBERSHIP = 0xFF;

  /** Bit to signal that the encoded item has target system overrides */
  private static final int HAS_TARGET_SYSTEMS_OVERRIDES_FLAG = 0x01;

  /**
   * Bit to signal that the module needs to be early loaded regardless its applicability (i.e. it is
   * instance of <code>
   * ExcludeFilterProvider</code> or <code>JavaModuleOpenProvider</code>)
   */
  private static final int NEEDS_EARLY_LOAD_FLAG = 0x02;

  /**
   * Bit to signal that the module can be loaded lazily: all its members match known types (so the
   * {@link KnownTypesIndex} can match them without loading the module), it has no per-advice target
   * system overrides, and doesn't need early loading. A module with context stores qualifies only
   * if they can be set up without loading it, see {@link #LAZY_CONTEXT_STORES_FLAG}.
   */
  private static final int LAZY_LOADABLE_FLAG = 0x04;

  /**
   * Bit to signal that a lazily loadable module declares context stores. Its integration names,
   * stores and the types that activate them follow the flags, so the stores are set up at startup
   * as if the module were loaded: a key class that loads before the module still gets its field.
   */
  private static final int LAZY_CONTEXT_STORES_FLAG = 0x08;

  /**
   * Prototype: bit to signal that a lazily loadable module has hierarchy members, all with known
   * supertype triggers. The trigger names follow its context stores (if any): the module is loaded
   * the first time a type with one of those names has its matches computed.
   */
  private static final int LAZY_HIERARCHY_FLAG = 0x10;

  /** Prototype switch: also defer modules with hierarchy members. */
  private static final boolean DEFER_HIERARCHY = Boolean.getBoolean("dd.prototype.lazy.hierarchy");

  /** Most entries a byte-counted list in the index can hold. */
  private static final int MAX_LIST_SIZE = 0xFF;

  static final ClassLoader instrumenterClassLoader = Instrumenter.class.getClassLoader();

  private final int instrumentationCount;
  private final int transformationCount;

  private final InstrumenterModule[] modules;

  // packed sequence of module type names and their expected member names:
  // module1, targetSystems, flags, memberCount, memberA, memberB, (targetSystemOverrides), module2,
  // memberCount, memberC, ...
  // (each string is encoded as its length plus that number of ASCII bytes)
  private final byte[] packedNames;
  private int nameIndex;

  // when non-null, lazily loadable modules are recorded here instead of being built
  private Map<Integer, LazyModule> lazyModules;

  // current module details
  private int instrumentationId = -1;
  private String moduleName;
  private int memberCount;
  private boolean hasTargetSystemOverrides;

  // current member details
  private int transformationId = -1;
  private String memberName;
  private Map<String, Set<InstrumenterModule.TargetSystem>> memberAdviceTargetSystemOverrides;

  private InstrumenterIndex(int instrumentationCount, int transformationCount, byte[] packedNames) {
    this.modules = new InstrumenterModule[instrumentationCount];
    this.instrumentationCount = instrumentationCount;
    this.transformationCount = transformationCount;
    this.packedNames = packedNames;
  }

  /**
   * Queries the index to select modules that either belong to the enabled targetSystems or that
   * provide an ExcludeFilter
   *
   * @param enabledSystems the enabled target systems
   * @return an iterable of modules that apply.
   */
  public Iterable<InstrumenterModule> modules(
      final Set<InstrumenterModule.TargetSystem> enabledSystems) {
    return modules(forTargetSystemsOrNeedToEarlyLoad(enabledSystems));
  }

  public Iterable<InstrumenterModule> modules() {
    return modules(ALL_MODULES);
  }

  public Iterable<InstrumenterModule> modules(final InstrumenterModuleFilter filter) {
    return () -> new ModuleIterator(filter);
  }

  final class ModuleIterator implements Iterator<InstrumenterModule> {
    private final InstrumenterModuleFilter filter;
    private InstrumenterModule module;

    ModuleIterator(final InstrumenterModuleFilter filter) {
      this.filter = filter;
      restart();
    }

    @Override
    public boolean hasNext() {
      while (null == module && hasNextModule()) {
        module = nextModule(filter);
      }
      return null != module;
    }

    @Override
    public InstrumenterModule next() {
      if (hasNext()) {
        InstrumenterModule result = module;
        module = null;
        return result;
      } else {
        throw new NoSuchElementException();
      }
    }
  }

  /** A module whose loading is deferred until one of its known types is first matched. */
  static final class LazyModule {
    final int instrumentationId;
    final String moduleName;
    final int firstTransformationId;
    final int transformationCount;
    // the module's context stores, set up at startup; null if it declares none
    @Nullable final LazyContextStores contextStores;
    // prototype: names whose first memoization loads the module; null if it has no hierarchy
    @Nullable final String[] hierarchyTriggers;

    LazyModule(
        int instrumentationId,
        String moduleName,
        int firstTransformationId,
        int transformationCount,
        @Nullable LazyContextStores contextStores) {
      this(
          instrumentationId,
          moduleName,
          firstTransformationId,
          transformationCount,
          contextStores,
          null);
    }

    LazyModule(
        int instrumentationId,
        String moduleName,
        int firstTransformationId,
        int transformationCount,
        @Nullable LazyContextStores contextStores,
        @Nullable String[] hierarchyTriggers) {
      this.instrumentationId = instrumentationId;
      this.moduleName = moduleName;
      this.firstTransformationId = firstTransformationId;
      this.transformationCount = transformationCount;
      this.contextStores = contextStores;
      this.hierarchyTriggers = hierarchyTriggers;
    }

    /** Loads and creates the module; {@code null} if that fails. */
    InstrumenterModule load() {
      return buildModule(moduleName);
    }
  }

  /**
   * The context stores of a lazily loadable module, as recorded in the index: what's needed to set
   * them up at startup without loading the module.
   */
  static final class LazyContextStores {
    /** The module's integration names, to check whether it's enabled. */
    final String[] integrationNames;

    final String[] keyClassNames;
    final String[] contextClassNames;

    /** Activate the stores in a class loader with one of these types; empty means any loader. */
    final String[] activationTypes;

    LazyContextStores(
        String[] integrationNames,
        String[] keyClassNames,
        String[] contextClassNames,
        String[] activationTypes) {
      this.integrationNames = integrationNames;
      this.keyClassNames = keyClassNames;
      this.contextClassNames = contextClassNames;
      this.activationTypes = activationTypes;
    }
  }

  /**
   * Defers loading of lazily loadable modules: from now on, iterating over the index records them
   * (see {@link #lazyModules()}) instead of building them.
   */
  void deferLazyModules() {
    if (null == lazyModules) {
      lazyModules = new HashMap<>();
    }
  }

  /**
   * Drops the modules built so far. Their classes live in a class loader that the agent holds only
   * weakly, so they can be unloaded once installation is done; keeping this index for lazy loading
   * mustn't keep them alive. Lazy loads build their modules afresh.
   */
  void releaseModules() {
    java.util.Arrays.fill(modules, null);
  }

  /** Modules recorded for lazy loading, keyed by instrumentation id. */
  Map<Integer, LazyModule> lazyModules() {
    return null != lazyModules ? lazyModules : java.util.Collections.emptyMap();
  }

  /** Maximum known count of {@link InstrumenterModule} instrumentations. */
  public int instrumentationCount() {
    return instrumentationCount;
  }

  /** Maximum known count of {@link Instrumenter} transformations. */
  public int transformationCount() {
    return transformationCount;
  }

  /** Returns the id allocated to the instrumentation; {@code -1} if unknown. */
  public int instrumentationId(InstrumenterModule module) {
    if (module.getClass().getName().equals(moduleName)) {
      return instrumentationId;
    }
    return -1;
  }

  /** Returns the id allocated to the transformation; {@code -1} if unknown. */
  public int transformationId(Instrumenter member) {
    if (null == memberName && memberCount > 0) {
      nextMember(); // move through expected members as transformations are applied
    }
    if (null != memberName && member.getClass().getName().endsWith(memberName)) {
      memberName = null; // mark member as used for this iteration
      return transformationId;
    }
    // reset back the overrides
    memberAdviceTargetSystemOverrides = null;
    return -1;
  }

  public boolean isAdviceEnabled(
      String adviceClass, Set<InstrumenterModule.TargetSystem> enabledSystems) {
    if (memberAdviceTargetSystemOverrides == null) {
      return true;
    }
    Set<InstrumenterModule.TargetSystem> targetSystemOverrides =
        memberAdviceTargetSystemOverrides.get(Strings.getSimpleName(adviceClass));
    return null == targetSystemOverrides || !disjoint(targetSystemOverrides, enabledSystems);
  }

  /** Resets the iteration to the start of the index. */
  void restart() {
    nameIndex = 0;
    instrumentationId = -1;
    transformationId = -1;
    memberCount = 0;
    memberAdviceTargetSystemOverrides = null;
    hasTargetSystemOverrides = false;
  }

  /** Is there another known {@link InstrumenterModule} left in the index? */
  boolean hasNextModule() {
    return instrumentationCount - instrumentationId > 1;
  }

  /** Returns the next {@link InstrumenterModule} in the index. */
  InstrumenterModule nextModule(InstrumenterModuleFilter filter) {
    while (memberCount > 0) {
      skipMember(); // skip past unmatched members from previous module
    }
    InstrumenterModule module = modules[++instrumentationId];
    if (null != module) {
      // use data from previously loaded module
      moduleName = module.getClass().getName();
      skipName();
    } else {
      moduleName = readName();
    }
    // global module target systems
    final short systems = readShort();
    final Set<InstrumenterModule.TargetSystem> moduleTargetSystems = decodeTargetSystems(systems);
    // flags
    final byte flags = (byte) readNumber();
    final boolean needsEarlyLoad = decodeModuleNeedsEarlyLoad(flags);
    final boolean lazyLoadable = decodeModuleLazyLoadable(flags);
    final LazyContextStores contextStores =
        decodeModuleHasLazyContextStores(flags) ? readLazyContextStores() : null;
    final String[] hierarchyTriggers = decodeModuleHasLazyHierarchy(flags) ? readNames() : null;
    hasTargetSystemOverrides = decodeModuleHasTargetSystemOverrides(flags);
    memberAdviceTargetSystemOverrides = null;
    memberCount = readNumber();
    final int memberCountBefore = memberCount;
    if (SELF_MEMBERSHIP == memberCount) {
      transformationId++;
      memberName = moduleName;
      memberCount = 0;
      decodeTargetSystemOverrides();
    } else {
      memberName = null;
    }
    if (filter.test(moduleName, moduleTargetSystems, needsEarlyLoad)) {
      if (module == null
          && lazyLoadable
          && null != lazyModules
          && (null == hierarchyTriggers || DEFER_HIERARCHY)) {
        // record the module and its transformation ids instead of loading it
        int firstTransformationId =
            SELF_MEMBERSHIP == memberCountBefore ? transformationId : transformationId + 1;
        int count = SELF_MEMBERSHIP == memberCountBefore ? 1 : memberCount;
        lazyModules.computeIfAbsent(
            instrumentationId,
            id ->
                new LazyModule(
                    id,
                    moduleName,
                    firstTransformationId,
                    count,
                    contextStores,
                    hierarchyTriggers));
        return null;
      }
      if (module == null) {
        module = buildModule(moduleName);
        modules[instrumentationId] = module;
      }
      return module;
    } else {
      log.debug("Skipping module {} as it is excluded", moduleName);
    }
    return null;
  }

  private static InstrumenterModule buildModule(String moduleName) {
    try {
      @SuppressWarnings({"rawtypes", "unchecked"})
      Class<InstrumenterModule> nextType = (Class) instrumenterClassLoader.loadClass(moduleName);
      return nextType.getConstructor().newInstance();
    } catch (Throwable e) {
      log.error("Failed to build instrumentation module {}", moduleName, e);
      return null;
    }
  }

  /** Moves onto the next member in the expected sequence. */
  private void nextMember() {
    memberCount--;
    transformationId++;
    memberName = readName();
    decodeTargetSystemOverrides();
  }

  private void decodeTargetSystemOverrides() {
    if (hasTargetSystemOverrides) {
      int overrideCount = readNumber();
      if (overrideCount > 0) {
        memberAdviceTargetSystemOverrides = new HashMap<>(overrideCount * 4 / 3, 0.75f);
        for (int i = 0; i < overrideCount; i++) {
          memberAdviceTargetSystemOverrides.put(readName(), decodeTargetSystems(readShort()));
        }
      } else {
        memberAdviceTargetSystemOverrides = null;
      }
    }
  }

  /** Skips past the next member in the expected sequence. */
  private void skipMember() {
    memberCount--;
    transformationId++;
    skipName();
    if (hasTargetSystemOverrides) {
      // skip next N custom overrides
      for (int i = 0, overrideCount = readNumber(); i < overrideCount; i++) {
        skipName();
        // skip the target system short
        this.nameIndex += 2;
      }
    }
  }

  /** Reads the context stores that follow a lazily loadable module's flags. */
  private LazyContextStores readLazyContextStores() {
    String[] integrationNames = readNames();
    int storeCount = readNumber();
    String[] keyClassNames = new String[storeCount];
    String[] contextClassNames = new String[storeCount];
    for (int i = 0; i < storeCount; i++) {
      keyClassNames[i] = readName();
      contextClassNames[i] = readName();
    }
    String[] activationTypes = readNames();
    return new LazyContextStores(
        integrationNames, keyClassNames, contextClassNames, activationTypes);
  }

  /** Reads a byte-counted list of single-byte-encoded strings. */
  private String[] readNames() {
    String[] names = new String[readNumber()];
    for (int i = 0; i < names.length; i++) {
      names[i] = readName();
    }
    return names;
  }

  /** Reads a single-byte-encoded string from the packed name sequence. */
  private String readName() {
    int length = readNumber();
    String name = new String(packedNames, nameIndex, length, ISO_8859_1);
    nameIndex += length;
    return name;
  }

  /** Skips a single-byte-encoded string from the packed name sequence. */
  private void skipName() {
    int length = readNumber();
    nameIndex += length;
  }

  /** Reads an unsigned byte from the packed name sequence. */
  private int readNumber() {
    return 0xFF & (int) packedNames[nameIndex++];
  }

  private short readShort() {
    return (short) ((packedNames[nameIndex++] << 8) + (packedNames[nameIndex++] & 0xFF));
  }

  public static InstrumenterIndex readIndex() {
    URL indexResource = instrumenterClassLoader.getResource(INSTRUMENTER_INDEX_NAME);
    if (null != indexResource) {
      try (DataInputStream in =
          new DataInputStream(new BufferedInputStream(indexResource.openStream()))) {
        int instrumentationCount = in.readInt();
        int transformationCount = in.readInt();
        int packedNamesLength = in.readInt();
        byte[] packedNames = new byte[packedNamesLength];
        in.readFully(packedNames);
        return new InstrumenterIndex(instrumentationCount, transformationCount, packedNames);
      } catch (Throwable e) {
        log.error("Problem reading {}", INSTRUMENTER_INDEX_NAME, e);
      }
    }
    return buildIndex(); // fallback to runtime generation when testing
  }

  public static InstrumenterIndex buildIndex() {
    IndexGenerator indexGenerator = new IndexGenerator();
    indexGenerator.buildIndex();
    return toIndex(indexGenerator);
  }

  /** Builds an index of the given modules, in the given order; for tests. */
  static InstrumenterIndex buildIndex(List<InstrumenterModule> modules) {
    IndexGenerator indexGenerator = new IndexGenerator();
    indexGenerator.buildIndex(modules);
    return toIndex(indexGenerator);
  }

  private static InstrumenterIndex toIndex(IndexGenerator indexGenerator) {
    // bypass writing to file, convert into structure expected at runtime
    return new InstrumenterIndex(
        indexGenerator.instrumentationCount,
        indexGenerator.transformationCount,
        indexGenerator.packedNames.toByteArray());
  }

  /** Loads instrumentation modules annotated with {@code @AutoService}. */
  static List<InstrumenterModule> loadModules(ClassLoader loader) throws IOException {
    List<InstrumenterModule> modules = new ArrayList<>();
    for (String moduleName : loadModuleNames(loader)) {
      try {
        @SuppressWarnings({"rawtypes", "unchecked"})
        Class<InstrumenterModule> moduleType = (Class) loader.loadClass(moduleName);
        modules.add(moduleType.getConstructor().newInstance());
      } catch (Throwable e) {
        log.error("Failed to load instrumentation module {}", moduleName, e);
      }
    }
    // enforce module ordering (lowest-value first) before indexing
    modules.sort(Comparator.comparingInt(InstrumenterModule::order));
    return modules;
  }

  /** Loads the type names of instrumentation modules annotated with {@code @AutoService}. */
  private static String[] loadModuleNames(ClassLoader loader) throws IOException {
    Set<String> lines = new LinkedHashSet<>();
    Enumeration<URL> urls =
        loader.getResources("META-INF/services/datadog.trace.agent.tooling.InstrumenterModule");
    while (urls.hasMoreElements()) {
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(urls.nextElement().openStream(), UTF_8))) {
        String line = reader.readLine();
        while (line != null) {
          lines.add(line);
          line = reader.readLine();
        }
      }
    }
    return lines.toArray(new String[0]);
  }

  static byte encodeModuleFlags(final InstrumenterModule module, final boolean hasCustomOverrides) {
    byte ret = (byte) (hasCustomOverrides ? HAS_TARGET_SYSTEMS_OVERRIDES_FLAG : 0);
    if (module instanceof ExcludeFilterProvider || module instanceof JavaModuleOpenProvider) {
      ret |= (byte) NEEDS_EARLY_LOAD_FLAG;
    }
    if (isLazyLoadable(module, hasCustomOverrides)) {
      ret |= (byte) LAZY_LOADABLE_FLAG;
      if (!module.contextStore().isEmpty()) {
        ret |= (byte) LAZY_CONTEXT_STORES_FLAG;
      }
      Set<String> triggers = hierarchyTriggers(module);
      if (null != triggers && !triggers.isEmpty()) {
        ret |= (byte) LAZY_HIERARCHY_FLAG;
      }
    }
    return ret;
  }

  static boolean decodeModuleHasLazyHierarchy(byte flags) {
    return (flags & LAZY_HIERARCHY_FLAG) != 0;
  }

  /**
   * The supertype names that trigger loading a module with hierarchy members: the union of each
   * member's required names. Empty if it has no hierarchy members; {@code null} if any member's
   * requirement isn't known, or the names don't fit the index.
   */
  @Nullable
  static Set<String> hierarchyTriggers(InstrumenterModule module) {
    Set<String> triggers = new LinkedHashSet<>();
    for (Instrumenter member : module.typeInstrumentations()) {
      if (member instanceof Instrumenter.ForTypeHierarchy) {
        ElementMatcher<?> matcher = ((Instrumenter.ForTypeHierarchy) member).hierarchyMatcher();
        // a matched type must have one of these in its hierarchy, so the module does load...
        Set<String> required = HierarchyTriggers.requiredSupertypes(matcher);
        if (null == required || required.isEmpty()) {
          return null;
        }
        // ...and it must load before any type whose memo its matchers read is memoized
        Set<String> all = HierarchyTriggers.allSupertypeNames(matcher);
        if (null == all) {
          return null;
        }
        triggers.addAll(all);
      }
    }
    if (triggers.size() > MAX_LIST_SIZE) {
      return null;
    }
    for (String trigger : triggers) {
      if (trigger.length() > MAX_LIST_SIZE) {
        return null;
      }
    }
    return triggers;
  }

  static boolean decodeModuleHasLazyContextStores(byte flags) {
    return (flags & LAZY_CONTEXT_STORES_FLAG) != 0;
  }

  /**
   * Writes what's needed to set up a lazily loadable module's context stores at startup: its
   * integration names, its stores, and the types that activate them (none if any loader does).
   */
  static void writeLazyContextStores(DataOutputStream out, InstrumenterModule module)
      throws IOException {
    List<String> integrationNames = new ArrayList<>();
    for (String name : module.names()) {
      integrationNames.add(name);
    }
    writeNames(out, integrationNames);
    Map<String, String> contextStore = module.contextStore();
    out.writeByte(contextStore.size());
    for (Map.Entry<String, String> store : contextStore.entrySet()) {
      writeName(out, store.getKey());
      writeName(out, store.getValue());
    }
    Set<String> activationTypes = contextStoreActivationTypes(module);
    writeNames(out, null != activationTypes ? activationTypes : emptyList());
  }

  private static void writeNames(DataOutputStream out, Collection<String> names)
      throws IOException {
    out.writeByte(names.size());
    for (String name : names) {
      writeName(out, name);
    }
  }

  private static void writeName(DataOutputStream out, String name) throws IOException {
    out.writeByte(name.length());
    out.writeBytes(name);
  }

  /**
   * The types whose presence in a class loader activates the module's context stores, as {@code
   * CombiningTransformerBuilder} computes them for a loaded module; {@code null} if any loader does
   * (a bootstrap member).
   */
  @Nullable
  static Set<String> contextStoreActivationTypes(InstrumenterModule module) {
    Set<String> types = new LinkedHashSet<>();
    for (Instrumenter member : module.typeInstrumentations()) {
      if (member instanceof Instrumenter.ForBootstrap) {
        return null;
      } else if (member instanceof Instrumenter.ForTypeHierarchy) {
        String marker = ((Instrumenter.ForTypeHierarchy) member).hierarchyMarkerType();
        if (null == marker) {
          return null;
        }
        types.add(marker);
      } else if (member instanceof Instrumenter.ForSingleType) {
        types.add(((Instrumenter.ForSingleType) member).instrumentedType());
      } else if (member instanceof Instrumenter.ForKnownTypes) {
        types.addAll(asList(((Instrumenter.ForKnownTypes) member).knownMatchingTypes()));
      }
    }
    return types;
  }

  /**
   * Whether a module's context stores can be set up from the index without loading it: whether it's
   * enabled depends only on its integration names, and it keeps the default class-loader matcher,
   * so the index has everything that decides where its stores apply.
   */
  static boolean canSetUpContextStoresLazily(InstrumenterModule module) {
    Map<String, String> contextStore = module.contextStore();
    if (contextStore.size() > MAX_LIST_SIZE) {
      return false;
    }
    for (Map.Entry<String, String> store : contextStore.entrySet()) {
      if (store.getKey().length() > MAX_LIST_SIZE || store.getValue().length() > MAX_LIST_SIZE) {
        return false;
      }
    }
    int nameCount = 0;
    for (String name : module.names()) {
      if (name.length() > MAX_LIST_SIZE) {
        return false;
      }
      nameCount++;
    }
    Set<String> activationTypes = contextStoreActivationTypes(module);
    if (nameCount > MAX_LIST_SIZE
        || (null != activationTypes && activationTypes.size() > MAX_LIST_SIZE)) {
      return false;
    }
    return declaredByInstrumenterModule(module, "isEnabled")
        && declaredByInstrumenterModule(module, "defaultEnabled")
        && declaredByInstrumenterModule(module, "classLoaderMatcher");
  }

  /** Whether the module inherits {@code InstrumenterModule}'s own no-argument {@code method}. */
  private static boolean declaredByInstrumenterModule(InstrumenterModule module, String method) {
    for (Class<?> type = module.getClass();
        type != InstrumenterModule.class;
        type = type.getSuperclass()) {
      try {
        type.getDeclaredMethod(method);
        return false; // overridden
      } catch (NoSuchMethodException notHere) {
        // keep looking up the hierarchy
      }
    }
    return true;
  }

  static boolean decodeModuleLazyLoadable(byte flags) {
    return (flags & LAZY_LOADABLE_FLAG) != 0;
  }

  /** Whether the module can be loaded lazily, see {@link #LAZY_LOADABLE_FLAG}. */
  static boolean isLazyLoadable(InstrumenterModule module, boolean hasCustomOverrides) {
    if (hasCustomOverrides
        || module instanceof ExcludeFilterProvider
        || module instanceof JavaModuleOpenProvider) {
      return false;
    }
    try {
      List<Instrumenter> members = module.typeInstrumentations();
      if (members.isEmpty()) {
        return false; // nothing to match lazily
      }
      for (Instrumenter member : members) {
        boolean knownTypes =
            member instanceof Instrumenter.ForSingleType
                || member instanceof Instrumenter.ForKnownTypes;
        boolean hierarchy = member instanceof Instrumenter.ForTypeHierarchy;
        if (!(knownTypes || hierarchy)
            || member instanceof Instrumenter.WithStructuralChange
            || member instanceof Instrumenter.ForConfiguredTypes
            || member instanceof Instrumenter.ForCallSite) {
          return false;
        }
      }
      if (null == hierarchyTriggers(module)) {
        return false; // a hierarchy member whose supertype requirement isn't known
      }
      if (createsMemoizedMatchers(members)) {
        return false;
      }
      return module.contextStore().isEmpty() || canSetUpContextStoresLazily(module);
    } catch (Throwable e) {
      return false;
    }
  }

  /**
   * Whether the members match with memoized matchers: a structure matcher, or a method matcher such
   * as {@code hasSuperMethod}. Memoized matchers read per-type results that may have been computed
   * before a lazily loaded module created them (a type is memoized as a supertype before it's
   * loaded itself), so such modules stay eager.
   */
  static boolean createsMemoizedMatchers(List<Instrumenter> members) {
    for (Instrumenter member : members) {
      if (member instanceof Instrumenter.WithTypeStructure
          && MemoizedMarkers.containsMemoized(
              ((Instrumenter.WithTypeStructure) member).structureMatcher())) {
        return true;
      }
      if (member instanceof Instrumenter.HasMethodAdvice) {
        boolean[] memoized = {false};
        ((Instrumenter.HasMethodAdvice) member)
            .methodAdvice((matcher, adviceClass, additionalAdviceClasses) -> {
              if (MemoizedMarkers.containsMemoized(matcher)) {
                memoized[0] = true;
              }
            });
        if (memoized[0]) {
          return true;
        }
      }
    }
    return false;
  }

  static boolean decodeModuleNeedsEarlyLoad(byte flags) {
    return (flags & NEEDS_EARLY_LOAD_FLAG) != 0;
  }

  static boolean decodeModuleHasTargetSystemOverrides(byte flags) {
    return (flags & HAS_TARGET_SYSTEMS_OVERRIDES_FLAG) != 0;
  }

  static short encodeTargetSystems(Set<InstrumenterModule.TargetSystem> targetSystems) {
    final int allTargetSystemsCount = InstrumenterModule.TargetSystem.values().length;
    // Safety check to ensure we don’t overflow the index if additional TargetSystem enums are added
    if (allTargetSystemsCount > 16) {
      throw new IllegalStateException(
          "Using a short will only allow encoding 16 different target systems, but found "
              + allTargetSystemsCount
              + ". Please use a larger data type for encoding/decoding this field.");
    }
    short ret = 0;
    for (InstrumenterModule.TargetSystem ts : targetSystems) {
      ret |= (short) (1 << ts.ordinal());
    }
    return ret;
  }

  static Set<InstrumenterModule.TargetSystem> decodeTargetSystems(final short targetSystems) {
    final Set<InstrumenterModule.TargetSystem> ret =
        EnumSet.noneOf(InstrumenterModule.TargetSystem.class);
    short i = 1;
    for (InstrumenterModule.TargetSystem targetSystem : InstrumenterModule.TargetSystem.values()) {
      if ((targetSystems & i) != 0) {
        ret.add(targetSystem);
      }
      i <<= 1;
    }
    return ret;
  }

  static Set<InstrumenterModule.TargetSystem> findModuleTargetSystems(
      final InstrumenterModule module) {
    final Set<InstrumenterModule.TargetSystem> ret =
        EnumSet.noneOf(InstrumenterModule.TargetSystem.class);
    for (InstrumenterModule.TargetSystem targetSystem : InstrumenterModule.TargetSystem.values()) {
      if (module.isApplicable(singleton(targetSystem))) {
        ret.add(targetSystem);
      }
    }
    return ret;
  }

  static void writeAdviceOverrides(
      final DataOutputStream out,
      Instrumenter instrumenter,
      Map<Instrumenter, Map<String, Set<InstrumenterModule.TargetSystem>>> allModuleOverrides)
      throws IOException {
    if (allModuleOverrides.isEmpty()) {
      return;
    }
    final Map<String, Set<InstrumenterModule.TargetSystem>> overrides =
        allModuleOverrides.get(instrumenter);
    if (overrides == null) {
      out.writeByte(0);
      return;
    }
    out.writeByte(overrides.size());
    for (Map.Entry<String, Set<InstrumenterModule.TargetSystem>> entry : overrides.entrySet()) {
      // pack target system and advice name
      out.writeByte(entry.getKey().length());
      out.writeBytes(entry.getKey());
      out.writeShort(encodeTargetSystems(entry.getValue()));
    }
  }

  /** Generates an index from known {@link InstrumenterModule}s on the build class-path. */
  static final class IndexGenerator {
    final ByteArrayOutputStream packedNames = new ByteArrayOutputStream();

    int instrumentationCount = 0;
    int transformationCount = 0;

    public void buildIndex() {
      try {
        buildIndex(loadModules(instrumenterClassLoader));
      } catch (IOException e) {
        throw new UncheckedIOException("Problem generating InstrumenterIndex", e);
      }
    }

    void buildIndex(List<InstrumenterModule> modules) {
      log.debug("Generating InstrumenterIndex");
      try (DataOutputStream out = new DataOutputStream(packedNames)) {
        for (InstrumenterModule module : modules) {
          String moduleName = module.getClass().getName();
          instrumentationCount++;
          // scan the advices to find overrides
          Map<Instrumenter, Map<String, Set<InstrumenterModule.TargetSystem>>> adviceOverrides =
              new HashMap<>();
          final Set<InstrumenterModule.TargetSystem> moduleTargetSystems =
              findModuleTargetSystems(module);
          for (Instrumenter instrumenter : module.typeInstrumentations()) {
            final Map<String, Set<InstrumenterModule.TargetSystem>> overrides =
                AdviceAppliesOnScanner.extractTargetSystemOverrides(instrumenter);
            overrides.forEach((ignored, systems) -> moduleTargetSystems.addAll(systems));
            if (!overrides.isEmpty()) {
              adviceOverrides.put(instrumenter, overrides);
            }
          }
          // merge all the overrides to have the largest condition for this module
          out.writeByte(moduleName.length());
          out.writeBytes(moduleName);
          // write the global target systems for the module
          out.writeShort(encodeTargetSystems(moduleTargetSystems));
          // write flags
          byte flags = encodeModuleFlags(module, !adviceOverrides.isEmpty());
          out.writeByte(flags);
          if (decodeModuleHasLazyContextStores(flags)) {
            writeLazyContextStores(out, module);
          }
          if (decodeModuleHasLazyHierarchy(flags)) {
            writeNames(out, hierarchyTriggers(module));
          }
          try {
            List<Instrumenter> members = module.typeInstrumentations();
            if (members.equals(singletonList(module))) {
              transformationCount++;
              out.writeByte(SELF_MEMBERSHIP);
              writeAdviceOverrides(out, module, adviceOverrides);

            } else {
              out.writeByte(members.size());
              for (Instrumenter member : members) {
                // we only need the simple name for matching purposes
                String memberName = member.getClass().getSimpleName();
                transformationCount++;
                out.writeByte(memberName.length());
                out.writeBytes(memberName);
                writeAdviceOverrides(out, member, adviceOverrides);
              }
            }
          } catch (Throwable e) {
            log.error("Failed to index instrumentation module {}", moduleName, e);
          }
        }
      } catch (IOException e) {
        throw new UncheckedIOException("Problem generating InstrumenterIndex", e);
      }
    }

    public void writeIndex(Path indexFile) throws IOException {
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(indexFile)))) {
        out.writeInt(instrumentationCount);
        out.writeInt(transformationCount);
        out.writeInt(packedNames.size());
        out.write(packedNames.toByteArray());
      }
    }

    /** Prototype diagnostics: how many hierarchy members have known supertype triggers. */
    static void printHierarchyTriggerStats(List<InstrumenterModule> modules) {
      int hierarchyMembers = 0;
      int withTriggers = 0;
      int hierarchyModules = 0;
      int eligibleModules = 0;
      int eligibleStoreModules = 0;
      Map<String, Integer> unknown = new java.util.TreeMap<>();
      for (InstrumenterModule module : modules) {
        boolean hasHierarchy = false;
        boolean eligible = true;
        try {
          for (Instrumenter member : module.typeInstrumentations()) {
            if (member instanceof Instrumenter.ForTypeHierarchy) {
              hasHierarchy = true;
              hierarchyMembers++;
              Set<String> triggers =
                  HierarchyTriggers.requiredSupertypes(
                      ((Instrumenter.ForTypeHierarchy) member).hierarchyMatcher());
              if (null != triggers && !triggers.isEmpty()) {
                withTriggers++;
              } else {
                eligible = false;
                unknown.merge(
                    String.valueOf(((Instrumenter.ForTypeHierarchy) member).hierarchyMatcher())
                        .replaceAll("\\s+", " ")
                        .substring(
                            0,
                            Math.min(
                                90,
                                String.valueOf(
                                        ((Instrumenter.ForTypeHierarchy) member).hierarchyMatcher())
                                    .length())),
                    1,
                    Integer::sum);
              }
            } else if (!(member instanceof Instrumenter.ForSingleType
                || member instanceof Instrumenter.ForKnownTypes)) {
              eligible = false;
            }
            if (member instanceof Instrumenter.WithStructuralChange
                || member instanceof Instrumenter.ForCallSite
                || member instanceof Instrumenter.ForConfiguredTypes) {
              eligible = false;
            }
          }
        } catch (Throwable e) {
          eligible = false;
        }
        if (module instanceof ExcludeFilterProvider || module instanceof JavaModuleOpenProvider) {
          eligible = false;
        }
        if (hasHierarchy) {
          hierarchyModules++;
          if (eligible) {
            if (module.contextStore().isEmpty()) {
              eligibleModules++;
            } else if (canSetUpContextStoresLazily(module)) {
              eligibleStoreModules++;
            }
          }
        }
      }
      System.out.println(
          "hierarchy members "
              + hierarchyMembers
              + ", with supertype triggers "
              + withTriggers
              + "; modules with hierarchy members "
              + hierarchyModules
              + ", eligible without stores "
              + eligibleModules
              + ", eligible with lazily set-up stores "
              + eligibleStoreModules);
      unknown.entrySet().stream()
          .sorted((a, b) -> b.getValue() - a.getValue())
          .limit(25)
          .forEach(e -> System.out.println("  unknown x" + e.getValue() + ": " + e.getKey()));
    }

    /**
     * Called from 'generateInstrumenterIndex' task in 'dd-java-agent/instrumentation/build.gradle'.
     */
    public static void main(String[] args) throws IOException {
      if (args.length < 1) {
        throw new IllegalArgumentException("Expected: index-dir");
      }

      Path indexDir = Paths.get(args[0]).toAbsolutePath();

      // satisfy some instrumenters that cache matchers in initializers; the recording supplier
      // behaves like the simple checks, records supertype names and marks memoized matchers
      HierarchyMatchers.registerIfAbsent(HierarchyTriggers.recordingSupplier());
      SharedTypePools.registerIfAbsent(SharedTypePools.simpleCache());

      IndexGenerator indexGenerator = new IndexGenerator();
      indexGenerator.buildIndex();
      indexGenerator.writeIndex(indexDir.resolve(INSTRUMENTER_INDEX_NAME));
      if (Boolean.getBoolean("dd.prototype.hierarchy.trigger.stats")) {
        printHierarchyTriggerStats(loadModules(instrumenterClassLoader));
      }
    }
  }
}
