package com.datadog.profiling.ddprof;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.datadoghq.profiler.JavaProfiler;
import com.datadoghq.profiler.LogicalTaskBridge;
import org.junit.jupiter.api.Test;

class DatadogLogicalTaskSinkTest {
  @Test
  void rootAnchorPassesTheTruncationTickToTheBridge() {
    LogicalTaskBridge bridge = mock(LogicalTaskBridge.class);
    DatadogLogicalTaskSink sink = new DatadogLogicalTaskSink(mock(JavaProfiler.class), bridge);

    sink.recordRootAnchor(11L, 12L, "root.op", 5L, 9L, true, 7L);

    verify(bridge).recordRootAnchor(11L, 12L, "root.op", 5L, 9L, true, 7L);
  }

  @Test
  void edgeOfACompleterGoesToTheBridgeAsOne() {
    LogicalTaskBridge bridge = mock(LogicalTaskBridge.class);
    DatadogLogicalTaskSink sink = new DatadogLogicalTaskSink(mock(JavaProfiler.class), bridge);

    sink.recordLogicalEdgeByCompleter(11L, 0, 3, (byte) 2);

    verify(bridge).recordLogicalEdgeByCompleter(11L, 0, 3, (byte) 2);
    verify(bridge, never()).recordLogicalEdge(11L, 0, 3, (byte) 2);
  }
}
