package kz.bejiihiu.tuff.async.container;

import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counters of the offloaded container slot diff.
 *
 * <p>Every counter answers one question an operator actually asks about this path: is it being used
 * ({@code captures}, {@code applied}, {@code warmUps}), is it failing and falling back
 * ({@code inlineFallbacks}, {@code staleDrops}, {@code rejected}), and how much packet work it produced
 * ({@code updates}, {@code packets}, {@code bytes}).
 *
 * <p>The counters are cumulative for the process and are read as deltas by tests, exactly like the
 * recipe cache tally. They are written from region threads and read from the command thread, so they
 * are adders rather than plain fields.
 */
public final class ContainerSyncMetrics {

    private final LongAdder captures = new LongAdder();
    private final LongAdder applied = new LongAdder();
    private final LongAdder warmUps = new LongAdder();
    private final LongAdder inlineFallbacks = new LongAdder();
    private final LongAdder staleDrops = new LongAdder();
    private final LongAdder rejected = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder updates = new LongAdder();
    private final LongAdder bytes = new LongAdder();

    /**
     * Records that one capture was handed to the pool.
     */
    void capture() {
        this.captures.increment();
    }

    /**
     * Records that one computed result was applied and sent.
     *
     * @param packetCount  packets the result sent
     * @param payloadBytes payload bytes those packets carry
     */
    void applied(final int packetCount, final long payloadBytes) {
        this.applied.increment();
        this.updates.add(packetCount);
        this.bytes.add(payloadBytes);
    }

    /**
     * Records a broadcast with nothing to apply because the menu had not submitted a capture yet.
     */
    void warmUp() {
        this.warmUps.increment();
    }

    /**
     * Records a tick the region had to run the synchronous path itself because the async one could not
     * serve it.
     */
    void inlineFallback() {
        this.inlineFallbacks.increment();
    }

    /**
     * Records a computed result that arrived too late to be usable.
     */
    void staleDrop() {
        this.staleDrops.increment();
    }

    /**
     * Records a submission the pool refused.
     */
    void rejected() {
        this.rejected.increment();
    }

    /**
     * Records a capture the pool could not compute.
     */
    void failed() {
        this.failed.increment();
    }

    /**
     * Reads the counters.
     *
     * @return one consistent-enough snapshot for the report
     */
    public Snapshot snapshot() {
        return new Snapshot(
            this.captures.sum(),
            this.applied.sum(),
            this.warmUps.sum(),
            this.inlineFallbacks.sum(),
            this.staleDrops.sum(),
            this.rejected.sum(),
            this.failed.sum(),
            this.updates.sum(),
            this.bytes.sum()
        );
    }

    /**
     * One reading of the counters.
     *
     * @param captures        captures handed to the pool
     * @param applied         computed results applied on the region
     * @param warmUps         broadcasts with nothing to apply because the menu had not captured yet
     * @param inlineFallbacks ticks that ran the synchronous path instead
     * @param staleDrops      results dropped because the menu moved on
     * @param rejected        submissions the pool refused
     * @param failed          captures the pool could not compute
     * @param packets         slot update packets sent by the offloaded path
     * @param bytes           payload bytes of those packets
     */
    public record Snapshot(
        long captures,
        long applied,
        long warmUps,
        long inlineFallbacks,
        long staleDrops,
        long rejected,
        long failed,
        long packets,
        long bytes
    ) {

        /**
         * Renders the block the command prints under the consumer table.
         *
         * @return the report lines
         */
        public List<String> lines() {
            return List.of(
                "  container slot diff: " + this.captures + " capture(s), " + this.applied + " applied, "
                    + this.warmUps + " warm-up(s), " + this.inlineFallbacks + " inline fallback(s), "
                    + this.staleDrops + " stale, " + this.rejected + " rejected, " + this.failed + " failed",
                "    " + this.packets + " slot packet(s), " + this.bytes + " byte(s) assembled off the region"
            );
        }
    }
}
