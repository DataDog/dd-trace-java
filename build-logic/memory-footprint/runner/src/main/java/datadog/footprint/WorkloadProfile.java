package datadog.footprint;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

enum WorkloadProfile {
  SERVLET_JDBC(
      "servlet-jdbc",
      "Servlet and JDBC",
      "Embedded Tomcat 9.0.122, H2 2.4.240, one SELECT per request",
      "liveRequests",
      "requests",
      List.of(
          new Feature("iast", "IAST", "product", List.of(), List.of(), null),
          instrumentation(
              "servlet",
              "Servlet",
              "Servlet3Instrumentation",
              List.of("javax.servlet", "Tomcat", "org.apache.tomcat.embed:tomcat-embed-core"),
              "servlet",
              "servlet-service",
              "servlet-filter"),
          instrumentation(
              "jdbc",
              "JDBC",
              "PreparedStatementInstrumentation",
              List.of("java.sql", "H2", "com.h2database:h2"),
              "jdbc",
              "jdbc-datasource"))),
  SPRING_MESSAGING(
      "joint",
      "Joint instrumentation capture",
      "Spring MVC, Servlet, one JDBC query and one executor task with an S3 upload per request,"
          + " plus a separate 50/50 Kafka/SQS publish mix",
      "liveRequests",
      "requests",
      List.of(
          instrumentation(
              "spring-web",
              "Spring MVC",
              "DispatcherServletInstrumentation",
              List.of("org.springframework:spring-webmvc"),
              "spring-web"),
          instrumentation(
              "java-concurrent",
              "Java executors",
              "ExecutorModule",
              List.of("java.util.concurrent", "ThreadPoolExecutor", "java_concurrent"),
              "java_concurrent"),
          instrumentation(
              "kafka",
              "Kafka producer",
              "KafkaProducerInstrumentation",
              List.of("org.apache.kafka:kafka-clients"),
              "kafka"),
          instrumentation(
              "aws-sqs",
              "AWS SQS + shared SDK",
              "SqsModule",
              List.of("software.amazon.awssdk:sqs", "aws-sdk", "SendMessage"),
              "aws-sdk",
              "sqs"),
          SERVLET_JDBC.features.get(1),
          SERVLET_JDBC.features.get(2),
          instrumentation(
              "aws-s3",
              "AWS S3 instrumentation",
              "S3ClientInstrumentation",
              List.of("software.amazon.awssdk:s3", "PutObject"),
              "s3",
              "aws-s3")));

  final String id;
  final String label;
  final String workload;
  final String basis;
  final String traffic;
  final List<Feature> features;

  WorkloadProfile(
      String id,
      String label,
      String workload,
      String basis,
      String traffic,
      List<Feature> features) {
    this.id = id;
    this.label = label;
    this.workload = workload;
    this.basis = basis;
    this.traffic = traffic;
    this.features = features;
  }

  static WorkloadProfile named(String id) {
    for (var profile : values()) {
      if (profile.id.equals(id)) return profile;
    }
    throw new IllegalArgumentException("Unknown workload profile: " + id);
  }

  int fullSelection() {
    return (1 << features.size()) - 1;
  }

  boolean usesKafka() {
    return this == SPRING_MESSAGING;
  }

  List<Integer> selections() {
    return IntStream.rangeClosed(-1, fullSelection()).boxed().toList();
  }

  List<String> selected(int selection) {
    if (selection < 0 || selection > fullSelection()) {
      throw new IllegalArgumentException("Unknown selection " + selection + " for " + id);
    }
    var selected = new ArrayList<String>();
    for (int i = 0; i < features.size(); i++) {
      if ((selection & (1 << i)) != 0) selected.add(features.get(i).id);
    }
    return selected;
  }

  List<Map<String, Object>> optionMetadata() {
    var options = new ArrayList<Map<String, Object>>();
    options.add(
        Map.of(
            "id",
            "core",
            "label",
            "Core tracing",
            "kind",
            "base",
            "selectionBit",
            0,
            "aliases",
            List.of(),
            "requires",
            List.of()));
    for (int i = 0; i < features.size(); i++) {
      Feature option = features.get(i);
      options.add(
          Map.of(
              "id",
              option.id,
              "label",
              option.label,
              "kind",
              option.kind,
              "selectionBit",
              1 << i,
              "aliases",
              option.aliases,
              "requires",
              List.of("core")));
    }
    return options;
  }

  void configure(Map<String, String> properties, int bits) {
    var enabled = selected(Math.max(0, bits));
    for (var feature : features) {
      for (String name : feature.switches) {
        properties.put(
            "dd.trace." + name + ".enabled", Boolean.toString(enabled.contains(feature.id)));
      }
    }
  }

  private static Feature instrumentation(
      String id, String label, String module, List<String> aliases, String... switches) {
    return new Feature(id, label, "instrumentation", aliases, List.of(switches), module);
  }

  record Feature(
      String id,
      String label,
      String kind,
      List<String> aliases,
      List<String> switches,
      String module) {}
}
