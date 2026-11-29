package kz.bejiihiu.tuff.compute;

import java.time.Duration;
import java.util.Objects;

/**
 * Configuration of the region relief path.
 *
 * <p>Relief is a separate concern from the generic consumer tree: it has its own in-flight bound, a
 * consumer policy and a core reserve that tick pressure must not take away. It is carried outside
 * {@link ComputeSettings} so an embedder that does not know about relief keeps compiling.
 *
 * <p>Offloading is always on: a region that is behind may hand one pure computation to the pool and
 * apply the result back on its own thread. When the path itself fails - the pool is saturated, the
 * queue is full, the result is stale - the request runs inline instead. That is an error path, not a
 * mode.
 *
 * <p>{@link #reservedCores()} always holds a core back from tick pressure, so the relief consumer has
 * somewhere to run even while the regions are lagging.
 *
 * @param maxInFlightPerRegion accepted requests one region may have outstanding at the same time
 * @param reservedCores        cores the compute pool keeps for relief under tick pressure, at least
 *                             zero
 * @param consumerPolicy       policy of the {@code region-relief} consumer
 */
public record RegionReliefSettings(
    int maxInFlightPerRegion,
    int reservedCores,
    ConsumerPolicy consumerPolicy
) {

    /**
     * Id of the consumer that receives every offloaded relief request.
     */
    public static final String CONSUMER_ID = "region-relief";

    /**
     * Validates the settings.
     *
     * @throws NullPointerException     if {@code consumerPolicy} is {@code null}
     * @throws IllegalArgumentException if the in-flight cap is below one or the reserve is negative
     */
    public RegionReliefSettings {
        Objects.requireNonNull(consumerPolicy, "consumerPolicy");
        if (maxInFlightPerRegion < 1) {
            throw new IllegalArgumentException(
                "maxInFlightPerRegion must be at least 1, got " + maxInFlightPerRegion
            );
        }
        if (reservedCores < 0) {
            throw new IllegalArgumentException("reservedCores must not be negative, got " + reservedCores);
        }
    }

    /**
     * Creates the settings of a caller that still passes the removed offloading switch.
     *
     * @param enabled              ignored, offloading always runs
     * @param maxInFlightPerRegion accepted requests one region may have outstanding
     * @param reservedCores        cores the pool keeps for relief
     * @param consumerPolicy       policy of the {@code region-relief} consumer
     * @deprecated relief has no off switch; the inline path is its failure mode, not a mode.
     */
    @Deprecated(forRemoval = true)
    public RegionReliefSettings(
        final boolean enabled,
        final int maxInFlightPerRegion,
        final int reservedCores,
        final ConsumerPolicy consumerPolicy
    ) {
        this(maxInFlightPerRegion, reservedCores, consumerPolicy);
    }

    /**
     * Reports whether relief work may be offloaded.
     *
     * @return always {@code true}
     * @deprecated the inline path is a fallback, not a configured mode.
     */
    @Deprecated(forRemoval = true)
    public boolean enabled() {
        return true;
    }

    /**
     * Returns the defaults: eight requests per region, one reserved core and the dedicated consumer
     * policy.
     *
     * @return the default relief settings
     */
    public static RegionReliefSettings defaults() {
        return new RegionReliefSettings(8, 1, defaultConsumerPolicy());
    }

    /**
     * Returns the consumer policy relief uses when the configuration does not override it.
     *
     * <p>A quarter of the execution capacity, at most sixty four queued requests, refusal instead of
     * eviction and a two second queue wait: relief work is only useful if it is fresh, so a request
     * that waited longer runs inline instead of arriving late.
     *
     * @return the default consumer policy
     */
    public static ConsumerPolicy defaultConsumerPolicy() {
        return new ConsumerPolicy(
            ConsumerPolicy.ConcurrencyLimit.relative(0.25d),
            64,
            0.5d,
            OverflowPolicy.REJECT,
            Duration.ofSeconds(2L)
        );
    }

    /**
     * Returns the reserve that is held back from tick pressure.
     *
     * @return the effective reserve in cores, never negative
     */
    public int effectiveReservedCores() {
        return this.reservedCores;
    }

    /**
     * Returns a copy with a different consumer policy.
     *
     * @param policy replacement policy
     * @return the new settings
     * @throws NullPointerException if {@code policy} is {@code null}
     */
    public RegionReliefSettings withConsumerPolicy(final ConsumerPolicy policy) {
        return new RegionReliefSettings(this.maxInFlightPerRegion, this.reservedCores, policy);
    }

    /**
     * Policy of the per-region overrun trigger.
     *
     * <p>The trigger is the decision "this region is behind, ask the registered work units for help".
     * It watches the scheduler independent tick feed, so it does not care which scheduler ran the body,
     * and it keeps independent counters per region.
     *
     * <p>Two kinds of limits keep it from thrashing. Hysteresis: a window opens after
     * {@link #enterOverruns()} consecutive overrun bodies and closes after {@link #exitCalm()}
     * consecutive calm ones. Rate: a closed window stays closed for {@link #cooldown()}, and one region
     * may open at most {@link #maxWindows()} windows inside {@link #rateWindow()}.
     *
     * <p>The trigger always runs; it opens nothing until a subsystem registers a work unit. See the
     * region relief documentation for the exact predicate.
     *
     * @param overrun       body duration, or start lag, that counts as an overrun
     * @param enterOverruns consecutive overrun bodies that open a window
     * @param exitCalm      consecutive calm bodies that close an open window
     * @param cooldown      time a region must stay calm after a window closed before the next one
     * @param maxWindows    windows one region may open inside one rate window
     * @param rateWindow    length of the sliding rate window of one region
     * @param staleAfter    silence after which a region's trigger state is forgotten
     */
    public record Trigger(
        Duration overrun,
        int enterOverruns,
        int exitCalm,
        Duration cooldown,
        int maxWindows,
        Duration rateWindow,
        Duration staleAfter
    ) {

        /**
         * Validates the policy.
         *
         * @throws NullPointerException     if a duration is {@code null}
         * @throws IllegalArgumentException if a duration is not usable or a count is below one
         */
        public Trigger {
            Objects.requireNonNull(overrun, "overrun");
            Objects.requireNonNull(cooldown, "cooldown");
            Objects.requireNonNull(rateWindow, "rateWindow");
            Objects.requireNonNull(staleAfter, "staleAfter");
            if (overrun.isZero() || overrun.isNegative()) {
                throw new IllegalArgumentException("overrun must be positive, got " + overrun);
            }
            if (enterOverruns < 1) {
                throw new IllegalArgumentException("enterOverruns must be at least 1, got " + enterOverruns);
            }
            if (exitCalm < 1) {
                throw new IllegalArgumentException("exitCalm must be at least 1, got " + exitCalm);
            }
            if (cooldown.isNegative()) {
                throw new IllegalArgumentException("cooldown must not be negative, got " + cooldown);
            }
            if (maxWindows < 1) {
                throw new IllegalArgumentException("maxWindows must be at least 1, got " + maxWindows);
            }
            if (rateWindow.isZero() || rateWindow.isNegative()) {
                throw new IllegalArgumentException("rateWindow must be positive, got " + rateWindow);
            }
            if (staleAfter.isZero() || staleAfter.isNegative()) {
                throw new IllegalArgumentException("staleAfter must be positive, got " + staleAfter);
            }
        }

        /**
         * Creates the trigger policy of a caller that still passes the removed switch.
         *
         * @param enabled       ignored, the trigger always runs
         * @param overrun       body duration or start lag that counts as an overrun
         * @param enterOverruns consecutive overrun bodies that open a window
         * @param exitCalm      consecutive calm bodies that close an open window
         * @param cooldown      time a region must stay calm before the next window
         * @param maxWindows    windows one region may open inside one rate window
         * @param rateWindow    length of the sliding rate window
         * @param staleAfter    silence after which a region's state is forgotten
         * @deprecated the trigger has no off switch; a region without work units simply has nothing to
         *     open a window for.
         */
        @Deprecated(forRemoval = true)
        public Trigger(
            final boolean enabled,
            final Duration overrun,
            final int enterOverruns,
            final int exitCalm,
            final Duration cooldown,
            final int maxWindows,
            final Duration rateWindow,
            final Duration staleAfter
        ) {
            this(overrun, enterOverruns, exitCalm, cooldown, maxWindows, rateWindow, staleAfter);
        }

        /**
         * Reports whether overrun bodies may open a relief window.
         *
         * @return always {@code true}
         * @deprecated the trigger has no off switch.
         */
        @Deprecated(forRemoval = true)
        public boolean enabled() {
            return true;
        }

        /**
         * Returns the defaults: forty millisecond bodies, three overruns to open, six calm ticks to
         * close, a thirty second cooldown and four windows per five minutes.
         *
         * @return the default trigger policy
         */
        public static Trigger defaults() {
            return new Trigger(
                Duration.ofMillis(40L),
                3,
                6,
                Duration.ofSeconds(30L),
                4,
                Duration.ofMinutes(5L),
                Duration.ofSeconds(10L)
            );
        }
    }
}
