# 008. Calibrate Servlet, Spring MVC, JDBC and S3 in the same fixture

Status: accepted.

Run one fixture with Servlet, Spring MVC, Java executors, JDBC, Kafka, SQS and S3
available. Switch instrumentation on and off while the same application operations run.
Each request executes one JDBC query and one S3 PutObject. Messages are split evenly
between Kafka and SQS. A paired no-agent capture and a no-integration agent capture
provide a common basis for every selection.

The AWS SDK switch in the fixture also enables SQS instrumentation. The S3 switch
controls the S3-specific interceptor. The joint fit measures the S3 interceptor with
and without the SDK/SQS switch. The calculator charges the SDK/SQS term once when both
AWS measurements apply. Spring MVC and Servlet have separate switches and a measured
interaction when both apply.

| Design | Benefit | Cost |
| --- | --- | --- |
| Selected combinations in one fixture | Measures each singleton and pair, important web and messaging combinations, and the full selection under the same runtime. | Combinations outside the matrix use fitted terms and show that coverage limit. |
| Exhaustive selection matrix | Direct observations for every combination. | Seven switches require 128 agent configurations before repetitions and the no-agent control. |
| Combine separate fixtures | Reuses existing captures. | Layer startup, classloading and overlapping callbacks make isolated totals incompatible. |

Use the first two JVM repetitions for the fit and the last repetition for validation.
Reserve two cross-group combinations and the mixed traffic points for validation.
Measure at 4, 16, 32 and 64 operations per axis and fit traffic from 4 and 16.
Mark values beyond the measured range as extrapolations. The fixture uses a bounded
Tomcat pool and held operations. Other execution models can change the per-operation
retention.

## Historic signed adjustments

For two features, the correction is joint minus restated individual deltas. Take
the sum of the two single-feature measurements, subtract the shared baseline from
that sum, and compare the result with the joint measurement. A negative correction
reduces the predicted total.

| Warmed idle heap from the earlier fixture | Baseline plus individual deltas | Fitted joint median | Correction |
| --- | ---: | ---: | ---: |
| Java executors and AWS SQS | 7,036,948 B | 6,660,772 B | -376,176 B |
| Kafka and AWS SQS | 6,876,420 B | 6,764,400 B | -112,020 B |

The old fixture measured a baseline of 6,310,984 B. Its single-feature medians were
6,723,000 B for Java executors, 6,562,472 B for Kafka and 6,624,932 B for AWS SQS.
These differences include any sharing, classloading changes and run-to-run effects
present in the captures. Assigning bytes to individual objects or components requires
heap ownership evidence.
