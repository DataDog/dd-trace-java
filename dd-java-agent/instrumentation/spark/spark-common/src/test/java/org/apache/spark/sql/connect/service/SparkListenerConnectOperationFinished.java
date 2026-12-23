package org.apache.spark.sql.connect.service;

import org.apache.spark.scheduler.SparkListenerEvent;

/**
 * Stand-in for the Spark Connect server event of the same name (Spark 3.5+), which is not on the
 * test classpath. The listener matches it by class name and reads these accessors.
 */
public final class SparkListenerConnectOperationFinished implements SparkListenerEvent {
  private final String jobTag;
  private final long eventTime;

  public SparkListenerConnectOperationFinished(String jobTag, long eventTime) {
    this.jobTag = jobTag;
    this.eventTime = eventTime;
  }

  public String jobTag() {
    return jobTag;
  }

  public long eventTime() {
    return eventTime;
  }
}
