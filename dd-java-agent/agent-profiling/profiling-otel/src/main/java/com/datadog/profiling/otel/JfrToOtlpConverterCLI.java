package com.datadog.profiling.otel;

import de.thetaphi.forbiddenapis.SuppressForbidden;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.Locale;

/**
 * Command-line interface for converting JFR recordings to OTLP profiles format.
 *
 * <p>Usage:
 *
 * <pre>
 * # Convert single JFR file to protobuf (default)
 * java -cp ... com.datadog.profiling.otel.JfrToOtlpConverterCLI input.jfr output.pb
 *
 * # Convert to JSON format (compact); a .json output extension selects JSON without --json
 * java -cp ... com.datadog.profiling.otel.JfrToOtlpConverterCLI input.jfr output.json
 *
 * # Convert to pretty-printed JSON
 * java -cp ... com.datadog.profiling.otel.JfrToOtlpConverterCLI --json --pretty input.jfr output.json
 *
 * # Include original JFR payload
 * java -cp ... com.datadog.profiling.otel.JfrToOtlpConverterCLI --include-payload input.jfr output.pb
 *
 * # Convert multiple JFR files into single output
 * java -cp ... com.datadog.profiling.otel.JfrToOtlpConverterCLI file1.jfr file2.jfr output.pb
 * </pre>
 */
@SuppressForbidden // command-line tool: prints to stdout/stderr
public class JfrToOtlpConverterCLI {

  private static final int EXIT_USAGE_ERROR = 2;

  public static void main(String[] args) {
    if (args.length < 2) {
      printUsage();
      System.exit(EXIT_USAGE_ERROR);
    }

    try {
      new JfrToOtlpConverterCLI().run(args);
    } catch (IllegalArgumentException e) {
      System.err.println("Usage error: " + e.getMessage());
      printUsage();
      System.exit(EXIT_USAGE_ERROR);
    } catch (Exception e) {
      System.err.println("Error: " + e.getMessage());
      e.printStackTrace();
      throw new RuntimeException("Conversion failed", e);
    }
  }

  private void run(String[] args) throws IOException {
    // flags are recognized anywhere in the argument list — a trailing --help must not be
    // mistaken for an input file name
    for (String arg : args) {
      if (arg.equals("--help") || arg.equals("-h")) {
        printUsage();
        return;
      }
    }

    JfrToOtlpConverter.Kind outputKind = JfrToOtlpConverter.Kind.PROTO;
    boolean explicitJson = false;
    boolean includePayload = false;
    boolean prettyPrint = false;
    int firstInputIndex = 0;

    while (firstInputIndex < args.length && args[firstInputIndex].startsWith("--")) {
      String flag = args[firstInputIndex];
      switch (flag) {
        case "--json":
          explicitJson = true;
          firstInputIndex++;
          break;
        case "--pretty":
          prettyPrint = true;
          firstInputIndex++;
          break;
        case "--include-payload":
          includePayload = true;
          firstInputIndex++;
          break;
        case "--help":
          printUsage();
          return;
        default:
          throw new IllegalArgumentException("Unknown flag: " + flag);
      }
    }

    // Remaining args: input1.jfr [input2.jfr ...] output.pb/json
    if (args.length - firstInputIndex < 2) {
      throw new IllegalArgumentException("At least one input file and one output file required");
    }

    Path outputPath = Paths.get(args[args.length - 1]);

    // JSON is selected by --json or --pretty, or else by a .json output extension; any other
    // output name produces protobuf
    if (explicitJson || prettyPrint || hasJsonExtension(outputPath)) {
      outputKind = prettyPrint ? JfrToOtlpConverter.Kind.JSON_PRETTY : JfrToOtlpConverter.Kind.JSON;
    }

    Path[] inputPaths = new Path[args.length - firstInputIndex - 1];
    for (int i = 0; i < inputPaths.length; i++) {
      inputPaths[i] = Paths.get(args[firstInputIndex + i]);
      if (!Files.exists(inputPaths[i])) {
        throw new IOException("Input file not found: " + inputPaths[i]);
      }
    }

    System.out.println("Converting " + inputPaths.length + " JFR file(s) to OTLP format...");
    long startTime = System.currentTimeMillis();

    JfrToOtlpConverter converter = new JfrToOtlpConverter();
    converter.setIncludeOriginalPayload(includePayload);
    // the recording's own time range is only known after parsing, so the profile window is
    // derived from the observed event timestamps instead of a synthetic caller-supplied window
    converter.setDeriveTimeBoundsFromEvents(true);

    Instant end = Instant.now();
    Instant start = Instant.EPOCH;

    for (Path input : inputPaths) {
      System.out.println("  Adding: " + input);
      converter.addFile(input, start, end);
    }

    byte[] result = converter.convert(outputKind);
    Files.write(outputPath, result);

    long elapsed = System.currentTimeMillis() - startTime;

    System.out.println("Conversion complete!");
    System.out.println("  Output: " + outputPath);
    System.out.println("  Format: " + outputKind);
    System.out.println("  Size: " + formatBytes(result.length));
    System.out.println("  Time: " + elapsed + " ms");

    if (includePayload) {
      long totalInputSize = 0;
      for (Path input : inputPaths) {
        totalInputSize += Files.size(input);
      }
      System.out.println("  Input size: " + formatBytes(totalInputSize));
      if (totalInputSize > 0) {
        System.out.println(
            "  Compression: " + String.format("%.1f%%", 100.0 * result.length / totalInputSize));
      }
    }
  }

  private static boolean hasJsonExtension(Path path) {
    Path fileName = path.getFileName();
    return fileName != null && fileName.toString().toLowerCase(Locale.ROOT).endsWith(".json");
  }

  private static String formatBytes(long bytes) {
    if (bytes < 1024) {
      return bytes + " B";
    } else if (bytes < 1024 * 1024) {
      return String.format("%.1f KB", bytes / 1024.0);
    } else {
      return String.format("%.1f MB", bytes / (1024.0 * 1024.0));
    }
  }

  private static void printUsage() {
    System.out.println("JFR to OTLP Converter");
    System.out.println();
    System.out.println("Usage: JfrToOtlpConverterCLI [options] input.jfr [input2.jfr ...] output");
    System.out.println();
    System.out.println("Options:");
    System.out.println("  --json              Output JSON format instead of protobuf");
    System.out.println("                      (implied by a .json output file name)");
    System.out.println("  --pretty            Pretty-print JSON output (implies --json)");
    System.out.println(
        "  --include-payload   Include original JFR payload in output (increases size)");
    System.out.println("  --help              Show this help message");
    System.out.println();
    System.out.println("Examples:");
    System.out.println("  # Convert to protobuf (default)");
    System.out.println("  JfrToOtlpConverterCLI recording.jfr output.pb");
    System.out.println();
    System.out.println("  # Convert to compact JSON (format picked from the .json extension)");
    System.out.println("  JfrToOtlpConverterCLI recording.jfr output.json");
    System.out.println();
    System.out.println("  # Convert to pretty-printed JSON");
    System.out.println("  JfrToOtlpConverterCLI --json --pretty recording.jfr output.json");
    System.out.println();
    System.out.println("  # Merge multiple recordings");
    System.out.println("  JfrToOtlpConverterCLI file1.jfr file2.jfr file3.jfr merged.pb");
    System.out.println();
    System.out.println("  # Include original payload");
    System.out.println("  JfrToOtlpConverterCLI --include-payload recording.jfr output.pb");
  }
}
