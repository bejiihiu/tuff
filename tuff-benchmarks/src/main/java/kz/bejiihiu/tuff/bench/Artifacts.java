package kz.bejiihiu.tuff.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Writes the per-run artifact set: the raw series, the console snapshots and the run report.
 *
 * <p>Columns are stable and snake case, one fact per column, no aggregation in the CSV. The report is
 * rendered from the same objects the CSVs were written from, so a quote in the report can always be
 * traced back to a row.
 *
 * <p>The report always states what could not be measured. A stand that quietly omits a metric is worse
 * than one that names the gap.
 */
final class Artifacts {

    private static final String SAMPLES_HEADER =
        "run_id,seq,phase,epoch_ms,elapsed_ms,regions,avg_mspt_5s,max_mspt_5s,avg_mspt_15s,"
            + "max_mspt_15s,min_tps,lag_pct,lagging_regions,entities,players,chunks";

    private static final String TICKS_HEADER =
        "run_id,seq,epoch_ms,elapsed_ms,region_id,tick_id,origin,scheduled_start_ns,start_ns,end_ns,"
            + "lag_ns,lag_exact,missed_periods,catch_up,skipped,executed_ns,hard_miss";

    private static final String FUND_HEADER =
        "run_id,seq,epoch_ms,elapsed_ms,min,live,target,max,queued,awaiting,executing,overdue,"
            + "spawned,retired,source";

    private Artifacts() {
    }

    /**
     * Writes the per-tick series read from the scheduler's own JFR events.
     *
     * @param file            destination
     * @param runId           run identifier
     * @param perTick         tick events of the measurement window
     * @param windowStartEpoch start of the window, epoch milliseconds
     * @throws IOException if the file cannot be written
     */
    static void writeTicks(
        final Path file,
        final String runId,
        final JfrTicks.Result perTick,
        final long windowStartEpoch
    ) throws IOException {
        final StringBuilder out = new StringBuilder(4_096);
        out.append(TICKS_HEADER).append('\n');
        final long origin = perTick.ticks().isEmpty() ? windowStartEpoch : perTick.ticks().getFirst().epochMillis();
        long seq = 0L;
        for (final JfrTicks.Tick tick : perTick.ticks()) {
            out.append(escape(runId)).append(',')
                .append(seq++).append(',')
                .append(tick.epochMillis()).append(',')
                .append(tick.epochMillis() - origin).append(',')
                .append(tick.regionId()).append(',')
                .append(tick.tickId()).append(',')
                .append(escape(tick.origin())).append(',')
                .append(tick.scheduledStartNanos()).append(',')
                .append(tick.startNanos()).append(',')
                .append(tick.endNanos()).append(',')
                .append(tick.lagNanos()).append(',')
                .append(tick.lagExact() ? 1 : 0).append(',')
                .append(tick.missedPeriods()).append(',')
                .append(tick.catchUpTicks()).append(',')
                .append(tick.skipped()).append(',')
                .append(tick.executedNanos()).append(',')
                .append(tick.hardMiss(JfrTicks.TICK_PERIOD_NANOS) ? 1 : 0)
                .append('\n');
        }
        write(file, out);
    }

