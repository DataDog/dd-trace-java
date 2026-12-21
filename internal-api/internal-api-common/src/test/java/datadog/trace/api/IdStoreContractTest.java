package datadog.trace.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import datadog.trace.api.TagMap.EntryReader;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The {@link IdStore} contract, run against both stores in the normal test JVM: the dense store is
 * behind a flag that is off by default, so the shared {@link TagMap} suites only reach the hash
 * store. Each store is built from a parent of its own kind, as the factories do.
 */
class IdStoreContractTest {

  static Stream<Arguments> stores() {
    return Stream.of(
        arguments(named("HashIdStore", (Function<IdStore, IdStore>) HashIdStore::new)),
        arguments(named("DenseIdStore", (Function<IdStore, IdStore>) DenseIdStore::new)));
  }

  /** Every known tag id, in declaration order. */
  private static List<Long> knownIds() throws IllegalAccessException {
    List<Long> ids = new ArrayList<>();
    for (java.lang.reflect.Field field : KnownTags.class.getFields()) {
      if (field.getType() == long.class) {
        long id = field.getLong(null);
        if (KnownTagCodec.isKnown(id) && !ids.contains(id)) {
          ids.add(id);
        }
      }
    }
    return ids;
  }

  private static Map<String, Object> visible(IdStore store) {
    Map<String, Object> seen = new HashMap<>();
    store.forEach(entry -> assertNull(seen.put(entry.tag(), entry.objectValue()), entry.tag()));
    return seen;
  }

