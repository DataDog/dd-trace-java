package datadog.trace.common.writer;

import static datadog.trace.bootstrap.instrumentation.api.WriterConstants.MULTI_WRITER_TYPE;

import datadog.communication.ddagent.SharedCommunicationObjects;
import datadog.trace.api.Config;
import datadog.trace.common.sampling.Sampler;
import datadog.trace.common.sampling.SingleSpanSampler;
import datadog.trace.core.DDSpan;
import datadog.trace.core.monitor.HealthMetrics;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Gives every trace to each of its writers. The span processor metrics are for the tracer's one
 * span processor, so only one remote writer reports them: the first that isn't a {@link
 * DDIntakeWriter}, since it exports the APM traces, otherwise the first. The intake writer LLM
 * Observability adds next to the agent writer takes in every trace but only sends the LLM
 * Observability spans.
 */
public class MultiWriter implements Writer {
  private static final Pattern MW_PATTERN =
      Pattern.compile(MULTI_WRITER_TYPE + ":", Pattern.LITERAL);
  private static final Pattern COMMA_PATTERN = Pattern.compile(",", Pattern.LITERAL);

  private final Writer[] writers;

  public MultiWriter(
      Config config,
      SharedCommunicationObjects commObjects,
      Sampler sampler,
      SingleSpanSampler singleSpanSampler,
      HealthMetrics healthMetrics,
      String type) {
    String mwConfig = MW_PATTERN.matcher(type).replaceAll("");
    String[] writerConfigs = COMMA_PATTERN.split(mwConfig);
    this.writers = new Writer[writerConfigs.length];
    int i = 0;

    for (String writerConfig : writerConfigs) {
      writers[i] =
          WriterFactory.createWriter(
              config, commObjects, sampler, singleSpanSampler, healthMetrics, writerConfig);
      i++;
    }
    countProcessorSpansOnce(this.writers);
  }

  /** The writers must not have been started yet. */
  public MultiWriter(Writer[] writers) {
    this.writers = writers.clone();
    countProcessorSpansOnce(this.writers);
  }

  private static void countProcessorSpansOnce(Writer[] writers) {
    RemoteWriter counting = firstRemoteWriter(writers, true);
    if (counting == null) {
      counting = firstRemoteWriter(writers, false);
    }
    for (Writer writer : writers) {
      if (writer instanceof RemoteWriter && writer != counting) {
        ((RemoteWriter) writer).stopCountingProcessorSpans();
      }
    }
  }

  private static RemoteWriter firstRemoteWriter(Writer[] writers, boolean skipIntakeWriters) {
    for (Writer writer : writers) {
      if (writer instanceof RemoteWriter
          && !(skipIntakeWriters && writer instanceof DDIntakeWriter)) {
        return (RemoteWriter) writer;
      }
    }
    return null;
  }

  @Override
  public void start() {
    for (Writer writer : writers) {
      if (writer != null) {
        writer.start();
      }
    }
  }

  @Override
  public void write(List<DDSpan> trace) {
    for (Writer writer : writers) {
      if (writer != null) {
        writer.write(trace);
      }
    }
  }

  @Override
  public boolean flush() {
    boolean flush = true;
    for (Writer writer : writers) {
      if (writer != null) {
        flush &= writer.flush();
      }
    }

    return flush;
  }

  @Override
  public void close() {
    for (Writer writer : writers) {
      if (writer != null) {
        writer.close();
      }
    }
  }

  @Override
  public void incrementDropCounts(int spanCount) {
    for (Writer writer : writers) {
      if (writer != null) {
        writer.incrementDropCounts(spanCount);
      }
    }
  }
}