    /**
     * Writes the fund series: supervisor passes when they exist, the console samples otherwise.
     *
     * @param file           destination
     * @param runId          run identifier
     * @param perTick        per-tick result, carrying the fund passes
     * @param samples        console samples of the run
     * @throws IOException if the file cannot be written
     */
    static void writeFund(
        final Path file,
        final String runId,
        final JfrTicks.Result perTick,
        final List<Sample> samples
    ) throws IOException {
        final StringBuilder out = new StringBuilder(4_096);
        out.append(FUND_HEADER).append('\n');
        if (!perTick.fund().isEmpty()) {
            final long origin = perTick.fund().getFirst().epochMillis();
            long seq = 0L;
            for (final JfrTicks.Fund pass : perTick.fund()) {
                out.append(escape(runId)).append(',')
                    .append(seq++).append(',')
                    .append(pass.epochMillis()).append(',')
                    .append(pass.epochMillis() - origin).append(',')
                    .append(pass.min()).append(',')
                    .append(pass.live()).append(',')
                    .append(pass.target()).append(',')
                    .append(pass.max()).append(',')
                    .append(pass.queued()).append(',')
                    .append(pass.awaiting()).append(',')
                    .append(pass.executing()).append(',')
                    .append(pass.overdue()).append(',')
                    .append(pass.spawned()).append(',')
                    .append(pass.retired()).append(',')
                    .append("jfr")
                    .append('\n');
            }
        } else {
            for (final Sample sample : samples) {
                final Sample.FundSample fund = sample.fund();
                if (!fund.present()) {
                    continue;
                }
                out.append(escape(runId)).append(',')
                    .append(sample.seq()).append(',')
                    .append(sample.epochMillis()).append(',')
                    .append(sample.elapsedMillis()).append(',')
                    .append(fund.min()).append(',')
                    .append(fund.live()).append(',')
                    .append(fund.target()).append(',')
                    .append(fund.max()).append(',')
                    .append(fund.queued()).append(',')
                    .append(fund.awaiting()).append(',')
                    .append(fund.executing()).append(',')
                    .append(fund.overdue()).append(',')
                    .append(fund.spawned()).append(',')
                    .append(fund.retired()).append(',')
                    .append("sample")
                    .append('\n');
            }
        }
        write(file, out);
    }

    /**
     * Writes the per-sample region aggregate.
     *
     * @param file  destination
     * @param runId run identifier
     * @param samples samples of the run
     * @throws IOException if the file cannot be written
     */
    static void writeSamples(final Path file, final String runId, final List<Sample> samples) throws IOException {
        final StringBuilder out = new StringBuilder(4_096);
        out.append(SAMPLES_HEADER).append('\n');
        for (final Sample sample : samples) {
            final Sample.RegionSample region = sample.region();
            out.append(escape(runId)).append(',')
                .append(sample.seq()).append(',')
                .append(sample.phase()).append(',')
                .append(sample.epochMillis()).append(',')
                .append(sample.elapsedMillis()).append(',')
                .append(region.regions()).append(',')
                .append(number(region.averageMspt5s())).append(',')
                .append(number(region.maximumMspt5s())).append(',')
                .append(number(region.averageMspt15s())).append(',')
                .append(number(region.maximumMspt15s())).append(',')
                .append(number(region.minimumTps())).append(',')
                .append(region.lagPercent()).append(',')
                .append(region.laggingRegions()).append(',')
                .append(region.entities()).append(',')
                .append(region.players()).append(',')
                .append(region.chunks())
                .append('\n');
        }
        write(file, out);
    }

    /**
     * Writes the raw console block of selected samples.
     *
     * <p>Every measurement sample would be a lot of duplicated log; the first and last sample of each
     * phase plus every tenth sample are kept, which is enough to audit a report.
     *
     * @param directory snapshot directory
     * @param result    parsed samples with raw blocks
     * @param phase     phase to keep
     * @throws IOException if a file cannot be written
     */
    static void writeSnapshots(
        final Path directory,
        final SampleParser.Result result,
        final String phase
    ) throws IOException {
        Files.createDirectories(directory);
        final List<Sample> samples = result.samples().stream()
            .filter(sample -> sample.phase().equals(phase))
            .toList();
        for (int index = 0; index < samples.size(); ++index) {
            final boolean boundary = index == 0 || index == samples.size() - 1;
            if (!boundary && index % 10 != 0) {
                continue;
            }
            final Sample sample = samples.get(index);
            final String name = String.format(Locale.ROOT, "%05d-%s.txt", sample.seq(), sample.phase());
            write(directory.resolve(name), new StringBuilder().append(String.join("\n", sample.raw())).append('\n'));
        }
    }

