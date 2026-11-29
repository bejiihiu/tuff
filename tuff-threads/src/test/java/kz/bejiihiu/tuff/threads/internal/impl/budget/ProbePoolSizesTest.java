package kz.bejiihiu.tuff.threads.internal.impl.budget;

import java.util.List;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.PoolKind;
import kz.bejiihiu.tuff.threads.PoolSpec;
import kz.bejiihiu.tuff.threads.internal.impl.pools.PoolProbeRegistryImpl;
import kz.bejiihiu.tuff.threads.internal.spi.PoolObservation;
import kz.bejiihiu.tuff.threads.internal.spi.PoolProbe;
import kz.bejiihiu.tuff.threads.internal.spi.PoolSizeSource;
import kz.bejiihiu.tuff.threads.internal.testing.FakePoolRegistry;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Locks how a pool's own probe becomes a deduction.
 */
class ProbePoolSizesTest {

    @Test
    void aPoolAnswersWithTheLargerOfItsLiveAndItsCoreCount() {
        final ProbePoolSizes sizes = sizes(fake(PoolId.CHUNK_WORKER, 3, 6));

        assertEquals(6, sizes.threads(PoolId.CHUNK_WORKER), "the pool is sized for six threads even with three up");
    }

    @Test
    void aRunningPoolAnswersWithItsLiveCount() {
        final ProbePoolSizes sizes = sizes(fake(PoolId.REGION_EXECUTION, 4, 0));

        assertEquals(4, sizes.threads(PoolId.REGION_EXECUTION));
    }

    @Test
    void aPoolWithoutAProbeIsUnknownNotZero() {
        final ProbePoolSizes sizes = sizes(fake(PoolId.REGION_EXECUTION, 4, 0));

        assertEquals(
            PoolSizeSource.UNKNOWN,
            sizes.threads(PoolId.CHUNK_IO),
            "no probe means 'not measured yet', and a zero would hand the cores out twice"
        );
    }

    @Test
    void anEmptyPoolIsUnknownNotZero() {
        final ProbePoolSizes sizes = sizes(fake(PoolId.CHUNK_IO, 0, 0));

        assertEquals(PoolSizeSource.UNKNOWN, sizes.threads(PoolId.CHUNK_IO));
    }

    @Test
    void aProbeThatBlowsUpIsUnknownRatherThanAFreeCore() {
        final FakePoolRegistry pools = new FakePoolRegistry();
        register(pools, PoolId.CHUNK_WORKER);
        final PoolProbeRegistryImpl probes = new PoolProbeRegistryImpl(pools);
        probes.attach(new PoolProbe() {
            @Override
            public PoolId pool() {
                return PoolId.CHUNK_WORKER;
            }

            @Override
            public PoolObservation observe() {
                throw new IllegalStateException("the pool halted");
            }
        });

        assertEquals(PoolSizeSource.UNKNOWN, new ProbePoolSizes(probes).threads(PoolId.CHUNK_WORKER));
    }

    private static ProbePoolSizes sizes(final PoolProbe probe) {
        final FakePoolRegistry pools = new FakePoolRegistry();
        register(pools, probe.pool());
        final PoolProbeRegistryImpl probes = new PoolProbeRegistryImpl(pools);
        probes.attach(probe);
        return new ProbePoolSizes(probes);
    }

    /**
     * Registers the minimal spec a probe needs, because attaching to an unregistered pool is refused.
     *
     * @param pools registry to register into
     * @param pool  pool the probe observes
     */
    private static void register(final FakePoolRegistry pools, final PoolId pool) {
        pools.register(PoolSpec.observeOnly(pool, PoolKind.SERVICE, "test", "observed pool"));
    }

    private static PoolProbe fake(final PoolId pool, final int alive, final int core) {
        return new PoolProbe() {
            @Override
            public PoolId pool() {
                return pool;
            }

            @Override
            public PoolObservation observe() {
                return new Reading(alive, core);
            }
        };
    }

    /**
     * One reading of a pool, already classified.
     *
     * @param alive live threads
     * @param core  threads the pool is sized for
     */
    private record Reading(int alive, int core) implements PoolObservation {

        @Override
        public int aliveThreads() {
            return this.alive;
        }

        @Override
        public int coreThreads() {
            return this.core;
        }

        @Override
        public int activeThreads() {
            return -1;
        }

        @Override
        public int idleThreads() {
            return -1;
        }

        @Override
        public long queuedTasks() {
            return -1L;
        }

        @Override
        public long queueCapacity() {
            return -1L;
        }

        @Override
        public List<Thread> threads() {
            return List.of();
        }
    }
}
