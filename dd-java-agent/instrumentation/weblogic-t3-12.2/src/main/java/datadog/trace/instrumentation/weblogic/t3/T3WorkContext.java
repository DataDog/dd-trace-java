package datadog.trace.instrumentation.weblogic.t3;

import static datadog.context.Context.current;
import static datadog.context.Context.root;
import static datadog.context.propagation.Propagators.defaultPropagator;
import static datadog.trace.api.TracePropagationBehaviorExtract.CONTINUE;
import static datadog.trace.bootstrap.instrumentation.api.AgentSpan.fromContext;
import static weblogic.workarea.PrimitiveContextFactory.create;
import static weblogic.workarea.PropagationMode.LOCAL;
import static weblogic.workarea.PropagationMode.ONEWAY;
import static weblogic.workarea.PropagationMode.RMI;
import static weblogic.workarea.WorkContextHelper.getWorkContextHelper;

import datadog.context.Context;
import datadog.context.ContextScope;
import datadog.trace.api.Config;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import java.util.LinkedHashMap;
import java.util.Map;
import weblogic.workarea.StringWorkContext;
import weblogic.workarea.WorkContext;
import weblogic.workarea.WorkContextMap;

public final class T3WorkContext {
  public static final String KEY = "datadog.trace.t3.v1";

  /**
   * The entry received over T3, kept in this JVM's WorkArea only, so that a call made with no local
   * span can forward it. It lives in the WorkArea rather than the Context because extraction (in
   * generated skeletons) and injection run in helper copies loaded by different class loaders.
   */
  static final String RECEIVED_KEY = "datadog.trace.t3.received.v1";

  private T3WorkContext() {}

  public static AutoCloseable inject() throws Exception {
    Context context = current();
    if (context == root()) {
      return null;
    }
    Map<String, String> fields = new LinkedHashMap<>();
    defaultPropagator().inject(context, fields, Map::put);
    WorkContextMap map = getWorkContextHelper().getWorkContextMap();
    if (shouldForwardReceived(context)) {
      WorkContext received = map.get(RECEIVED_KEY);
      if (received instanceof StringWorkContext) {
        // Forward the received trace fields, keeping any baggage injected here.
        Map<String, String> forwarded =
            new LinkedHashMap<>(
                T3PropagationFields.decode((String) ((StringWorkContext) received).get()));
        forwarded.putAll(fields);
        fields = forwarded;
      }
    }
    String encoded = T3PropagationFields.encode(fields);
    if (encoded == null) {
      return null;
    }
    int previousMode = map.getPropagationMode(KEY);
    WorkContext previous = map.put(KEY, create(encoded), RMI | ONEWAY);
    return () -> restore(map, KEY, previous, previousMode);
  }

  public static ContextScope extract() throws Exception {
    WorkContextMap map = getWorkContextHelper().getWorkContextMap();
    WorkContext item = map.get(KEY);
    if (!(item instanceof StringWorkContext)) {
      return null;
    }
    // A nested call injects its current parent; inject forwards the received entry only when
    // there is no local span.
    map.remove(KEY);
    Map<String, String> fields =
        T3PropagationFields.decode((String) ((StringWorkContext) item).get());
    if (fields.isEmpty()) {
      return null;
    }
    Context root = root();
    Context context = defaultPropagator().extract(root, fields, Map::forEach);
    if (context == root) {
      return null;
    }
    int previousMode = map.getPropagationMode(RECEIVED_KEY);
    WorkContext previous = map.put(RECEIVED_KEY, item, LOCAL);
    return new ReceivedScope(context.attach(), map, previous, previousMode);
  }

  /**
   * Whether to forward the received entry: the active span is only the extracted remote context (so
   * the tracer injects nothing), APM tracing is enabled, and the received trace is configured to be
   * continued rather than restarted or ignored.
   */
  private static boolean shouldForwardReceived(Context context) {
    AgentSpan span = fromContext(context);
    if (span != null && !span.spanContext().isRemote()) {
      return false;
    }
    Config config = Config.get();
    return config.isApmTracingEnabled() && config.getTracePropagationBehaviorExtract() == CONTINUE;
  }

  /** Puts back the WorkArea entry that was replaced under {@code key}, or removes the key. */
  static void restore(WorkContextMap map, String key, WorkContext previous, int previousMode)
      throws Exception {
    if (previous == null) {
      map.remove(key);
    } else {
      map.put(key, previous, previousMode);
    }
  }

  /** Closes the extracted scope and restores the WorkArea entry that held the received fields. */
  static final class ReceivedScope implements ContextScope {
    private final ContextScope scope;
    private final WorkContextMap map;
    private final WorkContext previous;
    private final int previousMode;

    ReceivedScope(ContextScope scope, WorkContextMap map, WorkContext previous, int previousMode) {
      this.scope = scope;
      this.map = map;
      this.previous = previous;
      this.previousMode = previousMode;
    }

    @Override
    public Context context() {
      return scope.context();
    }

    @Override
    public void close() {
      try {
        scope.close();
      } finally {
        try {
          restore(map, RECEIVED_KEY, previous, previousMode);
        } catch (Exception ignored) {
          // the WorkArea entry is best effort; never fail the request because of it
        }
      }
    }
  }
}