    /**
     * Renders the report of one run.
     *
     * @param file    destination
     * @param summary computed summary
     * @param jfr     JFR facts
     * @param guardrails guardrail findings
     * @param flags   JVM flags the server ran with
     * @throws IOException if the file cannot be written
     */
    static void writeRunReport(
        final Path file,
        final RunSummary summary,
        final JfrFacts.Facts jfr,
        final Guardrails.Result guardrails,
        final List<String> flags
    ) throws IOException {
        final StringBuilder out = new StringBuilder(8_192);
        out.append("# Run ").append(summary.runId()).append("\n\n");
        out.append("Generated by the bench harness; do not edit by hand.\n\n");
        out.append("| | |\n|---|---|\n");
        row(out, "arm", summary.arm() + " (" + summary.scheduler() + ')');
        row(out, "profile", summary.profile());
        row(out, "bench id", summary.benchId());
        row(out, "git head", summary.gitHead());
        row(out, "jar sha256", summary.jarSha256());
        row(out, "jdk", summary.jdk());
        row(out, "host", summary.hostTag());
        row(out, "region threads", summary.threads() + ", ceiling " + summary.maxThreads());
        row(out, "warm-up / measurement", summary.warmupSeconds() + " s / " + summary.measureSeconds() + " s");
        row(out, "sample interval", summary.sampleMillis() + " ms");
        row(out, "exit code", Integer.toString(summary.exitCode()));
        row(out, "graceful stop", seconds(summary.stopSeconds()));
        out.append('\n');

        out.append("## Primary metric\n\n");
        out.append("Definition: ").append(summary.hardMissDefinition()).append(".\n\n");
        out.append("Source: `").append(summary.hardMissSource()).append("`");
        if (summary.perTickRequested() && summary.ticks() > 0) {
            out.append(" - the scheduler's own per-tick JFR events.");
        } else if (summary.perTickRequested()) {
            out.append(" - per-tick events were requested but absent, so the sampled fallback was used.");
        } else {
            out.append(" - this arm has no per-tick event source, so the sampled fallback was used.");
        }
        out.append("\n\n");
        out.append("| metric | value |\n|---|---|\n");
        if (summary.ticks() > 0) {
            row(out, "ticks in window", Integer.toString(summary.ticks()));
            row(out, "tick origin", summary.tickOrigin());
            row(out, "hard miss ticks", Integer.toString(summary.hardMissTicks()));
            row(out, "hard miss share", percent(summary.hardMissShare()));
            row(out, "skipped periods", Long.toString(summary.skippedPeriods()));
            row(out, "catch-up ticks", Long.toString(summary.catchUpTicks()));
            row(out, "lag p50", nanos(summary.lagP50Nanos()));
            row(out, "lag p95", nanos(summary.lagP95Nanos()));
            row(out, "lag p99", nanos(summary.lagP99Nanos()));
            row(out, "lag p99.9", nanos(summary.lagP999Nanos()));
            row(out, "lag max", nanos(summary.lagMaxNanos()));
            row(out, "tick body p99", nanos(summary.tickMsptP99Nanos()));
            row(out, "fund passes", Integer.toString(summary.fundPasses()));
            out.append("| sampled fallback share | ").append(percent(summary.proxyHardMissShare())).append(" |\n");
        } else {
            row(out, "samples in window", Integer.toString(summary.samples()));
            row(out, "hard miss samples", Integer.toString(summary.hardMissSamples()));
            row(out, "hard miss share", percent(summary.hardMissShare()));
            row(out, "late sample share", percent(summary.lateShare()));
        }
        out.append('\n');

        out.append("## Secondary metrics\n\n");
        out.append("| metric | value |\n|---|---|\n");
        row(out, "lowest region TPS", decimal(summary.tpsMin()));
        row(out, "median region TPS", decimal(summary.tpsP50()));
        row(out, "avg MSPT p50", millis(summary.msptAverageP50()));
        row(out, "avg MSPT p95", millis(summary.msptAverageP95()));
        row(out, "avg MSPT p99", millis(summary.msptAverageP99()));
        row(out, "worst tick p99", millis(summary.msptPeakP99()));
        row(out, "worst tick max", millis(summary.msptPeakMax()));
        row(out, "lagging region share p95", percent(summary.lagPercentP95() / 100.0d));
        row(out, "regions (median)", decimal(summary.regionsMedian()));
        row(out, "entities (median)", decimal(summary.entitiesMedian()));
        row(out, "chunks (median)", decimal(summary.chunksMedian()));
        row(out, "fund live median / max", decimal(summary.fundLiveMedian()) + " / " + decimal(summary.fundLiveMax()));
        row(out, "fund queued max", decimal(summary.fundQueuedMax()));
        row(out, "fund overdue max", decimal(summary.fundOverdueMax()));
        row(out, "spawn / retire in window", decimal(summary.spawnDelta()) + " / " + decimal(summary.retireDelta()));
        row(out, "thread seconds", decimal(summary.threadSeconds()));
        out.append('\n');

        out.append("## JVM window facts\n\n");
        if (jfr.present()) {
            out.append("| metric | value |\n|---|---|\n");
            row(out, "JVM user CPU (fraction)", decimal(summary.cpuUser()));
            row(out, "JVM system CPU (fraction)", decimal(summary.cpuSystem()));
            row(out, "GC pauses", Long.toString(jfr.gcCount()));
            row(out, "GC pause total", millis(summary.gcPauseMillis()));
            row(out, "GC pause p99", millis(summary.gcPauseP99Millis()));
            row(out, "heap used max (at GC)", decimal(summary.heapUsedMaxMb()) + " MiB");
            row(out, "threads started / ended", decimal(summary.threadStarts()) + " / " + decimal(summary.threadEnds()));
            if (jfr.gcCount() == 0L) {
                out.append("\nNo GC paused in the measurement window, so no pause or heap-at-GC fact exists; ")
                    .append("the zeros above are real, the n/a entries are not zeros.\n");
            }
            out.append("\nTop execution-sample threads:\n\n");
            jfr.topThreads().forEach((name, count) -> out.append("- ").append(name).append(": ").append(count).append('\n'));
        } else {
            out.append("JFR recording unavailable: ").append(jfr.reason()).append('\n');
        }
        out.append('\n');

        out.append("## Guardrails and validity\n\n");
        out.append(summary.valid() ? "The run is valid.\n\n" : "The run is invalid.\n\n");
        if (!summary.invalidReasons().isEmpty()) {
            out.append("Reasons:\n\n");
            for (final String reason : summary.invalidReasons()) {
                out.append("- `").append(reason).append('`');
                final String evidence = guardrails.evidence().get(reason);
                if (evidence != null) {
                    out.append(": ").append(evidence);
                }
                out.append('\n');
            }
            out.append('\n');
        }

        out.append("## What is not observable in this setup\n\n");
        if (summary.ticks() > 0) {
            out.append("- The per-tick events come from the scheduler, so they exist only on arms that run it; "
                + "an arm recorded with the per-tick switch off falls back to the sampled aggregate.\n");
        } else {
            out.append("- This run has no per-tick source, so the primary metric is the sampled aggregate: "
                + "`min TPS < 19.5` or a 50 ms tick over a five second window.\n");
        }
        out.append("- No client bots are started by the stand: regions come from force-loaded areas, so "
            + "packets are absent and the only players are the carriers a `maps` run is given. A map is "
            + "never rendered to a viewer and no tracker sends updates, so the run measures the server-side "
            + "half of both; a `maps` run without its carriers is invalid, never silently empty.\n");
        out.append("- The compute lane cannot be loaded without a bench plugin; a profile that only produces "
            + "world work leaves it idle.\n");
        out.append("- The profile is checked against its plan (regions, entities, chunks); a run whose load did "
            + "not appear is invalid, not quiet.\n\n");

        out.append("## Files\n\n");
        out.append("- `manifest.json` - frozen environment and window boundaries\n");
        out.append("- `server.log` - captured console output\n");
        out.append("- `gc.log` - JVM GC log\n");
        out.append("- `jfr/recording.jfr` - profiling recording\n");
        out.append("- `ticks.csv` - one row per executed tick, from the scheduler's JFR events\n");
        out.append("- `samples.csv` - per-sample region aggregate from the console\n");
        out.append("- `fund.csv` - one row per supervisor pass, or the console samples when events are absent\n");
        out.append("- `snapshots/` - raw console blocks of selected samples\n");
        out.append("- `os/` - thread dumps taken during the run\n");
        out.append("- `summary.json` - the numbers above, machine readable\n\n");
        out.append("JVM flags:\n\n```text\n").append(String.join("\n", flags)).append("\n```\n");
        write(file, out);
    }

