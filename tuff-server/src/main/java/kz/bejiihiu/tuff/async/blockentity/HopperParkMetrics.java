package kz.bejiihiu.tuff.async.blockentity;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters of the hopper park and of the ownership rule.
 *
 * <p>Three questions an operator asks about this path: is it used ({@link #parks} entered, and how
 * many ticks they covered, split by why the hopper was allowed to sleep), what woke a hopper up
 * ({@link WakeReason}), and how often a hopper was kept out of another region's position
 * ({@link #refused}).
 *
 * <p>Written from region threads, read from the command thread, so the counters are adders.
 */
public final class HopperParkMetrics {

    private static final HopperParkMetrics INSTANCE = new HopperParkMetrics();

    private final LongAdder parks = new LongAdder();
    private final LongAdder parkedFullTicks = new LongAdder();
    private final LongAdder parkedEmptyTicks = new LongAdder();
    private final Map<WakeReason, LongAdder> wakes = new EnumMap<>(WakeReason.class);
    private final LongAdder refused = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final AtomicBoolean failureLogged = new AtomicBoolean();

    /**
     * Creates an empty set of counters.
     */
    private HopperParkMetrics() {
        for (final WakeReason reason : WakeReason.values()) {
            this.wakes.put(reason, new LongAdder());
        }
    }

    /**
     * Records that a hopper went to sleep. The tick it went to sleep in is a skipped tick too.
     *
     * @param kind the park the hopper decided on
     */
    static void park(final byte kind) {
        INSTANCE.parks.increment();
        parkedTick(kind);
    }

    /**
     * Records one tick a hopper did not run.
     *
     * @param kind the park the hopper is in
     */
    static void parkedTick(final byte kind) {
        if (kind == HopperPark.PARKED_FULL) {
            INSTANCE.parkedFullTicks.increment();
        } else {
            INSTANCE.parkedEmptyTicks.increment();
        }
    }

    /**
     * Records that something the hopper depends on moved, so it runs its vanilla tick again.
     *
     * @param reason what moved
     */
    static void woke(final WakeReason reason) {
        INSTANCE.wakes.get(reason).increment();
    }

    /**
     * Records a position whose container read was refused because the position belongs to another region.
     */
    static void refusedPosition() {
        INSTANCE.refused.increment();
    }

    /**
     * Records a throw out of the hook. The hopper ran its vanilla tick instead, and the throw is logged
     * once per process: a block entity ticker that throws loses the block entity, so this counter is a
     * bug report, not a normal path.
     *
     * @param failure what the hook tripped over
     */
    static void failed(final Throwable failure) {
        if (INSTANCE.failureLogged.compareAndSet(false, true)) {
            HopperPark.logFailure(failure);
        }
        INSTANCE.failures.increment();
    }

    /**
     * Reads the counters.
     *
     * @return one snapshot for the report
     */
    static Snapshot snapshot() {
        final Map<WakeReason, Long> byReason = new EnumMap<>(WakeReason.class);
        for (final Map.Entry<WakeReason, LongAdder> entry : INSTANCE.wakes.entrySet()) {
            byReason.put(entry.getKey(), entry.getValue().sum());
        }
        return new Snapshot(
            INSTANCE.parks.sum(),
            INSTANCE.parkedFullTicks.sum(),
            INSTANCE.parkedEmptyTicks.sum(),
            byReason,
            INSTANCE.refused.sum(),
            INSTANCE.failures.sum()
        );
    }

    /**
     * Renders the block {@code /tuff compute consumers} prints for this path.
     *
     * @return the report line
     */
    public static List<String> reportLines() {
        return snapshot().lines();
    }

    /**
     * What told a parked hopper to look again.
     */
    public enum WakeReason {

        /** The hopper is on a cooldown again, so vanilla has something to do on its own. */
        COOLDOWN("cooldown"),

        /** The hopper is switched off by redstone. */
        DISABLED("disabled"),

        /** The hopper's own slots were written: a player, a hopper, a loot table. */
        OWN("own slots"),

        /** The container above the hopper changed, so it may have something to pull. */
        SOURCE("source"),

        /** The container the hopper pushes into changed, so it may have room again. */
        DESTINATION("destination"),

        /** An item was dropped into the hopper block itself. */
        ITEM_ENTERED("item entered"),

        /** The hopper was not ticked for a whole region tick, so the change list it would have read is gone. */
        TICK_GAP("tick gap"),

        /**
         * The hopper's own slots no longer match the park: a plugin wrote through {@code Container#setItem}
         * or the Bukkit inventory view, which does not call {@code setChanged}.
         */
        CONTENTS("contents"),

        /** A loot table, a check interval or a container search listener appeared while the hopper slept. */
        RULES("rules");

        private final String label;

        WakeReason(final String label) {
            this.label = label;
        }

        /**
         * Returns the label the command prints for this reason.
         *
         * @return a lower case label
         */
        public String label() {
            return this.label;
        }
    }

    /**
     * One reading of the counters.
     *
     * @param parks             times a hopper went to sleep
     * @param parkedFullTicks   ticks skipped by a full hopper with a full destination
     * @param parkedEmptyTicks  ticks skipped by an empty hopper under an empty container
     * @param wakes             wake-ups, by what moved
     * @param refused           reads refused because the position belongs to another region
     * @param failures          throws out of the hook
     */
    public record Snapshot(
        long parks,
        long parkedFullTicks,
        long parkedEmptyTicks,
        Map<WakeReason, Long> wakes,
        long refused,
        long failures
    ) {

        /**
         * Renders the line the command prints under the consumer table.
         *
         * @return the report line
         */
        public List<String> lines() {
            long wakeTotal = 0L;
            for (final Long count : this.wakes.values()) {
                wakeTotal += count;
            }
            return List.of(
                "  hopper park: " + this.parks + " park(s) entered, "
                    + (this.parkedFullTicks + this.parkedEmptyTicks) + " tick(s) skipped ("
                    + this.parkedFullTicks + " full, " + this.parkedEmptyTicks + " empty), "
                    + wakeTotal + " wake-up(s) (" + this.describeWakes() + "), "
                    + this.refused + " foreign position(s) refused, "
                    + this.failures + " hook failure(s)"
            );
        }

        private String describeWakes() {
            final StringBuilder out = new StringBuilder();
            for (final WakeReason reason : WakeReason.values()) {
                final long count = this.wakes.getOrDefault(reason, 0L);
                if (count == 0L) {
                    continue;
                }
                if (out.length() > 0) {
                    out.append(", ");
                }
                out.append(String.format(Locale.ROOT, "%d %s", count, reason.label()));
            }
            return out.length() == 0 ? "none" : out.toString();
        }
    }
}
