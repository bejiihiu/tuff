package kz.bejiihiu.tuff.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;

/**
 * Aggregates a block of runs into the comparison the design asks for.
 *
 * <p>The unit of analysis is a run. Each arm contributes one summary per run; the analyzer boots the
 * difference of means 10 000 times and reports the 95% percentile interval, never a bare "it got
 * better". Non-inferiority needs the upper bound of {@code arm - baseline} below a margin built from
 * the measured A/A noise and the signed policy delta, and the absolute stop (hard miss doubled) is
 * checked separately.
 *
 * <p>The design has two real arms - {@code EDF} and {@code KAIROS} - and one repeat of each. Repeats
 * never enter a treatment comparison: their only result is the noise band of the stand on the same
 * configuration. A run is refused before any statistic when the arm it names cannot explain the
 * scheduler and thread counts it recorded, because a run that is not the experiment it claims to be
 * would poison the pool instead of widening it.
 *
 * <p>The primary metric has two possible sources. When both arms of a pair produced the scheduler's
 * per-tick events, the true hard miss is used; otherwise the pair is compared on the sampled fallback
 * that both arms can produce, and the row says so. A pair is never mixed: one arm measured per tick and
 * the other from a five second average would not be a comparison.
 */
final class Analysis {

    private static final int POLICY_RUN_FLOOR = 10;

    private static final String TRUE_SOURCE = RunMetrics.JFR_SOURCE;
    private static final String PROXY_SOURCE = RunMetrics.PROXY_SOURCE;

    private static final List<Metric> METRICS = List.of(
        new Metric(
            "hard_miss_share", "hard miss share", false,
            RunSummary::hardMissShare, RunSummary::proxyHardMissShare
        ),
        new Metric(
            "skipped_periods", "skipped periods", false,
            summary -> summary.skippedPeriods(), null
        ),
        new Metric(
            "lag_p99_ns", "lag p99", false,
            summary -> summary.lagP99Nanos(), null
        ),
        new Metric(
            "tick_mspt_p99_ns", "tick body p99", false,
            summary -> summary.tickMsptP99Nanos(), null
        ),
        new Metric("late_share", "late sample share", false, RunSummary::lateShare, RunSummary::lateShare),
        new Metric("tps_min", "lowest region TPS", true, RunSummary::tpsMin, RunSummary::tpsMin),
        new Metric("mspt_avg_p99", "avg MSPT p99", false, RunSummary::msptAverageP99, RunSummary::msptAverageP99),
        new Metric("mspt_peak_p99", "worst tick p99", false, RunSummary::msptPeakP99, RunSummary::msptPeakP99),
        new Metric("thread_seconds", "thread seconds", false, RunSummary::threadSeconds, RunSummary::threadSeconds),
        new Metric("cpu_user", "JVM user CPU", false, RunSummary::cpuUser, RunSummary::cpuUser)
    );

    private Analysis() {
    }

