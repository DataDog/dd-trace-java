package org.apache.spark.sql.connect.service;

import org.apache.spark.scheduler.SparkListenerEvent;

/**
 * Stand-in for the Spark Connect server event of the same name (Spark 3.5+), which is not on the
 * test classpath. The listener matches it by class name and reads these accessors.
 */
public final class SparkListenerConnectOperationFailed implements SparkListenerEvent {
  private final String jobTag;
  private final long eventTime;
  private final String errorMessage;

  public SparkListenerConnectOperationFailed(String jobTag, long eventTime, String errorMessage) {
    this.jobTag = jobTag;
    this.eventTime = eventTime;
    this.errorMessage = errorMessage;
  }

  public String jobTag() {
    return jobTag;
  }

  public long eventTime() {
    return eventTime;
  }

  public String errorMessage() {
    return errorMessage;
  }
}
