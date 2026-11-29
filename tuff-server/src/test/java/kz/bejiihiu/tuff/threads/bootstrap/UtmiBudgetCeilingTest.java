package kz.bejiihiu.tuff.threads.bootstrap;

import java.time.Duration;
import java.util.List;
import kz.bejiihiu.tuff.threads.PoolId;
import kz.bejiihiu.tuff.threads.ThreadManagementSettings;
import kz.bejiihiu.tuff.threads.UnifiedThreadManager;
import kz.bejiihiu.tuff.threads.internal.impl.events.JfrThreadSink;
import kz.bejiihiu.tuff.threads.internal.impl.metrics.SystemMonotonicClock;
import kz.bejiihiu.tuff.threads.internal.runtime.DefaultThreadManagerFactory;
import kz.bejiihiu.tuff.threads.internal.spi.PoolObservation;
import kz.bejiihiu.tuff.threads.internal.spi.PoolProbe;
import kz.bejiihiu.tuff.threads.internal.spi.ThreadManagerRuntime;
import kz.bejiihiu.tuff.threads.internal.spi.TopologyView;
import kz.bejiihiu.tuff.threads.kairos.KairosServices;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Kairos ceiling is the ledger's usable cores plus the region threads the ledger itself deducted.
 *
 * <p>The number that used to be added back was the configured one, and the shipped default is
 * {@code region-execution.threads: -1} - "ask the region scheduler". Adding {@code -1} back is adding
 * zero, so the fund silently lost the whole tick lane. This test pins the resolved value on a fixed
 * topology with an automatic region count, which is the configuration every server actually runs.
 */
class UtmiBudgetCeilingTest {

    private static final int CORES = 16;

    private static final int DETECTED_REGION_THREADS = 6;

    @Test
    void anAutomaticRegionCountReachesTheCeilingAsTheDetectedNumber() {
        final ThreadManagerRuntime runtime = runtime();
        try {
            runtime.attachProbe(regionProbe(DETECTED_REGION_THREADS));
            final UnifiedThreadManager manager = runtime.manager();
            final KairosServices services = ThreadsBootstrap.kairosServices(runtime);

            // both reads settle the ledger: the probe answered, so the configured -1 is not used
            final int usable = manager.resources().usableCores();
            final int deducted = manager.resources().regionCores();

            assertEquals(-1, manager.settings().regionExecution().threads(),
                "the file says 'ask the scheduler', it has no number to add");
            assertEquals(DETECTED_REGION_THREADS, deducted,
                "the ledger deducted the detected tick threads, not the configured -1");
            assertNotEquals(0, deducted, "the defect: -1 was added back as zero");

            assertEquals(usable + DETECTED_REGION_THREADS, services.budget().ceiling(1),
                "the fund's ceiling is the remainder plus the tick lane it already paid for");
            assertTrue(manager.resources().budgetLedger().contains("region " + DETECTED_REGION_THREADS),
                manager.resources().budgetLedger());
        } finally {
            runtime.shutdown(Duration.ZERO);
        }
    }

    @Test
    void theCeilingNeverFallsBelowTheFloor() {
        final ThreadManagerRuntime runtime = runtime();
        try {
            runtime.attachProbe(regionProbe(DETECTED_REGION_THREADS));
            final KairosServices services = ThreadsBootstrap.kairosServices(runtime);

            // a floor above the ledger is the scheduler's own minimum: the fund may not go under it
            assertEquals(99, services.budget().ceiling(99));
        } finally {
            runtime.shutdown(Duration.ZERO);
        }
    }

    private static ThreadManagerRuntime runtime() {
        final ThreadManagerRuntime runtime = new DefaultThreadManagerFactory(
            new SystemMonotonicClock(), topology(CORES), new JfrThreadSink()
        ).create(ThreadManagementSettings.defaults());
        runtime.start();
        return runtime;
    }

    private static PoolProbe regionProbe(final int threads) {
        return new PoolProbe() {
            @Override
            public PoolId pool() {
                return PoolId.REGION_EXECUTION;
            }

            @Override
            public PoolObservation observe() {
                return new PoolObservation() {
                    @Override
                    public int aliveThreads() {
                        return threads;
                    }

                    @Override
                    public int coreThreads() {
                        return threads;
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
                };
            }
        };
    }

    private static TopologyView topology(final int cores) {
        return new TopologyView() {
            @Override
            public int availableProcessors() {
                return cores;
            }

            @Override
            public int totalCores() {
                return cores;
            }

            @Override
            public boolean numaAvailable() {
                return false;
            }

            @Override
            public int numaNodeCount() {
                return 1;
            }
        };
    }
}