    /**
     * Analyzes a block directory and writes its artifacts.
     *
     * @param benchDir block directory containing {@code runs/}
     * @param options  options that supply the margins and the bootstrap size
     * @return paths and gate results
     * @throws IOException if the runs cannot be read or the artifacts cannot be written
     */
    static Result run(final Path benchDir, final BenchOptions options) throws IOException {
        final List<RunSummary> loaded = load(benchDir);
        if (loaded.isEmpty()) {
            throw new IOException("no run summary under " + benchDir.resolve("runs"));
        }
        final List<RunSummary> summaries = new ArrayList<>(loaded.size());
        final List<Map<String, Object>> refused = new ArrayList<>(2);
        for (final RunSummary summary : loaded) {
            final String reason = refuse(summary);
            if (reason == null) {
                summaries.add(summary);
            } else {
                refused.add(Map.of("run_id", summary.runId(), "arm", summary.arm(), "reasons", List.of(reason)));
            }
        }
        if (summaries.isEmpty()) {
            throw new IOException("every run under " + benchDir.resolve("runs")
                + " was refused: " + Json.stringify(refused));
        }
        final List<RunSummary> valid = summaries.stream().filter(RunSummary::valid).toList();
        final List<RunSummary> invalid = new ArrayList<>(summaries.stream().filter(summary -> !summary.valid()).toList());
        final Map<String, List<RunSummary>> byArm = new LinkedHashMap<>();
        for (final Arm arm : Arm.values()) {
            byArm.put(arm.label(), valid.stream().filter(summary -> summary.arm().equals(arm.label())).toList());
        }

        final Map<String, Object> noise = noise(byArm, options);
        final List<Map<String, Object>> rows = new ArrayList<>();
        final List<RunSummary> baselineRuns = byArm.getOrDefault(Arm.baseline().label(), List.of());
        for (final Metric metric : METRICS) {
            for (final Arm arm : Arm.values()) {
                if (arm.role() == Arm.Role.REPEAT) {
                    continue;
                }
                if (arm == Arm.baseline()) {
                    continue;
                }
                addPair(
                    rows, metric, arm.label(), byArm.getOrDefault(arm.label(), List.of()),
                    baselineRuns, options, byArm
                );
            }
            for (final Arm arm : Arm.values()) {
                if (arm.role() != Arm.Role.REPEAT) {
                    continue;
                }
                final List<RunSummary> repeat = byArm.getOrDefault(arm.label(), List.of());
                final List<RunSummary> calibrated = arm.calibrationOf()
                    .map(base -> byArm.getOrDefault(base.label(), List.of()))
                    .orElse(List.of());
                if (repeat.isEmpty() || calibrated.isEmpty()) {
                    continue;
                }
                final Map<String, Object> row = compare(
                    metric, arm.label(), calibrated, repeat, options, byArm
                );
                if (row != null) {
                    row.put("verdict", "noise_band");
                    rows.add(row);
                }
            }
        }

        final Map<String, String> gates = new LinkedHashMap<>();
        gates.put(
            "G1_treatment_non_inferior",
            gateStatus(
                rows, "hard_miss_share", Arm.treatment().label(), Arm.baseline().label(), "non_inferior"
            )
        );
        gates.put("F1_treatment_worse_than_baseline", f1(rows));

        final Map<String, Object> json = new LinkedHashMap<>();
        final RunSummary first = summaries.getFirst();
        json.put("bench_id", first.benchId());
        json.put("generated_utc", Instant.now().toString());
        json.put("baseline", Arm.baseline().label());
        json.put("treatment", Arm.treatment().label());
        json.put("bootstrap", options.bootstrapSamples);
        json.put("seed", options.seed);
        json.put("margin_ratio", options.marginRatio);
        json.put("margin_hard_miss", options.marginHardMiss);
        json.put("environment", Map.of(
            "git_head", first.gitHead(),
            "jar_sha256", first.jarSha256(),
            "jdk", first.jdk(),
            "host_tag", first.hostTag(),
            "profile", first.profile(),
            "warmup_s", first.warmupSeconds(),
            "measure_s", first.measureSeconds(),
            "sample_ms", first.sampleMillis()
        ));
        final Map<String, Object> arms = new LinkedHashMap<>();
        for (final Arm arm : Arm.values()) {
            final Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("scheduler", arm.scheduler());
            entry.put("role", arm.role().name());
            entry.put("runs", byArm.getOrDefault(arm.label(), List.of()).size());
            arms.put(arm.label(), entry);
        }
        json.put("arms", arms);
        json.put("load", load(first, valid));
        json.put("sources", sources(summaries));
        json.put("definitions", Map.of(
            "true", RunMetrics.JFR_DEFINITION,
            "fallback", RunMetrics.PROXY_DEFINITION
        ));
        json.put("runs", summaries.stream().map(RunSummary::toMap).toList());
        json.put("refused_runs", refused);
        json.put("invalid_runs", invalid.stream().map(summary -> Map.of(
            "run_id", summary.runId(),
            "arm", summary.arm(),
            "reasons", summary.invalidReasons()
        )).toList());
        json.put("noise", noise);
        json.put("metrics", rows);
        json.put("gates", gates);

        final Path csv = benchDir.resolve("summary.csv");
        writeCsv(csv, rows);
        Files.writeString(benchDir.resolve("compare.csv"), readString(csv), StandardCharsets.UTF_8);
        Json.write(benchDir.resolve("summary.json"), json);
        final Path report = benchDir.resolve("analysis.md");
        writeReport(report, rows, noise, gates, summaries, invalid, refused, options);
        return new Result(report, csv, benchDir.resolve("summary.json"), valid.size(), invalid.size() + refused.size(), gates);
    }

    /**
     * Returns why a run cannot belong to this design, or {@code null} when it can.
     *
     * @param summary stored summary of one run
     * @return a reason code, or {@code null}
     */
    private static String refuse(final RunSummary summary) {
        try {
            Arm.parse(summary.arm());
        } catch (final IllegalArgumentException unknown) {
            return "unknown_arm";
        }
        if (!Arm.reproducible(summary.arm(), summary.scheduler(), summary.threads(), summary.maxThreads())) {
            return "arm_not_reproducible";
        }
        return null;
    }

