package kz.bejiihiu.tuff.threads.internal.impl.budget;

import java.util.List;
import java.util.Objects;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.internal.impl.pools.PoolProbeRegistryImpl;
import kz.bejiihiu.tuff.threads.internal.spi.PoolObservation;
import kz.bejiihiu.tuff.threads.internal.spi.PoolProbe;
import kz.bejiihiu.tuff.threads.internal.spi.PoolSizeSource;

/**
 * Answers pool sizes from the probes the pool owners attached.
 *
 * <p>One reading per lane, taken from the same probe the sampler calls: the region scheduler's own
 * thread count, Moonrise's own worker and IO arrays. There is no second measurement path on purpose -
 * a ledger sized from a different source than the report would leave an operator with two true but
 * different numbers.
 *
 * <p>The larger of the live and the core count is the answer. A pool that is sized for six threads and
 * currently has four started still holds six threads' worth of the machine, and using the live number
 * would let the ledger hand the same two cores to compute. A pool whose probe is missing, whose pool is
 * not registered or whose probe throws answers {@link PoolSizeSource#UNKNOWN}, never a zero: the caller
 * falls back to the configured number for that lane.
 */
public final class ProbePoolSizes implements PoolSizeSource {

    private final PoolProbeRegistryImpl probes;

    /**
     * Creates the source over the probes of a running layer.
     *
     * @param probes probe registry of the manager
     * @throws NullPointerException if {@code probes} is {@code null}
     */
    public ProbePoolSizes(final PoolProbeRegistryImpl probes) {
        this.probes = Objects.requireNonNull(probes, "probes");
    }

    @Override
    public int threads(final PoolId pool) {
        Objects.requireNonNull(pool, "pool");
        try {
            final List<PoolProbe> attached = this.probes.attached();
            for (final PoolProbe probe : attached) {
                if (probe.pool().equals(pool)) {
                    return sizeOf(probe.observe());
                }
            }
            return UNKNOWN;
        } catch (RuntimeException | LinkageError _) {
            // a probe that cannot answer is "not measured", not "no threads": an exception here must
            // never be read as a free core the ledger is allowed to hand out
            return UNKNOWN;
        }
    }

    private static int sizeOf(final PoolObservation reading) {
        final int live = Math.max(0, reading.aliveThreads());
        final int core = Math.max(0, reading.coreThreads());
        final int size = Math.max(live, core);
        return size > 0 ? size : UNKNOWN;
    }
}
