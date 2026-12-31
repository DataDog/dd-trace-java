package datadog.trace.instrumentation.elasticsearch5_3;

import static datadog.trace.api.KnownTags.ELASTICSEARCH_ID;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_NODE_CLUSTER_NAME;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_NODE_FAILURES;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_REQUEST_INDICES;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_REQUEST_SEARCH_TYPES;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_REQUEST_WRITE_ROUTING;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_REQUEST_WRITE_TYPE;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_REQUEST_WRITE_VERSION;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_RESPONSE_STATUS;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_BROADCAST_FAILED;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_BROADCAST_SUCCESSFUL;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_BROADCAST_TOTAL;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_BULK_ID;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_BULK_INDEX;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_REPLICATION_FAILED;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_REPLICATION_SUCCESSFUL;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_SHARD_REPLICATION_TOTAL;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_TYPE;
import static datadog.trace.api.KnownTags.ELASTICSEARCH_VERSION;
import static datadog.trace.api.KnownTags.PEER_HOSTNAME;
import static datadog.trace.api.KnownTags.PEER_IPV4;
import static datadog.trace.instrumentation.elasticsearch.ElasticsearchTransportClientDecorator.DECORATE;
import datadog.trace.bootstrap.instrumentation.api.AgentSpan;
import org.elasticsearch.action.ActionListener;
import org.elasticsearch.action.ActionRequest;
import org.elasticsearch.action.ActionResponse;
import org.elasticsearch.action.DocWriteRequest;
import org.elasticsearch.action.IndicesRequest;
import org.elasticsearch.action.bulk.BulkShardResponse;
import org.elasticsearch.action.get.GetResponse;
import org.elasticsearch.action.index.IndexResponse;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.support.broadcast.BroadcastResponse;
import org.elasticsearch.action.support.nodes.BaseNodesResponse;
import org.elasticsearch.action.support.replication.ReplicationResponse;

public class TransportActionListener<T extends ActionResponse> implements ActionListener<T> {
  private final ActionListener<T> listener;
  private final AgentSpan span;

  public TransportActionListener(
      final ActionRequest actionRequest,
      final ActionListener<T> listener,
      final AgentSpan span
  ) {
    this.listener = listener;
    this.span = span;
    onRequest(actionRequest);
  }

  private void onRequest(final ActionRequest request) {
    if (request instanceof IndicesRequest) {
      final IndicesRequest req = (IndicesRequest) request;
      if (req.indices() != null) {
        span.setTag(ELASTICSEARCH_REQUEST_INDICES, String.join(",", req.indices()));
      }
    }
    if (request instanceof SearchRequest) {
      final SearchRequest req = (SearchRequest) request;
      span.setTag(ELASTICSEARCH_REQUEST_SEARCH_TYPES, String.join(",", req.types()));
    }
    if (request instanceof DocWriteRequest) {
      final DocWriteRequest req = (DocWriteRequest) request;
      span.setTag(ELASTICSEARCH_REQUEST_WRITE_TYPE, req.type());
      span.setTag(ELASTICSEARCH_REQUEST_WRITE_ROUTING, req.routing());
      span.setTag(ELASTICSEARCH_REQUEST_WRITE_VERSION, req.version());
    }
  }

  @Override
  public void onResponse(final T response) {
    if (response.remoteAddress() != null) {
      span.setTag(PEER_HOSTNAME, response.remoteAddress().getHost());
      span.setTag(PEER_IPV4, response.remoteAddress().getAddress());
      DECORATE.setPeerPort(span, response.remoteAddress().getPort());
    }

    if (response instanceof GetResponse) {
      final GetResponse resp = (GetResponse) response;
      span.setTag(ELASTICSEARCH_TYPE, resp.getType());
      span.setTag(ELASTICSEARCH_ID, resp.getId());
      span.setTag(ELASTICSEARCH_VERSION, resp.getVersion());
    }

    if (response instanceof BroadcastResponse) {
      final BroadcastResponse resp = (BroadcastResponse) response;
      span.setTag(ELASTICSEARCH_SHARD_BROADCAST_TOTAL, resp.getTotalShards());
      span.setTag(ELASTICSEARCH_SHARD_BROADCAST_SUCCESSFUL, resp.getSuccessfulShards());
      span.setTag(ELASTICSEARCH_SHARD_BROADCAST_FAILED, resp.getFailedShards());
    }

    if (response instanceof ReplicationResponse) {
      final ReplicationResponse resp = (ReplicationResponse) response;
      span.setTag(ELASTICSEARCH_SHARD_REPLICATION_TOTAL, resp.getShardInfo().getTotal());
      span.setTag(ELASTICSEARCH_SHARD_REPLICATION_SUCCESSFUL, resp.getShardInfo().getSuccessful());
      span.setTag(ELASTICSEARCH_SHARD_REPLICATION_FAILED, resp.getShardInfo().getFailed());
    }

    if (response instanceof IndexResponse) {
      span.setTag(ELASTICSEARCH_RESPONSE_STATUS, ((IndexResponse) response).status().getStatus());
    }

    if (response instanceof BulkShardResponse) {
      final BulkShardResponse resp = (BulkShardResponse) response;
      span.setTag(ELASTICSEARCH_SHARD_BULK_ID, resp.getShardId().getId());
      span.setTag(ELASTICSEARCH_SHARD_BULK_INDEX, resp.getShardId().getIndexName());
    }

    if (response instanceof BaseNodesResponse) {
      final BaseNodesResponse resp = (BaseNodesResponse) response;
      if (resp.hasFailures()) {
        span.setTag(ELASTICSEARCH_NODE_FAILURES, resp.failures().size());
      }
      span.setTag(ELASTICSEARCH_NODE_CLUSTER_NAME, resp.getClusterName().value());
    }

    try {
      listener.onResponse(response);
    } finally {
      DECORATE.beforeFinish(span);
      span.finish();
    }
  }

  @Override
  public void onFailure(final Exception e) {
    DECORATE.onError(span, e);

    try {
      listener.onFailure(e);
    } finally {
      DECORATE.beforeFinish(span);
      span.finish();
    }
  }
}
