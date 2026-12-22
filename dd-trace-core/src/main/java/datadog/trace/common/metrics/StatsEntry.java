package datadog.trace.common.metrics;

import datadog.trace.api.TagLookup;
import datadog.trace.core.CoreSpan;
import datadog.trace.core.TagResult;
import java.util.ArrayList;
import java.util.List;
import javax.annotation.Nullable;

/**
 * A counted span, as the finishing thread posts it to the aggregator: the tags stats reads,
 * captured in one {@link TagResult} read, and the span fields the aggregate key uses. Its derived
 * tags ({@code peer.service}, {@code http.endpoint}) are computed on the aggregator thread, so the
 * span can be collected young. The aggregator expands it into its reused {@link SpanSnapshot}.
 */
final class StatsEntry extends TagResult implements InboxItem {
  final Layout layout;
  final CharSequence resourceName;
  final CharSequence operationName;
  final CharSequence spanType;
  final String spanKind;
  final short httpStatusCode;
  final boolean synthetic;
  final boolean traceRoot;
  final long tagAndDuration;

  StatsEntry(
      CoreSpan<?> span, Layout layout, String spanKind, boolean synthetic, long tagAndDuration) {
    super(span, layout.lookup);
    this.layout = layout;
    this.resourceName = span.getResourceName();
    this.operationName = span.getOperationName();
    this.spanType = span.getType();
    this.spanKind = spanKind;
    this.httpStatusCode = span.getHttpStatusCode();
    this.synthetic = synthetic;
    this.traceRoot = span.getParentId() == 0;
    this.tagAndDuration = tagAndDuration;
  }

  /**
   * Where each tag stats reads sits in one lookup: the HTTP tags, the gRPC status codes, a peer
   * schema's tags and the additional tags. One per peer schema.
   */
  static final class Layout {
    final TagLookup lookup;
    @Nullable final PeerTagSchema schema;
    final int method;
    final int endpoint;
    final int route;
    final int grpcOffset;
    final int grpcCount;
    final int peerOffset;
    final int additionalOffset;
    final int additionalCount;

    Layout(
        boolean endpoints,
        String[] grpcKeys,
        @Nullable PeerTagSchema schema,
        AdditionalTagsSchema additional,
        String method,
        String endpoint,
        String route) {
      List<String> names = new ArrayList<>();
      if (endpoints) {
        this.method = add(names, method);
        this.endpoint = add(names, endpoint);
        this.route = add(names, route);
      } else {
        this.method = this.endpoint = this.route = -1;
      }
      this.grpcOffset = names.size();
      for (String key : grpcKeys) {
        names.add(key);
      }
      this.grpcCount = grpcKeys.length;
      this.schema = schema;
      this.peerOffset = names.size();
      if (schema != null) {
        for (String name : schema.names) {
          names.add(name);
        }
      }
      this.additionalOffset = names.size();
      for (String name : additional.names) {
        names.add(name);
      }
      this.additionalCount = additional.names.length;
      this.lookup = TagLookup.of(names.toArray(new String[0]));
    }

    private static int add(List<String> names, String name) {
      names.add(name);
      return names.size() - 1;
    }
  }
}