    /**
     * Describes the load the block measured and whether it was one program.
     *
     * @param first  any summary of the block
     * @param valid  valid runs
     * @return load description
     */
    private static Map<String, Object> load(final RunSummary first, final List<RunSummary> valid) {
        final Map<String, Object> map = new LinkedHashMap<>();
        final Set<String> hashes = new LinkedHashSet<>();
        for (final RunSummary summary : valid) {
            hashes.add(summary.scenarioSha256());
        }
        map.put("profile", first.profile());
        map.put("scenario_sha256", List.copyOf(hashes));
        map.put("consistent", hashes.size() == 1);
        map.put("entities_median", first.entitiesMedian());
        map.put("regions_median", first.regionsMedian());
        map.put("chunks_median", first.chunksMedian());
        return map;
    }

    private static void addPair(
        final List<Map<String, Object>> rows,
        final Metric metric,
        final String arm,
        final List<RunSummary> armRuns,
        final List<RunSummary> baselineRuns,
        final BenchOptions options,
        final Map<String, List<RunSummary>> byArm
    ) {
        if (armRuns.isEmpty() || baselineRuns.isEmpty()) {
            return;
        }
        final boolean truePair = hasPerTick(armRuns) && hasPerTick(baselineRuns);
        if (!truePair && metric.proxyExtractor() == null) {
            return;
        }
        final Map<String, Object> row = compare(metric, arm, baselineRuns, armRuns, options, byArm);
        if (row != null) {
            rows.add(row);
        }
    }

    /**
     * Compares two arm groups on one metric.
     *
     * @param metric     metric to compare
     * @param arm        label of the arm side
     * @param baselineRuns runs of the reference side
     * @param armRuns    runs of the arm side
     * @param options    margins and bootstrap size
     * @param byArm      valid runs per arm, for the A/A sigma
     * @return the row, or {@code null} when the metric has no value on this source
     */
    private static Map<String, Object> compare(
        final Metric metric,
        final String arm,
        final List<RunSummary> baselineRuns,
        final List<RunSummary> armRuns,
        final BenchOptions options,
        final Map<String, List<RunSummary>> byArm
    ) {
        final boolean truePair = hasPerTick(armRuns) && hasPerTick(baselineRuns);
        final ToDoubleFunction<RunSummary> extractor = truePair ? metric.trueExtractor() : metric.proxyExtractor();
        if (extractor == null) {
            return null;
        }
        final double[] armValues = values(armRuns, extractor);
        final double[] baselineValues = values(baselineRuns, extractor);
        if (armValues.length == 0 || baselineValues.length == 0) {
            return null;
        }
        final double armMean = Stats.mean(armValues);
        final double baselineMean = Stats.mean(baselineValues);
        final double sigma = aaSigma(byArm, truePair);
        final double policyDelta = policyDelta(metric, baselineMean, options);
        final double margin = Math.max(2.0d * sigma, policyDelta);
        final long seed = options.seed * 31L + metric.key().hashCode() * 1_000_003L + arm.hashCode();
        final Stats.Interval interval = Stats.bootstrapDifference(
            armValues, baselineValues, options.bootstrapSamples, seed
        );
        final String verdict = verdict(metric.higherIsBetter(), interval, margin);
        final Map<String, Object> row = new LinkedHashMap<>();
        row.put("metric", metric.key());
        row.put("arm", arm);
        row.put("baseline", baselineRuns.getFirst().arm());
        row.put("source", source(metric, truePair));
        row.put("n_arm", armValues.length);
        row.put("n_baseline", baselineValues.length);
        row.put("arm_mean", armMean);
        row.put("baseline_mean", baselineMean);
        row.put("delta", interval.mean());
        row.put("delta_rel", baselineMean == 0.0d ? Double.NaN : interval.mean() / Math.abs(baselineMean));
        row.put("ci_low", interval.low());
        row.put("ci_high", interval.high());
        row.put("margin", margin);
        row.put("sigma", sigma);
        row.put("verdict", verdict);
        return row;
    }

    private static double policyDelta(
        final Metric metric,
        final double baselineMean,
        final BenchOptions options
    ) {
        return switch (metric.key()) {
            case "hard_miss_share" -> options.marginHardMiss >= 0.0d
                ? options.marginHardMiss
                : Math.abs(baselineMean) * 0.01d;
            case "lag_p99_ns" -> 500_000.0d;
            default -> Math.abs(baselineMean) * options.marginRatio;
        };
    }

    private static String source(final Metric metric, final boolean truePair) {
        if (metric.key().equals("hard_miss_share")) {
            return truePair ? TRUE_SOURCE : PROXY_SOURCE;
        }
        return metric.proxyExtractor() == null ? TRUE_SOURCE : "sampled_region_aggregate";
    }

    private static int intValue(final Object value) {
        return value instanceof final Number number ? number.intValue() : 0;
    }

