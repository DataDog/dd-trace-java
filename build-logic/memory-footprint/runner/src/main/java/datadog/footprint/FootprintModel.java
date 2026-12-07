package datadog.footprint;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Additive model with feature interactions calibrated within one workload. */
final class FootprintModel {
  static final double ERROR_TARGET = 0.10;

  record Range(double min, double median, double max) {}

  record Term(List<String> requires, String basis, double bytes) {}

  record Validation(
      double observedBytes,
      double predictedBytes,
      double absoluteErrorBytes,
      Double relativeError,
      boolean withinTarget) {}

  static Range range(List<Double> values) {
    if (values.isEmpty() || values.stream().anyMatch(value -> !Double.isFinite(value))) {
      throw new IllegalArgumentException("Measurements must be finite and non-empty");
    }
    double[] sorted = values.stream().mapToDouble(Double::doubleValue).sorted().toArray();
    int middle = sorted.length / 2;
    double median =
        sorted.length % 2 == 0 ? (sorted[middle - 1] + sorted[middle]) / 2 : sorted[middle];
    return new Range(sorted[0], median, sorted[sorted.length - 1]);
  }

  static List<Term> fit(WorkloadProfile profile, Map<Integer, Double> measurements, String basis) {
    List<Term> terms = new ArrayList<>();
    Map<Integer, Double> coefficients = new TreeMap<>();
    if (!measurements.containsKey(0))
      throw new IllegalArgumentException("Missing core calibration");
    var combinations =
        profile == WorkloadProfile.SPRING_MESSAGING
            ? measurements.keySet().stream().sorted().toList()
            : profile.selections().stream()
                .filter(selection -> selection >= 0 && Integer.bitCount(selection) <= 2)
                .toList();
    for (int selection : combinations) {
      Double observed = measurements.get(selection);
      if (observed == null || !Double.isFinite(observed)) {
        throw new IllegalArgumentException("Missing finite calibration selection " + selection);
      }
      double coefficient = observed;
      for (var previous : coefficients.entrySet()) {
        if ((selection & previous.getKey()) == previous.getKey()) {
          coefficient -= previous.getValue();
        }
      }
      coefficients.put(selection, coefficient);
      terms.add(new Term(profile.selected(selection), basis, coefficient));
    }
    return terms;
  }

  static double predict(
      WorkloadProfile profile, List<Term> terms, int selection, Map<String, Double> counts) {
    List<String> selected = profile.selected(selection);
    double result = 0;
    for (Term term : terms) {
      if (selected.containsAll(term.requires)) {
        double count = term.basis.equals("fixed") ? 1 : counts.getOrDefault(term.basis, 0.0);
        if (!Double.isFinite(count) || count < 0) {
          throw new IllegalArgumentException("Counts must be finite and non-negative");
        }
        result += term.bytes * count;
      }
    }
    return result;
  }

  static Validation validate(double observed, double predicted) {
    double absolute = Math.abs(observed - predicted);
    Double relative = observed == 0 ? null : absolute / Math.abs(observed);
    return new Validation(
        observed,
        predicted,
        absolute,
        relative,
        relative == null ? absolute == 0 : relative <= ERROR_TARGET);
  }
}