    /**
     * Renders a table row, flattening newlines so the markdown stays a table.
     *
     * @param out   builder
     * @param key   left column
     * @param value right column
     */
    static void row(final StringBuilder out, final String key, final String value) {
        out.append("| ").append(key).append(" | ").append(value.replace('|', '/')).append(" |\n");
    }

    /**
     * Formats a number with three decimals, or {@code n/a}.
     *
     * @param value value
     * @return the text
     */
    static String decimal(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.3f", value) : "n/a";
    }

    /**
     * Formats milliseconds.
     *
     * @param value milliseconds
     * @return the text
     */
    static String millis(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.3f ms", value) : "n/a";
    }

    /**
     * Formats nanoseconds as milliseconds.
     *
     * @param value nanoseconds
     * @return the text
     */
    static String nanos(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.3f ms", value / 1_000_000.0d) : "n/a";
    }

    /**
     * Formats seconds.
     *
     * @param value seconds
     * @return the text
     */
    static String seconds(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.3f s", value) : "n/a";
    }

    /**
     * Formats a share.
     *
     * @param value share in {@code [0, 1]}
     * @return the text
     */
    static String percent(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.2f%%", value * 100.0d) : "n/a";
    }

    private static String number(final double value) {
        return Double.isFinite(value) ? String.format(Locale.ROOT, "%.4f", value) : "";
    }