    private static String verdict(final boolean higherIsBetter, final Stats.Interval interval, final double margin) {
        if (!interval.finite()) {
            return "insufficient_data";
        }
        if (higherIsBetter) {
            if (interval.low() > 0.0d) {
                return "better";
            }
            if (interval.low() >= -margin) {
                return "non_inferior";
            }
            if (interval.high() < -margin) {
                return "worse";
            }
            return "inconclusive";
        }
        if (interval.high() < 0.0d) {
            return "better";
        }
        if (interval.high() <= margin) {
            return "non_inferior";
        }
        if (interval.low() > margin) {
            return "worse";
        }
        return "inconclusive";
    }

    private static double[] values(final List<RunSummary> runs, final ToDoubleFunction<RunSummary> extractor) {
        return runs.stream()
            .mapToDouble(extractor)
            .filter(Double::isFinite)
            .toArray();
    }

    /**
     * Returns the run-to-run spread of the stand, measured by the repeats.
     *
     * @param byArm   valid runs per arm
     * @param truePair whether the comparison this sigma is used for runs on the per-tick source
     * @return pooled standard deviation, or zero when no repeat of that source exists
     */
    private static double aaSigma(final Map<String, List<RunSummary>> byArm, final boolean truePair) {
        final List<double[]> pooled = new ArrayList<>(2);
        for (final Arm arm : Arm.values()) {
            if (arm.role() != Arm.Role.REPEAT) {
                continue;
            }
            final List<RunSummary> repeat = byArm.getOrDefault(arm.label(), List.of());
            final List<RunSummary> calibrated = arm.calibrationOf()
                .map(base -> byArm.getOrDefault(base.label(), List.of()))
                .orElse(List.of());
            if (repeat.isEmpty() || calibrated.isEmpty()) {
                continue;
            }
            final boolean perTick = hasPerTick(repeat) && hasPerTick(calibrated);
            if (perTick != truePair) {
                continue;
            }
            pooled.add(perTick
                ? values(calibrated, RunSummary::hardMissShare)
                : values(calibrated, RunSummary::proxyHardMissShare));
            pooled.add(perTick
                ? values(repeat, RunSummary::hardMissShare)
                : values(repeat, RunSummary::proxyHardMissShare));
        }
        if (pooled.isEmpty()) {
            return 0.0d;
        }
        final double[] all = new double[pooled.stream().mapToInt(value -> value.length).sum()];
        int offset = 0;
        for (final double[] values : pooled) {
            System.arraycopy(values, 0, all, offset, values.length);
            offset += values.length;
        }
        return Stats.standardDeviation(all);
    }

    private static boolean hasPerTick(final List<RunSummary> runs) {
        return !runs.isEmpty() && runs.stream().allMatch(summary -> summary.ticks() > 0);
    }

    private static Map<String, Object> noise(
        final Map<String, List<RunSummary>> byArm,
        final BenchOptions options
    ) {
        final Map<String, Object> noise = new LinkedHashMap<>();
        final List<Map<String, Object>> pairs = new ArrayList<>(2);
        double primaryLow = Double.NaN;
        double primaryHigh = Double.NaN;
        double primarySigma = Double.NaN;
        boolean primaryPresent = false;
        for (final Arm arm : Arm.values()) {
            if (arm.role() != Arm.Role.REPEAT) {
                continue;
            }
            final List<RunSummary> repeat = byArm.getOrDefault(arm.label(), List.of());
            final List<RunSummary> calibrated = arm.calibrationOf()
                .map(base -> byArm.getOrDefault(base.label(), List.of()))
                .orElse(List.of());
            if (repeat.isEmpty() || calibrated.isEmpty()) {
                continue;
            }
            final boolean perTick = hasPerTick(repeat) && hasPerTick(calibrated);
            final ToDoubleFunction<RunSummary> extractor = perTick
                ? RunSummary::hardMissShare
                : RunSummary::proxyHardMissShare;
            final double[] repeatValues = values(repeat, extractor);
            final double[] baselineValues = values(calibrated, extractor);
            if (repeatValues.length == 0 || baselineValues.length == 0) {
                continue;
            }
            final Stats.Interval interval = Stats.bootstrapDifference(
                repeatValues,
                baselineValues,
                options.bootstrapSamples,
                options.seed * 17L + arm.label().hashCode()
            );
            final double sigma = Stats.standardDeviation(concat(baselineValues, repeatValues));
            final Map<String, Object> pair = new LinkedHashMap<>();
            pair.put("repeat", arm.label());
            pair.put("of", calibrated.getFirst().arm());
            pair.put("source", perTick ? TRUE_SOURCE : PROXY_SOURCE);
            pair.put("n_calibrated", baselineValues.length);
            pair.put("n_repeat", repeatValues.length);
            pair.put("delta_low", interval.low());
            pair.put("delta_mean", interval.mean());
            pair.put("delta_high", interval.high());
            pair.put("sigma", sigma);
            pairs.add(pair);
            if (arm.calibrationOf().orElseThrow() == Arm.baseline()) {
                primaryPresent = true;
                primaryLow = interval.low();
                primaryHigh = interval.high();
                primarySigma = sigma;
                noise.put("aa_source", perTick ? TRUE_SOURCE : PROXY_SOURCE);
            }
        }
        noise.put("aa_pairs", List.copyOf(pairs));
        noise.put("aa_present", !pairs.isEmpty());
        if (primaryPresent) {
            final double[] baselineValues = values(
                byArm.getOrDefault(Arm.baseline().label(), List.of()), RunSummary::proxyHardMissShare
            );
            final double baselineMean = Stats.mean(baselineValues);
            final double policy = options.marginHardMiss >= 0.0d
                ? options.marginHardMiss
                : Math.abs(baselineMean) * 0.01d;
            final double margin = Math.max(2.0d * primarySigma, policy);
            noise.put("hard_miss_delta_low", primaryLow);
            noise.put("hard_miss_delta_mean", (primaryLow + primaryHigh) / 2.0d);
            noise.put("hard_miss_delta_high", primaryHigh);
            noise.put("sigma_hard_miss", primarySigma);
            noise.put("margin_hard_miss", margin);
            final boolean within = Math.abs(primaryLow) <= margin && Math.abs(primaryHigh) <= margin;
            noise.put("calibration", within ? "ok" : "noisy");
        } else {
            noise.put("calibration", "missing");
        }
        return noise;
    }

