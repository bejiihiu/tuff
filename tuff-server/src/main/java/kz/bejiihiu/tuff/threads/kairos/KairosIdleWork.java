package kz.bejiihiu.tuff.threads.kairos;

import java.util.concurrent.TimeUnit;

/**
 * Knobs of the idle path: what the fund may run while a tick thread has nothing to tick.
 *
 * <p>The path is always on and has two sources. A runner that already holds a region's permit drains
 * that region's intermediate tasks while it waits for the deadline; a runner with no permit at all may
 * take a job from an {@link kz.bejiihiu.tuff.threads.idle.IdleWorkSource}.
 *
 * <p>The limits are the self-protection. {@code sliceMillis} is the most wall clock one piece of idle
 * work may take before the runner goes back to waiting; {@code maxAddedLagMillis} is the most lateness
 * a tick may suffer because of that work before the whole idle path disables itself; and
 * {@code maxSharePercent} caps how much of a one second window may be spent on idle work, so a fund
 * cannot be kept busy warming itself while it has real ticks to run.
 *
 * <p>Read once when the scheduler starts, like every other Kairos knob. Values are validated here so a
 * typo cannot reach a runner.
 *
 * @param sliceMillis        wall clock one idle slice may take, in milliseconds
 * @param maxAddedLagMillis  lateness a tick may suffer from idle work before the path disables itself
 * @param maxSharePercent    share of a one second window idle work may spend, from 0 to 100
 */
public record KairosIdleWork(
    int sliceMillis,
    int maxAddedLagMillis,
    int maxSharePercent
) {

    /**
     * Validates the knobs.
     *
     * @throws IllegalArgumentException if a value is outside its documented range
     */
    public KairosIdleWork {
        if (sliceMillis < 1 || sliceMillis > 100) {
            throw new IllegalArgumentException("sliceMillis must be in [1, 100], got " + sliceMillis);
        }
        if (maxAddedLagMillis < 0 || maxAddedLagMillis > 10_000) {
            throw new IllegalArgumentException(
                "maxAddedLagMillis must be in [0, 10000], got " + maxAddedLagMillis
            );
        }
        if (maxSharePercent < 0 || maxSharePercent > 100) {
            throw new IllegalArgumentException(
                "maxSharePercent must be in [0, 100], got " + maxSharePercent
            );
        }
    }

    /**
     * Creates the knobs of a caller that still passes the removed switches.
     *
     * @param enabled            ignored, the path is always on
     * @param midTick            ignored, a waiting runner always drains its region
     * @param utmiJobs           ignored, a parked runner always takes idle-safe jobs
     * @param sliceMillis        wall clock one idle slice may take
     * @param maxAddedLagMillis  lateness a tick may suffer before the path disables itself
     * @param maxSharePercent    share of a one second window idle work may spend
     * @deprecated the idle path has no master switch and no per-source flags.
     */
    @Deprecated(forRemoval = true)
    public KairosIdleWork(
        final boolean enabled,
        final boolean midTick,
        final boolean utmiJobs,
        final int sliceMillis,
        final int maxAddedLagMillis,
        final int maxSharePercent
    ) {
        this(sliceMillis, maxAddedLagMillis, maxSharePercent);
    }

    /**
     * Returns the shipped knobs: a one millisecond slice, five milliseconds of added lag and a quarter
     * of a one second window.
     *
     * @return the idle knobs of an always-on path, never {@code null}
     */
    public static KairosIdleWork defaults() {
        return new KairosIdleWork(1, 5, 25);
    }

    /**
     * Returns the shipped knobs.
     *
     * @return the same as {@link #defaults()}
     * @deprecated the path has no off mode; this alias only keeps old callers compiling.
     */
    @Deprecated(forRemoval = true)
    public static KairosIdleWork off() {
        return defaults();
    }

    /**
     * Reports whether the idle path is configured.
     *
     * @return always {@code true}
     * @deprecated the path has no master switch.
     */
    @Deprecated(forRemoval = true)
    public boolean enabled() {
        return true;
    }

    /**
     * Reports whether a waiting runner drains its region's intermediate tasks.
     *
     * @return always {@code true}
     * @deprecated the source has no switch.
     */
    @Deprecated(forRemoval = true)
    public boolean midTick() {
        return true;
    }

    /**
     * Reports whether a parked runner takes idle-safe jobs.
     *
     * @return always {@code true}
     * @deprecated the source has no switch; whether a producer exists is a runtime fact.
     */
    @Deprecated(forRemoval = true)
    public boolean utmiJobs() {
        return true;
    }

    /**
     * Reports whether at least one source would actually run under these knobs.
     *
     * @return always {@code true}
     * @deprecated both sources are always selected.
     */
    @Deprecated(forRemoval = true)
    public boolean armed() {
        return true;
    }

    /**
     * Returns the slice in nanoseconds.
     *
     * @return the configured slice, converted
     */
    public long sliceNanos() {
        return TimeUnit.MILLISECONDS.toNanos(this.sliceMillis);
    }

    /**
     * Returns the added lag budget in nanoseconds.
     *
     * @return the configured budget, converted
     */
    public long maxAddedLagNanos() {
        return TimeUnit.MILLISECONDS.toNanos(this.maxAddedLagMillis);
    }
}
