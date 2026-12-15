# Stream fusion opportunity tools

Two tools for finding where stream fusion (`dd.experimental.stream-fusion.enabled`) would help an
application, and roughly how much.

## 1. Static scan: what would be fused

The agent jar's `scanStreams` command walks jars, wars or class directories (including nested jars)
without running anything:

```shell
java -jar dd-java-agent.jar scanStreams --tsv scan.tsv app.jar [more jars or class directories]
```

It prints every stream terminal call fusion would rewrite (shape and line), the ones it would leave
alone and why, and a count of the unsupported stream APIs in those methods. `--tsv` writes every
finding for the estimate below.

## 2. Estimate from a profile: how much it would help

Record the application with JFR, then join the profile with the scan:

```shell
java -XX:StartFlightRecording:filename=app.jfr,settings=profile ... -jar app.jar
python3 -I fusion_estimate.py app.jfr scan.tsv --jfr $JAVA_HOME/bin/jfr
```

It attributes stream samples to the call site that started each pipeline, separates pipeline
overhead (what fusion removes) from the users' lambdas, ranks the sites, and gives a range for the
saving.

The estimate is conservative and approximate. On Renaissance it gave 18–36% for `mnemonics`
(measured with fusion: about −44%), 14–29% for `par-mnemonics` (about −38%) and 0% for
`future-genetic` (no change). JFR's share of samples is not a share of CPU, so read the output as a
ranking and an order of magnitude.