    private static double[] concat(final double[] left, final double[] right) {
        final double[] both = new double[left.length + right.length];
        System.arraycopy(left, 0, both, 0, left.length);
        System.arraycopy(right, 0, both, left.length, right.length);
        return both;
    }

    /**
     * Loads every run summary of a block.
     *
     * @param benchDir block directory
     * @return summaries, sorted by run id
     * @throws IOException if a summary cannot be read
     */
    static List<RunSummary> load(final Path benchDir) throws IOException {
        final Path runs = benchDir.resolve("runs");
        if (!Files.isDirectory(runs)) {
            return List.of();
        }
        final List<RunSummary> summaries = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(runs)) {
            for (final Path summary : walk.filter(path -> path.getFileName().toString().equals("summary.json")).toList()) {
                final Object parsed = Json.read(summary);
                if (parsed instanceof final Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    final Map<String, Object> typed = (Map<String, Object>) map;
                    summaries.add(RunSummary.fromMap(typed));
                }
            }
        }
        summaries.sort((left, right) -> left.runId().compareTo(right.runId()));
        return List.copyOf(summaries);
    }

    /**
     * Returns the measurement source of every arm that has valid runs.
     *
     * @param summaries valid runs
     * @return arm label to source tag
     */
    private static Map<String, String> sources(final List<RunSummary> summaries) {
        final Map<String, Set<String>> byArm = new LinkedHashMap<>();
        for (final RunSummary summary : summaries) {
            byArm.computeIfAbsent(summary.arm(), _ -> new LinkedHashSet<>())
                .add(summary.hardMissSource());
        }
        final Map<String, String> sources = new LinkedHashMap<>();
        byArm.forEach((arm, tags) -> sources.put(arm, String.join("+", tags)));
        return sources;
    }

    private static String gateStatus(
        final List<Map<String, Object>> rows,
        final String metric,
        final String arm,
        final String baseline,
        final String accepted
    ) {
        for (final Map<String, Object> row : rows) {
            if (metric.equals(row.get("metric")) && arm.equals(row.get("arm"))
                && baseline.equals(row.get("baseline"))) {
                if (intValue(row.get("n_arm")) < 2 || intValue(row.get("n_baseline")) < 2) {
                    return "INSUFFICIENT_DATA";
                }
                final String verdict = String.valueOf(row.get("verdict"));
                return accepted.equals(verdict) || "better".equals(verdict) ? "PASS" : "FAIL(" + verdict + ')';
            }
        }
        return "INSUFFICIENT_DATA";
    }

    private static String f1(final List<Map<String, Object>> rows) {
        for (final Map<String, Object> row : rows) {
            if ("hard_miss_share".equals(row.get("metric"))
                && Arm.treatment().label().equals(row.get("arm"))
                && Arm.baseline().label().equals(row.get("baseline"))) {
                return "worse".equals(row.get("verdict")) ? "TRIGGERED" : "not_triggered";
            }
        }
        return "INSUFFICIENT_DATA";
    }

    private static void writeCsv(final Path file, final List<Map<String, Object>> rows) throws IOException {
        final StringBuilder out = new StringBuilder(2_048);
        out.append("metric,arm,baseline,source,n_arm,n_baseline,arm_mean,baseline_mean,delta,delta_rel,"
            + "ci_low,ci_high,margin,sigma,verdict\n");
        for (final Map<String, Object> row : rows) {
            out.append(row.get("metric")).append(',')
                .append(row.get("arm")).append(',')
                .append(row.get("baseline")).append(',')
                .append(row.get("source")).append(',')
                .append(row.get("n_arm")).append(',')
                .append(row.get("n_baseline")).append(',')
                .append(csvNumber(row.get("arm_mean"))).append(',')
                .append(csvNumber(row.get("baseline_mean"))).append(',')
                .append(csvNumber(row.get("delta"))).append(',')
                .append(csvNumber(row.get("delta_rel"))).append(',')
                .append(csvNumber(row.get("ci_low"))).append(',')
                .append(csvNumber(row.get("ci_high"))).append(',')
                .append(csvNumber(row.get("margin"))).append(',')
                .append(csvNumber(row.get("sigma"))).append(',')
                .append(row.get("verdict"))
                .append('\n');
        }
        final Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, out, StandardCharsets.UTF_8);
    }

    private static String csvNumber(final Object value) {
        if (value instanceof final Number number) {
            return Double.isFinite(number.doubleValue())
                ? String.format(Locale.ROOT, "%.6f", number.doubleValue())
                : "";
        }
        return "";
    }

    private static String readString(final Path file) throws IOException {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static void writeReport(
        final Path file,
        final List<Map<String, Object>> rows,
        final Map<String, Object> noise,
        final Map<String, String> gates,
        final List<RunSummary> summaries,
        final List<RunSummary> invalid,
        final List<Map<String, Object>> refused,
        final BenchOptions options
    ) throws IOException {
        final StringBuilder out = new StringBuilder(16_384);
        final RunSummary first = summaries.getFirst();
        out.append("# Scheduler A/B block ").append(first.benchId()).append("\n\n");
        out.append("Generated by the bench harness; do not edit by hand. Machine readable detail: ")
            .append("`summary.json`, per-metric table: `compare.csv`.\n\n");

        out.append("## Design\n\n");
        out.append("| arm | scheduler | role |\n|---|---|---|\n");
        for (final Arm arm : Arm.values()) {
            out.append("| ").append(arm.label())
                .append(" | ").append(arm.scheduler())
                .append(" | ").append(arm.role().name().toLowerCase(Locale.ROOT))
                .append(" |\n");
        }
        out.append('\n');
        out.append("The scheduler is chosen in `paper-global.yml` and nowhere else, and Tuff features are ")
            .append("always on. Kairos is elastic by construction, so there is no fixed-fund arm to compare ")
            .append("against: `").append(Arm.treatment().label()).append("` vs `")
            .append(Arm.baseline().label()).append("` is the comparison, and the two repeat arms only ")
            .append("calibrate the noise of the stand.\n\n");

        out.append("## Environment\n\n");
        out.append("| | |\n|---|---|\n");
        Artifacts.row(out, "git head", first.gitHead());
        Artifacts.row(out, "jar sha256", first.jarSha256());
        Artifacts.row(out, "jdk", first.jdk());
        Artifacts.row(out, "host", first.hostTag());
        Artifacts.row(out, "profile", first.profile());
        Artifacts.row(out, "warm-up / measurement", first.warmupSeconds() + " s / " + first.measureSeconds() + " s");
        Artifacts.row(out, "sample interval", first.sampleMillis() + " ms");
        Artifacts.row(out, "bootstrap resamples", Integer.toString(options.bootstrapSamples));
        out.append('\n');

        out.append("## Measurement sources\n\n");
        out.append("| arm | primary metric source | per-tick runs | ticks in this run |\n");
        out.append("|---|---|---|---|\n");
        for (final RunSummary summary : summaries) {
            out.append("| ").append(summary.arm())
                .append(" | `").append(summary.hardMissSource()).append('`')
                .append(" | ").append(summary.ticks() > 0 ? "1" : "0")
                .append(" | ").append(summary.ticks())
                .append(" |\n");
        }
        out.append('\n');
        out.append("True definition: ").append(RunMetrics.JFR_DEFINITION).append(".\n\n");
        out.append("Fallback definition: ").append(RunMetrics.PROXY_DEFINITION).append(".\n\n");
        out.append("A pair is compared on the true metric when both arms produced per-tick events. Every ")
            .append("scheduler arm can produce them, so the fallback only applies to a run whose recording ")
            .append("was off or missing; the `source` column of every row says which one was used.\n\n");

        out.append("## Runs\n\n");
        out.append("| run | arm | origin | threads | regions | entities | chunks | valid | hard miss | ticks | skipped | p99 avg MSPT | min TPS | exit |\n");
        out.append("|---|---|---|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (final RunSummary summary : summaries) {
            out.append("| ").append(summary.runId())
                .append(" | ").append(summary.arm())
                .append(" | ").append(summary.tickOrigin().isEmpty() ? "unknown" : summary.tickOrigin())
                .append(" | ").append(summary.threads()).append('/').append(summary.maxThreads())
                .append(" | ").append(Artifacts.decimal(summary.regionsMedian()))
                .append(" | ").append(Artifacts.decimal(summary.entitiesMedian()))
                .append(" | ").append(Artifacts.decimal(summary.chunksMedian()))
                .append(" | ").append(summary.valid() ? "yes" : "no")
                .append(" | ").append(Artifacts.percent(summary.hardMissShare()))
                .append(" | ").append(summary.ticks())
                .append(" | ").append(summary.skippedPeriods())
                .append(" | ").append(Artifacts.millis(summary.msptAverageP99()))
                .append(" | ").append(Artifacts.decimal(summary.tpsMin()))
                .append(" | ").append(summary.exitCode())
                .append(" |\n");
        }
        out.append('\n');
        out.append("Valid runs: ").append(summaries.size() - invalid.size())
            .append(", invalid: ").append(invalid.size()).append(".\n\n");
        if (!invalid.isEmpty()) {
            out.append("Invalid runs were excluded from every statistic:\n\n");
            for (final RunSummary summary : invalid) {
                out.append("- `").append(summary.runId()).append("` (")
                    .append(summary.arm()).append("): ")
                    .append(String.join(", ", summary.invalidReasons()))
                    .append('\n');
            }
            out.append('\n');
        }
        if (!refused.isEmpty()) {
            out.append("Refused before any statistic, because the arm label does not explain the run:\n\n");
            for (final Map<String, Object> run : refused) {
                out.append("- `").append(run.get("run_id")).append("` (")
                    .append(run.get("arm")).append("): ")
                    .append(String.join(", ", ((List<?>) run.get("reasons")).stream()
                        .map(String::valueOf)
                        .toList()))
                    .append('\n');
            }
            out.append('\n');
        }

        out.append("## A/A calibration\n\n");
        if (Boolean.TRUE.equals(noise.get("aa_present"))) {
            out.append("| pair | source | n | delta mean | 95% CI | sigma |\n|---|---|---|---|---|---|\n");
            for (final Object entry : (List<?>) noise.get("aa_pairs")) {
                final Map<?, ?> pair = (Map<?, ?>) entry;
                out.append("| ").append(pair.get("repeat")).append(" vs ").append(pair.get("of"))
                    .append(" | `").append(pair.get("source")).append('`')
                    .append(" | ").append(pair.get("n_calibrated")).append('/').append(pair.get("n_repeat"))
                    .append(" | ").append(Artifacts.decimal(((Number) pair.get("delta_mean")).doubleValue()))
                    .append(" | [").append(Artifacts.decimal(((Number) pair.get("delta_low")).doubleValue()))
                    .append(", ").append(Artifacts.decimal(((Number) pair.get("delta_high")).doubleValue()))
                    .append("] | ").append(Artifacts.decimal(((Number) pair.get("sigma")).doubleValue()))
                    .append(" |\n");
            }
            out.append('\n');
            out.append("The noise band on the primary metric of the baseline pair (source `")
                .append(noise.get("aa_source")).append("`) is ")
                .append('[').append(Artifacts.decimal(number(noise.get("hard_miss_delta_low")))).append(", ")
                .append(Artifacts.decimal(number(noise.get("hard_miss_delta_high")))).append("] ");
            out.append("(repeat - calibrated), sigma ")
                .append(Artifacts.decimal(number(noise.get("sigma_hard_miss"))))
                .append(", margin ").append(Artifacts.decimal(number(noise.get("margin_hard_miss"))))
                .append(".\n\n");
            out.append("Calibration: `").append(noise.get("calibration")).append("`.\n\n");
        } else {
            out.append("This block has no A/A pair, so the noise band is unknown and every verdict below is ")
                .append("provisional.\n\n");
        }

        out.append("## Primary metric: hard miss\n\n");
        writeMetricTable(out, rows, "hard_miss_share");
        out.append("The `source` column names the definition that produced the row. `")
            .append(Arm.treatment().label()).append(" vs ").append(Arm.baseline().label())
            .append("` is the comparison; rows whose arm is a repeat are calibration and their verdict is ")
            .append("`noise_band`.\n\n");

        out.append("## Secondary metrics\n\n");
        for (final Metric metric : METRICS) {
            if (metric.key().equals("hard_miss_share")) {
                continue;
            }
            out.append("### ").append(metric.label()).append("\n\n");
            writeMetricTable(out, rows, metric.key());
        }

        out.append("## Pre-registered gates\n\n");
        out.append("| gate | result |\n|---|---|\n");
        for (final Map.Entry<String, String> gate : gates.entrySet()) {
            Artifacts.row(out, gate.getKey(), gate.getValue());
        }
        out.append('\n');

        out.append("## Verdict\n\n");
        final boolean policyFloor = options.suiteArms.stream().allMatch(arm -> summaries.stream()
            .filter(RunSummary::valid)
            .filter(summary -> summary.arm().equals(arm.label()))
            .count() >= POLICY_RUN_FLOOR);
        if (!policyFloor) {
            out.append("This block is a **pilot**: at least one arm has fewer than ")
                .append(POLICY_RUN_FLOOR).append(" valid runs, so the confidence intervals are wide and no ")
                .append("default-on decision may be taken from it.\n\n");
        }
        out.append("G1 (the treatment is non-inferior to the baseline on the primary metric) is `")
            .append(gates.get("G1_treatment_non_inferior"))
            .append("`; F1 (the treatment is worse than the baseline, which stops the project) is `")
            .append(gates.get("F1_treatment_worse_than_baseline")).append("`.\n\n");
        out.append("A positive verdict requires the A/A calibration above, the policy floor of ")
            .append(POLICY_RUN_FLOOR).append(" runs per arm and a guardrail-clean block. Anything else is ")
            .append("evidence about the stand, not about the scheduler. One profile is one workload: a ")
            .append("verdict needs the same gate on every profile the change is claimed for.\n\n");

        out.append("## What this block does not measure\n\n");
        out.append("- No client bots are started by the stand: regions come from force-loaded areas, so ")
            .append("packets are absent and the only players are the carriers a `maps` run is given. ")
            .append("A map is never rendered to a viewer and no tracker sends updates; the profiles drive ")
            .append("the server-side half of both, and a `maps` run without carriers is invalid.\n");
        out.append("- The compute lane cannot be loaded without a bench plugin, so a profile that only ")
            .append("produces world work leaves it idle.\n");
        out.append("- Nothing here says anything about Folia upstream; the baseline is this build with ")
            .append("`scheduler: EDF`.\n");
        Files.writeString(file, out, StandardCharsets.UTF_8);
    }

    private static double number(final Object value) {
        return value instanceof final Number number ? number.doubleValue() : Double.NaN;
    }

    private static void writeMetricTable(
        final StringBuilder out,
        final List<Map<String, Object>> rows,
        final String metric
    ) {
        out.append("| arm | vs | source | n | mean | baseline | delta | 95% CI | margin | verdict |\n");
        out.append("|---|---|---|---|---|---|---|---|---|---|\n");
        for (final Map<String, Object> row : rows) {
            if (!metric.equals(row.get("metric"))) {
                continue;
            }
            out.append("| ").append(row.get("arm"))
                .append(" | ").append(row.get("baseline"))
                .append(" | ").append(row.get("source"))
                .append(" | ").append(row.get("n_arm")).append('/').append(row.get("n_baseline"))
                .append(" | ").append(Artifacts.decimal(number(row.get("arm_mean"))))
                .append(" | ").append(Artifacts.decimal(number(row.get("baseline_mean"))))
                .append(" | ").append(Artifacts.decimal(number(row.get("delta"))))
                .append(" | [").append(Artifacts.decimal(number(row.get("ci_low")))).append(", ")
                .append(Artifacts.decimal(number(row.get("ci_high")))).append(']')
                .append(" | ").append(Artifacts.decimal(number(row.get("margin"))))
                .append(" | ").append(row.get("verdict"))
                .append(" |\n");
        }
        out.append('\n');
    }

    /**
     * One extracted metric and the two possible sources.
     *
     * @param key            artifact column name
     * @param label          human readable name
     * @param higherIsBetter whether an increase is an improvement
     * @param trueExtractor  reads the metric from per-tick events
     * @param proxyExtractor reads the fallback value, or {@code null} when the metric only exists per tick
     */
    private record Metric(
        String key,
        String label,
        boolean higherIsBetter,
        ToDoubleFunction<RunSummary> trueExtractor,
        ToDoubleFunction<RunSummary> proxyExtractor
    ) {
    }

    /**
     * What the analysis produced.
     *
     * @param report      {@code analysis.md}
     * @param table       {@code summary.csv}
     * @param json        {@code summary.json}
     * @param validRuns   number of valid runs used
     * @param invalidRuns number of invalid or refused runs excluded
     * @param gates       pre-registered gate results
     */
    record Result(
        Path report,
        Path table,
        Path json,
        int validRuns,
        int invalidRuns,
        Map<String, String> gates
    ) {
    }
}