    private static String escape(final String value) {
        return value.indexOf(',') >= 0 || value.indexOf('"') >= 0
            ? '"' + value.replace("\"", "\"\"") + '"'
            : value;
    }

    private static void write(final Path file, final CharSequence content) throws IOException {
        final Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, content, StandardCharsets.UTF_8);
    }

    /**
     * Returns the sample file of a run.
     *
     * @param runDir run directory
     * @return {@code ticks.csv}
     */
    static Path ticks(final Path runDir) {
        return runDir.resolve("ticks.csv");
    }

    /**
     * Returns the fund file of a run.
     *
     * @param runDir run directory
     * @return {@code fund.csv}
     */
    static Path fund(final Path runDir) {
        return runDir.resolve("fund.csv");
    }

    /**
     * Returns the summary file of a run.
     *
     * @param runDir run directory
     * @return {@code summary.json}
     */
    static Path summary(final Path runDir) {
        return runDir.resolve("summary.json");
    }

    /**
     * Returns the report file of a run.
     *
     * @param runDir run directory
     * @return {@code analysis.md}
     */
    static Path report(final Path runDir) {
        return runDir.resolve("analysis.md");
    }

    /**
     * Returns the manifest file of a run.
     *
     * @param runDir run directory
     * @return {@code manifest.json}
     */
    static Path manifest(final Path runDir) {
        return runDir.resolve("manifest.json");
    }
}
