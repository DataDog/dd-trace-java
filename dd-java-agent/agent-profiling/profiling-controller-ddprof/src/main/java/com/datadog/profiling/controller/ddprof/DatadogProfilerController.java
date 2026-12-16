/*
 * Copyright 2022 Datadog
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.datadog.profiling.controller.ddprof;

import com.datadog.profiling.controller.Controller;
import com.datadog.profiling.controller.ControllerContext;
import com.datadog.profiling.controller.OngoingRecording;
import com.datadog.profiling.controller.UnsupportedEnvironmentException;
import com.datadog.profiling.ddprof.DatadogProfiler;
import com.datadog.profiling.utils.ProfilingMode;
import datadog.trace.api.profiling.DatadogProfilerConfig;
import datadog.trace.api.profiling.ProfilingConfig;
import datadog.trace.bootstrap.config.provider.ConfigProvider;
import java.util.EnumSet;
import java.util.Map;
import javax.annotation.Nonnull;

/** This is the implementation of the controller for DD profiler. */
public final class DatadogProfilerController implements Controller {

  private final ProfilingConfig profiling;
  private final DatadogProfilerConfig ddprof;
  private final DatadogProfiler datadogProfiler;

  public static Controller instance(
      ProfilingConfig profiling, DatadogProfilerConfig ddprof, ConfigProvider configProvider)
      throws Throwable {
    return new DatadogProfilerController(profiling, ddprof, configProvider);
  }

  public DatadogProfilerController(
      ProfilingConfig profiling, DatadogProfilerConfig ddprof, ConfigProvider configProvider) {
    this(profiling, ddprof, DatadogProfiler.newInstance(profiling, ddprof, configProvider));
  }

  DatadogProfilerController(
      ProfilingConfig profiling, DatadogProfilerConfig ddprof, DatadogProfiler datadogProfiler) {
    this.profiling = profiling;
    this.ddprof = ddprof;
    this.datadogProfiler = datadogProfiler;
  }

  @Nonnull
  @Override
  public OngoingRecording createRecording(
      @Nonnull String recordingName, ControllerContext.Snapshot context)
      throws UnsupportedEnvironmentException {
    return new DatadogProfilerOngoingRecording(
        this.profiling, this.ddprof, this.datadogProfiler, recordingName);
  }

  @Override
  public void reconfigure(
      ConfigProvider configProvider, Map<ProfilingMode, Boolean> modeOverrides) {
    datadogProfiler.reconfigure(this.profiling, this.ddprof, configProvider, modeOverrides);
  }

  @Override
  public void configure(ControllerContext context) {
    context.setDatadogProfilerEnabled(true);
    context.setDatadogProfilingModes(EnumSet.copyOf(datadogProfiler.enabledModes()));
  }
}