  @ParameterizedTest
  @MethodSource("stores")
  void typedSettersRoundTripThroughTheReader(Function<IdStore, IdStore> newStore) {
    IdStore store = newStore.apply(null);
    store.store(KnownTags.HTTP_ROUTE, (Object) "/users");
    store.store(KnownTags.HTTP_METHOD, (CharSequence) "GET");
    store.store(KnownTags.ERROR, true);
    store.store(KnownTags.HTTP_STATUS_CODE, 200);
    store.store(KnownTags.DB_REDIS_DBINDEX, 5432L);
    store.store(KnownTags.DD_AGENT_PSR, 0.5f);
    store.store(KnownTags.DB_TYPE, (Object) "postgres");
    store.store(KnownTags.COMPONENT, (CharSequence) "jdbc");
    store.store(KnownTags.SPAN_KIND, (Object) "client");
    store.store(KnownTags.DB_POOL_NAME, (Object) "pool");
    store.store(KnownTags.HTTP_URL, (Object) "http://x");
    store.store(KnownTags.DB_INSTANCE, 2.5d);

    assertEquals("/users", store.load(KnownTags.HTTP_ROUTE));
    assertEquals("GET", store.load(KnownTags.HTTP_METHOD));

    EntryReader flag = store.getEntryReader(KnownTags.ERROR);
    assertTrue(flag.booleanValue());
    assertEquals(EntryReader.BOOLEAN, flag.type());
    assertFalse(flag.isNumber());

    EntryReader status = store.getEntryReader(KnownTags.HTTP_STATUS_CODE);
    assertEquals(200, status.intValue());
    assertEquals(200L, status.longValue());
    assertTrue(status.is(EntryReader.INT));
    assertTrue(status.isNumericPrimitive());
    assertFalse(status.isObject());
    assertEquals(KnownTags.HTTP_STATUS_CODE, status.tagId());
    assertEquals("http.status_code", status.tag());

    assertEquals(5432L, store.getEntryReader(KnownTags.DB_REDIS_DBINDEX).longValue());
    assertEquals(0.5f, store.getEntryReader(KnownTags.DD_AGENT_PSR).floatValue());
    assertEquals(2.5d, store.getEntryReader(KnownTags.DB_INSTANCE).doubleValue());

    EntryReader route = store.getEntryReader(KnownTags.HTTP_ROUTE);
    assertEquals("/users", route.stringValue());
    assertTrue(route.isObject());
    assertEquals("/users", route.entry().objectValue());
    assertEquals("http.route", route.mapEntry().getKey());

    assertEquals(12, store.size());
    store.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void putReplacesAndGetAndPutReturnsThePriorValue(Function<IdStore, IdStore> newStore) {
    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/inherited");
    IdStore store = newStore.apply(parent);

    store.put(TagMap.Entry.newAnyEntry(KnownTags.HTTP_METHOD, "GET"));
    assertEquals("GET", store.load(KnownTags.HTTP_METHOD));
    store.put(TagMap.Entry.newAnyEntry(KnownTags.HTTP_METHOD, "POST"));
    assertEquals("POST", store.load(KnownTags.HTTP_METHOD));

    // getAndPut reports the prior visible value, inherited included
    EntryReader inherited =
        store.getAndPut(TagMap.Entry.newAnyEntry(KnownTags.HTTP_ROUTE, "/local"));
    assertEquals("/inherited", inherited.objectValue());
    assertEquals("/local", store.load(KnownTags.HTTP_ROUTE));
    assertEquals(
        "/local",
        store.getAndPut(TagMap.Entry.newAnyEntry(KnownTags.HTTP_ROUTE, "/again")).objectValue());
    assertNull(store.getAndPut(TagMap.Entry.newAnyEntry(KnownTags.COMPONENT, "okhttp")));
    store.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void removingAnInheritedTagHidesItUntilItIsSetAgain(Function<IdStore, IdStore> newStore) {
    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/inherited");
    parent.store(KnownTags.COMPONENT, "okhttp");
    IdStore store = newStore.apply(parent);
    store.store(KnownTags.HTTP_METHOD, "GET");
    assertTrue(store.hasParent());
    assertEquals(3, store.size());

    assertEquals("/inherited", store.getAndRemove(KnownTags.HTTP_ROUTE).objectValue());
    assertNull(store.load(KnownTags.HTTP_ROUTE));
    assertNull(store.getAndRemove(KnownTags.HTTP_ROUTE), "already hidden");
    assertEquals(2, store.size());
    assertEquals("/inherited", parent.load(KnownTags.HTTP_ROUTE), "parent untouched");

    // a local value that also hides an inherited one is removed with its tombstone in place
    store.store(KnownTags.COMPONENT, "local");
    assertEquals("local", store.getAndRemove(KnownTags.COMPONENT).objectValue());
    assertNull(store.load(KnownTags.COMPONENT));

    assertEquals("GET", store.getAndRemove(KnownTags.HTTP_METHOD).objectValue());
    assertNull(store.getAndRemove(KnownTags.HTTP_METHOD), "absent");
    assertTrue(store.isEmpty());
    assertTrue(store.isDefinitelyEmpty() || store.estimateSize() >= 0);

    // setting a hidden tag again revives it
    store.store(KnownTags.HTTP_ROUTE, "/revived");
    assertEquals("/revived", store.load(KnownTags.HTTP_ROUTE));
    assertEquals(1, store.size());
    assertFalse(store.isEmpty());
    store.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void sizeAndEmptinessCountWhatIsVisible(Function<IdStore, IdStore> newStore) {
    IdStore empty = newStore.apply(null);
    assertTrue(empty.isEmpty());
    assertTrue(empty.isDefinitelyEmpty());
    assertEquals(0, empty.estimateSize());
    assertFalse(empty.hasParent());

    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/a");
    parent.store(KnownTags.HTTP_METHOD, "GET");
    IdStore child = newStore.apply(parent);
    assertFalse(child.isEmpty(), "inherits visible tags");
    assertFalse(child.isDefinitelyEmpty());

    child.store(KnownTags.HTTP_METHOD, "POST"); // shadows
    child.store(KnownTags.COMPONENT, "okhttp");
    assertEquals(3, child.size());
    assertTrue(child.estimateSize() >= 3);

    child.remove(KnownTags.HTTP_ROUTE);
    child.remove(KnownTags.HTTP_METHOD);
    child.remove(KnownTags.COMPONENT);
    assertTrue(child.isEmpty(), "every inherited tag hidden");
    assertEquals(0, child.size());
  }

  @ParameterizedTest
  @MethodSource("stores")
  void everyIterationSeesEachVisibleTagOnce(Function<IdStore, IdStore> newStore) {
    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/a");
    parent.store(KnownTags.HTTP_METHOD, "GET");
    parent.store(KnownTags.COMPONENT, "okhttp");
    IdStore store = newStore.apply(parent);
    store.store(KnownTags.HTTP_METHOD, "POST"); // shadows the parent's
    store.store(KnownTags.SPAN_KIND, "client");
    store.remove(KnownTags.COMPONENT); // hides the parent's

    Map<String, Object> expected = new HashMap<>();
    expected.put("http.route", "/a");
    expected.put("http.method", "POST");
    expected.put("span.kind", "client");
    assertEquals(expected, visible(store));

    Map<String, Object> viaContext = new HashMap<>();
    store.forEach(viaContext, (map, entry) -> map.put(entry.tag(), entry.objectValue()));
    assertEquals(expected, viaContext);

    Map<String, Object> viaTwoContexts = new HashMap<>();
    store.forEach(
        viaTwoContexts, "-", (map, suffix, entry) -> map.put(entry.tag(), entry.objectValue()));
    assertEquals(expected, viaTwoContexts);

    Map<String, Object> viaCursor = new HashMap<>();
    IdStore.Cursor cursor = store.cursor();
    for (EntryReader entry = cursor.next(); entry != null; entry = cursor.next()) {
      assertNull(viaCursor.put(entry.tag(), entry.objectValue()), entry.tag());
    }
    assertEquals(expected, viaCursor);
  }

  @ParameterizedTest
  @MethodSource("stores")
  void aCopyIsIndependent(Function<IdStore, IdStore> newStore) {
    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/a");
    IdStore store = newStore.apply(parent);
    store.store(KnownTags.HTTP_METHOD, "GET");
    store.remove(KnownTags.HTTP_ROUTE);

    IdStore copy = store.copy();
    copy.store(KnownTags.HTTP_METHOD, "POST");
    copy.store(KnownTags.HTTP_ROUTE, "/copy");

    assertEquals("GET", store.load(KnownTags.HTTP_METHOD));
    assertNull(store.load(KnownTags.HTTP_ROUTE), "the original keeps its tombstone");
    assertEquals("POST", copy.load(KnownTags.HTTP_METHOD));
    assertEquals("/copy", copy.load(KnownTags.HTTP_ROUTE));
    copy.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void putAllLocalMergesAnotherStoresTags(Function<IdStore, IdStore> newStore) {
    IdStore source = newStore.apply(null);
    source.store(KnownTags.HTTP_ROUTE, "/a");
    source.store(KnownTags.HTTP_METHOD, "GET");

    IdStore empty = newStore.apply(null);
    empty.putAllLocal(source); // nothing here yet
    assertEquals(visible(source), visible(empty));

    IdStore merged = newStore.apply(null);
    merged.store(KnownTags.HTTP_METHOD, "POST");
    merged.store(KnownTags.COMPONENT, "okhttp");
    merged.putAllLocal(source);
    assertEquals("GET", merged.load(KnownTags.HTTP_METHOD), "the source wins");
    assertEquals("okhttp", merged.load(KnownTags.COMPONENT));
    assertEquals(3, merged.size());

    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/inherited");
    IdStore tombstoned = newStore.apply(parent);
    tombstoned.remove(KnownTags.HTTP_ROUTE);
    tombstoned.putAllLocal(source); // replaces the tombstone
    assertEquals("/a", tombstoned.load(KnownTags.HTTP_ROUTE));
    assertEquals(2, tombstoned.size());

    newStore.apply(null).putAllLocal(newStore.apply(null)); // an empty source is a no-op
    merged.checkIntegrity();
    tombstoned.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void fillsCopyTheLocalTags(Function<IdStore, IdStore> newStore) {
    IdStore store = newStore.apply(null);
    store.store(KnownTags.HTTP_ROUTE, "/a");
    store.store(KnownTags.HTTP_STATUS_CODE, 200);

    Map<String, Object> map = new HashMap<>();
    store.fillMapLocal(map);
    assertEquals("/a", map.get("http.route"));
    assertEquals(200, map.get("http.status_code"));

    Map<String, String> strings = new HashMap<>();
    store.fillStringMapLocal(strings);
    assertEquals("200", strings.get("http.status_code"));
  }

  @ParameterizedTest
  @MethodSource("stores")
  void growsPastItsFirstCapacity(Function<IdStore, IdStore> newStore) throws Exception {
    IdStore store = newStore.apply(null);
    List<Long> ids = knownIds();
    int n = Math.min(40, ids.size());
    for (int i = 0; i < n; ++i) {
      store.store(ids.get(i), "v" + i);
    }
    for (int i = 0; i < n; ++i) {
      assertEquals("v" + i, store.load(ids.get(i)));
    }
    assertEquals(n, store.size());
    assertTrue(store.computeSize() > 0);
    assertNotNull(store.toInternalString());
    store.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void putAllLocalMergesOverlappingStoresWithCollidingTags(Function<IdStore, IdStore> newStore)
      throws Exception {
    // enough tags that buckets hold groups of colliding entries on both sides of the merge
    List<Long> ids = knownIds();
    IdStore target = newStore.apply(null);
    IdStore source = newStore.apply(null);
    for (int i = 0; i < 30; ++i) {
      target.store(ids.get(i), "target" + i);
    }
    for (int i = 20; i < 50; ++i) {
      source.store(ids.get(i), "source" + i);
    }
    target.putAllLocal(source);
    assertEquals(50, target.size());
    for (int i = 0; i < 50; ++i) {
      assertEquals(i < 20 ? "target" + i : "source" + i, target.load(ids.get(i)));
    }
    target.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void getAndPutRevivesARemovedInheritedTag(Function<IdStore, IdStore> newStore) {
    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/inherited");
    IdStore store = newStore.apply(parent);
    store.remove(KnownTags.HTTP_ROUTE);

    // hidden, so there is no visible prior value
    assertNull(store.getAndPut(TagMap.Entry.newAnyEntry(KnownTags.HTTP_ROUTE, "/revived")));
    assertEquals("/revived", store.load(KnownTags.HTTP_ROUTE));
    assertEquals(1, store.size());
    store.checkIntegrity();
  }

  @ParameterizedTest
  @MethodSource("stores")
  void readsGoThroughEveryAncestor(Function<IdStore, IdStore> newStore) {
    IdStore grandparent = newStore.apply(null);
    grandparent.store(KnownTags.HTTP_ROUTE, "/grandparent");
    grandparent.store(KnownTags.COMPONENT, "okhttp");
    IdStore parent = newStore.apply(grandparent);
    parent.store(KnownTags.HTTP_METHOD, "GET");
    parent.remove(KnownTags.COMPONENT);
    IdStore store = newStore.apply(parent);

    assertEquals("/grandparent", store.load(KnownTags.HTTP_ROUTE));
    assertEquals("GET", store.load(KnownTags.HTTP_METHOD));
    assertNull(store.load(KnownTags.COMPONENT), "hidden by the parent");
    assertEquals(2, store.size());
    Map<String, Object> expected = new HashMap<>();
    expected.put("http.route", "/grandparent");
    expected.put("http.method", "GET");
    assertEquals(expected, visible(store));
  }

  @ParameterizedTest
  @MethodSource("stores")
  void getStringFormatsTheVisibleValue(Function<IdStore, IdStore> newStore) {
    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/inherited");
    parent.store(KnownTags.COMPONENT, "hidden");
    IdStore store = newStore.apply(parent);
    store.store(KnownTags.DB_REDIS_DBINDEX, 5432);
    store.store(KnownTags.DB_INSTANCE, 1.5d);
    store.remove(KnownTags.COMPONENT);

    assertEquals("5432", store.loadString(KnownTags.DB_REDIS_DBINDEX));
    assertEquals("1.5", store.loadString(KnownTags.DB_INSTANCE));
    assertEquals("/inherited", store.loadString(KnownTags.HTTP_ROUTE));
    assertNull(store.loadString(KnownTags.COMPONENT), "hidden by the removal");
    assertNull(store.loadString(KnownTags.HTTP_METHOD));
    assertThrows(
        IllegalArgumentException.class, () -> store.loadString(KnownTagCodec.makeTagId(9999)));
  }

  @ParameterizedTest
  @MethodSource("stores")
  void aViewReadsValuesFromEitherStore(Function<IdStore, IdStore> newStore) {
    IdStore store = newStore.apply(null);
    store.store(KnownTags.HTTP_ROUTE, "/a");
    store.store(KnownTags.DB_REDIS_DBINDEX, 5432);
    HashStore names = HashStore.create(null);
    names.store("my.tag", 7);

    TagMap view = TagMap.viewOf(store, names, false);
    assertEquals("/a", view.getObject(KnownTags.HTTP_ROUTE_NAME));
    assertEquals(5432, view.getObject("db.redis.dbIndex"));
    assertEquals("5432", view.getString("db.redis.dbIndex"));
    assertEquals(7, view.getObject("my.tag"));
    assertEquals("7", view.getString("my.tag"));
    assertNull(view.getObject(KnownTags.HTTP_METHOD_NAME));
    assertNull(view.getString("other.tag"));
    assertNull(TagMap.viewOf(store, null, false).getString("my.tag"), "no custom store");
  }

  @ParameterizedTest
  @MethodSource("stores")
  void aViewReadsPrimitivesThroughAReader(Function<IdStore, IdStore> newStore) {
    IdStore store = newStore.apply(null);
    store.store(KnownTags.DB_REDIS_DBINDEX, 5432);
    store.store(KnownTags.DB_INSTANCE, 1.5d);
    store.store(KnownTags.DD_MEASURED, true);
    HashStore names = HashStore.create(null);
    names.store("my.count", 7L);

    TagMap view = TagMap.viewOf(store, names, false);
    assertEquals(5432, view.getInt("db.redis.dbIndex"));
    assertEquals(5432L, view.getLong("db.redis.dbIndex"));
    assertEquals(1.5d, view.getDouble("db.instance"));
    assertEquals(1.5f, view.getFloat("db.instance"));
    assertTrue(view.getBoolean(KnownTags.DD_MEASURED_NAME));
    assertEquals(7L, view.getLong("my.count"));
    assertEquals(-1, view.getIntOrDefault(KnownTags.HTTP_METHOD_NAME, -1));
    assertEquals(-1L, view.getLongOrDefault("other.tag", -1L));
    assertTrue(view.containsKey("db.redis.dbIndex"));
    assertTrue(view.containsKey("my.count"));
    assertFalse(view.containsKey("other.tag"));

    EntryReader port = view.getEntryReader(KnownTags.DB_REDIS_DBINDEX);
    assertEquals(5432, port.intValue());
    assertEquals(KnownTags.DB_REDIS_DBINDEX, port.tagId());
    assertEquals(7L, view.getEntryReader("my.count").longValue());
    assertNull(view.getEntryReader(KnownTags.HTTP_METHOD));
    assertNull(TagMap.viewOf(store, null, false).getEntryReader("my.count"), "no custom store");
  }

  @ParameterizedTest
  @MethodSource("stores")
  void aStreamYieldsEntriesThatStayValidOnceCollected(Function<IdStore, IdStore> newStore) {
    IdStore store = newStore.apply(null);
    store.store(KnownTags.HTTP_ROUTE, "/a");
    store.store(KnownTags.HTTP_METHOD, "GET");
    store.store(KnownTags.DB_REDIS_DBINDEX, 5432);
    HashStore names = HashStore.create(null);
    names.store("my.tag", "custom");
    TagMap view = TagMap.viewOf(store, names, false);

    // collected, then read: each element must still describe its own tag
    List<EntryReader> collected = view.stream().collect(Collectors.toList());
    Map<String, Object> byName = new HashMap<>();
    for (EntryReader entryReader : collected) {
      assertNull(byName.put(entryReader.tag(), entryReader.objectValue()), entryReader.tag());
    }
    Map<String, Object> expected = new HashMap<>();
    expected.put("http.route", "/a");
    expected.put("http.method", "GET");
    expected.put("db.redis.dbIndex", 5432);
    expected.put("my.tag", "custom");
    assertEquals(expected, byName);
  }

  @ParameterizedTest
  @MethodSource("stores")
  void aNullValueThroughTheMapApiRemovesTheTag(Function<IdStore, IdStore> newStore) {
    TagMap view = TagMap.viewOf(newStore.apply(null), HashStore.create(null), false);
    view.put("http.route", "/a");
    view.put("my.tag", "custom");
    view.set("http.method", "GET");
    view.set("db.redis.dbIndex", 5432);

    assertEquals("/a", view.put("http.route", null), "returns the prior value");
    assertEquals("custom", view.put("my.tag", null));
    view.set("http.method", (Object) null);
    assertEquals(5432, view.getAndSet("db.redis.dbIndex", (Object) null).objectValue());
    Map<String, Object> withNull = new HashMap<>();
    withNull.put("http.route", null);
    view.putAll(withNull); // already absent: still absent

    for (String tag : new String[] {"http.route", "my.tag", "http.method", "db.redis.dbIndex"}) {
      assertFalse(view.containsKey(tag), tag);
      assertNull(view.get(tag), tag);
    }
    assertEquals(0, view.size());
    assertTrue(view.isEmpty());
  }

  @ParameterizedTest
  @MethodSource("stores")
  void aReaderWithNoEntryIsANoOp(Function<IdStore, IdStore> newStore) {
    IdStore store = newStore.apply(null);
    store.store(KnownTags.HTTP_ROUTE, "/a");
    NoEntryReader empty = new NoEntryReader("http.route", KnownTags.HTTP_ROUTE);

    store.put(empty);
    assertNull(store.getAndPut(empty));
    assertEquals("/a", store.load(KnownTags.HTTP_ROUTE), "left as it was");
    assertEquals(1, store.size());
  }

  @ParameterizedTest
  @MethodSource("stores")
  void getEntryReturnsAnEntryTheCallerMayKeep(Function<IdStore, IdStore> newStore) {
    IdStore parent = newStore.apply(null);
    parent.store(KnownTags.HTTP_ROUTE, "/inherited");
    IdStore store = newStore.apply(parent);
    store.store(KnownTags.HTTP_METHOD, "GET");

    TagMap.Entry method = store.getEntry(KnownTags.HTTP_METHOD);
    TagMap.Entry route = store.getEntry(KnownTags.HTTP_ROUTE);
    EntryReader methodReader = store.getEntryReader(KnownTags.HTTP_METHOD);
    EntryReader routeReader = store.getEntryReader(KnownTags.HTTP_ROUTE);

    // kept side by side, each still holds its own tag
    assertEquals("GET", method.objectValue());
    assertEquals(KnownTags.HTTP_METHOD, method.tagId());
    assertEquals("/inherited", route.objectValue());
    assertEquals("GET", methodReader.objectValue());
    assertEquals("/inherited", routeReader.objectValue());
    assertNull(store.getEntry(KnownTags.COMPONENT));
    assertThrows(
        IllegalArgumentException.class, () -> store.getEntry(KnownTagCodec.makeTagId(9999)));
  }

  @ParameterizedTest
  @MethodSource("stores")
  void anUnknownIdIsRejected(Function<IdStore, IdStore> newStore) {
    IdStore store = newStore.apply(null);
    long unknown = KnownTagCodec.makeTagId(9999);
    assertThrows(IllegalArgumentException.class, () -> store.load(unknown));
    assertThrows(IllegalArgumentException.class, () -> store.remove(unknown));
  }

  /** An EntryReader with no entry and no value, as a caller outside the tracer may pass. */
  static final class NoEntryReader implements TagMap.EntryReader {
    private final String tag;
    private final long tagId;

    NoEntryReader(String tag, long tagId) {
      this.tag = tag;
      this.tagId = tagId;
    }

    @Override
    public String tag() {
      return tag;
    }

    @Override
    public long tagId() {
      return tagId;
    }

    @Override
    public byte type() {
      return TagMap.EntryReader.OBJECT;
    }

    @Override
    public boolean is(byte type) {
      return false;
    }

    @Override
    public boolean isNumericPrimitive() {
      return false;
    }

    @Override
    public boolean isNumber() {
      return false;
    }

    @Override
    public boolean isObject() {
      return true;
    }

    @Override
    public Object objectValue() {
      return null;
    }

    @Override
    public String stringValue() {
      return null;
    }

    @Override
    public boolean booleanValue() {
      return false;
    }

    @Override
    public int intValue() {
      return 0;
    }

    @Override
    public long longValue() {
      return 0;
    }

    @Override
    public float floatValue() {
      return 0;
    }

    @Override
    public double doubleValue() {
      return 0;
    }

    @Override
    public java.util.Map.Entry<String, Object> mapEntry() {
      return null;
    }

    @Override
    public TagMap.Entry entry() {
      return null;
    }
  }

  /**
   * The cursor walks single-entry buckets, bucket groups and chains of groups, reads through to the
   * parent, and skips inherited tags removed or shadowed locally: it sees what forEach sees.
   */
  @ParameterizedTest
  @MethodSource("stores")
  void cursorSeesWhatForEachSees(Function<IdStore, IdStore> newStore)
      throws IllegalAccessException {
    List<Long> ids = knownIds();
    // Keyed by name below, so leave out concepts: two of them share a name (peer.port).
    ids.removeIf(KnownTagCodec::isConcept);
    IdStore parent = newStore.apply(null);
    for (int i = 0; i < ids.size(); i += 3) {
      parent.store(ids.get(i), "parent-" + i);
    }
    IdStore store = newStore.apply(parent);
    for (int i = 0; i < ids.size(); i += 2) {
      store.store(ids.get(i), "local-" + i);
    }
    store.remove(ids.get(3)); // inherited, not shadowed: removal hides it

    Map<String, Object> viaCursor = new HashMap<>();
    IdStore.Cursor cursor = store.cursor();
    for (EntryReader entry = cursor.next(); entry != null; entry = cursor.next()) {
      assertNull(viaCursor.put(entry.tag(), entry.objectValue()), entry.tag());
    }

    assertEquals(visible(store), viaCursor);
    assertNull(viaCursor.get(KnownTagCodec.nameOf(ids.get(3))));
  }

  /** Each store, against each value an Entry classifies or coerces differently. */
  static Stream<Arguments> storesAndValues() {
    return stores()
        .flatMap(store ->
            TagValueConversionsTest.values()
                .map(value -> arguments(store.get()[0], named(describe(value), value))));
  }

  private static String describe(Object value) {
    return value.getClass().getSimpleName() + " " + value;
  }

  /**
   * A store's reader reports what an Entry of the stored value does, so the dense flag cannot
   * change what a tag read returns.
   */
  @ParameterizedTest
  @MethodSource("storesAndValues")
  void readerAgreesWithEntry(Function<IdStore, IdStore> newStore, Object value) {
    long tagId = KnownTags.HTTP_METHOD;
    IdStore store = newStore.apply(null);
    store.store(tagId, value);

    TagMap.Entry expected = TagMap.Entry.newAnyEntry(tagId, value);
    EntryReader reader = store.getEntryReader(tagId);
    assertNotNull(reader);
    assertReadsLike(expected, reader);
    assertReadsLike(expected, reader.entry());
  }

  private static void assertReadsLike(TagMap.Entry expected, EntryReader actual) {
    String what = describe(expected.objectValue());
    assertEquals(expected.type(), actual.type(), what);
    for (byte type :
        new byte[] {
          EntryReader.OBJECT,
          EntryReader.BOOLEAN,
          EntryReader.INT,
          EntryReader.LONG,
          EntryReader.FLOAT,
          EntryReader.DOUBLE
        }) {
      assertEquals(expected.is(type), actual.is(type), what + " is " + type);
    }
    assertEquals(expected.isObject(), actual.isObject(), what);
    assertEquals(expected.isNumber(), actual.isNumber(), what);
    assertEquals(expected.isNumericPrimitive(), actual.isNumericPrimitive(), what);
    assertEquals(expected.booleanValue(), actual.booleanValue(), what);
    assertEquals(expected.intValue(), actual.intValue(), what);
    assertEquals(expected.longValue(), actual.longValue(), what);
    assertEquals(expected.floatValue(), actual.floatValue(), what);
    assertEquals(expected.doubleValue(), actual.doubleValue(), what);
    assertEquals(expected.stringValue(), actual.stringValue(), what);
    assertEquals(expected.objectValue(), actual.objectValue(), what);
  }

  /**
   * A value a write replaces or removes isn't kept reachable by the store once the caller drops it,
   * whichever write did it. A store that answered with a reused reader kept the last prior value,
   * e.g. a large removed error.stack, attached to a long-lived span.
   */
  @ParameterizedTest
  @MethodSource("stores")
  void aStoreDoesNotRetainAValueItNoLongerHolds(Function<IdStore, IdStore> newStore)
      throws InterruptedException {
    IdStore store = newStore.apply(null);
    assertCollectedAfter(
        store,
        value -> store.store(KnownTags.ERROR_STACK, value),
        () -> store.remove(KnownTags.ERROR_STACK));
    assertCollectedAfter(
        store,
        value -> store.store(KnownTags.ERROR_STACK, value),
        () -> store.getAndRemove(KnownTags.ERROR_STACK));
    assertCollectedAfter(
        store,
        value -> store.store(KnownTags.ERROR_STACK, value),
        () -> store.put(TagMap.Entry.newAnyEntry(KnownTags.ERROR_STACK, "replacement")));
    assertCollectedAfter(
        store,
        value -> store.store(KnownTags.ERROR_STACK, value),
        () -> store.getAndPut(TagMap.Entry.newAnyEntry(KnownTags.ERROR_STACK, "replacement")));
    assertNotNull(store); // the store stays reachable throughout
  }

  private static void assertCollectedAfter(
      IdStore store, java.util.function.Consumer<Object> set, Runnable drop)
      throws InterruptedException {
    WeakReference<Object> ref = storeLargeValue(set);
    drop.run();
    for (int i = 0; i < 20 && ref.get() != null; i++) {
      System.gc();
      Thread.sleep(10);
    }
    assertNull(ref.get(), "the store still references a value it no longer holds");
    store.remove(KnownTags.ERROR_STACK); // reset for the next case
  }

  /** Stores a fresh large value and returns only a weak reference to it. */
  private static WeakReference<Object> storeLargeValue(java.util.function.Consumer<Object> set) {
    Object value = new StringBuilder(new String(new char[64 * 1024])).toString();
    set.accept(value);
    return new WeakReference<>(value);
  }
}
