package kz.bejiihiu.tuff.threads.kairos;

/**
 * The configuration values that have to cross the window between reading {@code config/tuff.yml} and
 * starting the region scheduler.
 *
 * <p>The two files that decide this are read in the opposite order to the one you would expect:
 * {@code config/paper-global.yml} selects the scheduler while the server configuration is loaded,
 * which is before {@code config/tuff.yml} is read in the {@code CraftServer} constructor. So the
 * scheduler object exists before its knobs are known. This holder carries the fund limits, the tick
 * knobs, the idle knobs and the runtime seams across that window: the thread bootstrap publishes them
 * and {@link KairosScheduler#start()} reads them once the region scheduler actually starts.
 *
 * <p>There is no opt in. {@code config/paper-global.yml} is the only selector: the region scheduler
 * starts this fund when, and only when, that file says {@code scheduler: KAIROS}, and nothing else has
 * to agree. A server that never selects Kairos never reaches {@link KairosScheduler#start()}.
 */
public final class KairosGate {

    private static volatile KairosTuning tuning = KairosTuning.defaults();
    private static volatile KairosKernel kernel = KairosKernel.defaults();
    private static volatile KairosIdleWork idleWork = KairosIdleWork.defaults();
    private static volatile KairosServices services = KairosServices.none();

    private KairosGate() {
    }

    /**
     * Records the knobs that act on a single tick or permit.
     *
     * <p>They are published here by the configuration reader rather than carried with
     * {@link #arm(KairosTuning)} because the settings record they would belong to is owned by the
     * thread layer and shared with pools that know nothing about ticks. The gate is already the value
     * that crosses the window between reading {@code config/tuff.yml} and starting the region
     * scheduler, so the tick knobs travel with it and arrive at the same moment.
     *
     * <p>A value that could not be read arrives here as the default of its field, which is the stock
     * behaviour of the shipped file.
     *
     * @param tickKernel the knobs to use once the scheduler starts, never {@code null}
     */
    public static void kernel(final KairosKernel tickKernel) {
        kernel = tickKernel;
    }

    /**
     * Returns the knobs that came with the last configuration read.
     *
     * @return the tick knobs to apply, never {@code null}; the shipped defaults when nothing was read
     */
    public static KairosKernel kernel() {
        return kernel;
    }

    /**
     * Records the knobs of the idle path.
     *
     * <p>They travel with the tick knobs for the same reason: the settings record they would belong to
     * is owned by the thread layer and shared with pools that know nothing about ticks, and the gate is
     * already the value that crosses the window between reading {@code config/tuff.yml} and starting
     * the region scheduler.
     *
     * @param idle idle knobs to apply once the scheduler starts, never {@code null}
     */
    public static void idleWork(final KairosIdleWork idle) {
        idleWork = idle;
    }

    /**
     * Returns the idle knobs that came with the last configuration read.
     *
     * @return the idle knobs to apply, never {@code null}; the shipped defaults when nothing was read
     */
    public static KairosIdleWork idleWork() {
        return idleWork;
    }

    /**
     * Records the shipped fund limits and no runtime seams.
     *
     * <p>Only useful before a thread layer exists; a running layer publishes its seams through
     * {@link #arm(KairosTuning, KairosServices)}.
     */
    public static void arm() {
        arm(KairosTuning.defaults());
    }

    /**
     * Records the fund limits from {@code config/tuff.yml}.
     *
     * <p>Called once per start, before the region scheduler starts. The runtime seams stay what they
     * were until the thread layer publishes its own.
     *
     * @param fundTuning the fund limits to use once the scheduler starts, never {@code null}
     */
    public static void arm(final KairosTuning fundTuning) {
        arm(fundTuning, KairosServices.none());
    }

    /**
     * Records the fund limits and the runtime seams from {@code config/tuff.yml}.
     *
     * <p>The services arrive after the thread layer is up: the budget port reads its controller and the
     * supervisor source reads its factory, neither of which exists while the configuration is being
     * parsed. Passing {@link KairosServices#none()} is the honest "no runtime" answer - the fund then
     * uses the core count rule and a plain daemon supervisor.
     *
     * @param fundTuning the fund limits to use once the scheduler starts, never {@code null}
     * @param runtime    budget and supervisor sources, never {@code null}
     */
    public static void arm(final KairosTuning fundTuning, final KairosServices runtime) {
        tuning = fundTuning;
        services = runtime;
    }

    /**
     * Records the runtime seams of a thread layer that just started.
     *
     * <p>Called separately from {@link #arm(KairosTuning)} because the layer is built after the
     * configuration is read. A layer that failed to start leaves the previous answer in place.
     *
     * @param runtime budget and supervisor sources, never {@code null}
     */
    public static void services(final KairosServices runtime) {
        services = runtime;
    }

    /**
     * Returns the runtime seams of the last start.
     *
     * @return the services to use, never {@code null}
     */
    public static KairosServices services() {
        return services;
    }

    /**
     * Forgets the fund limits, the tick knobs, the idle knobs and the seams. Used on shutdown and by
     * tests so a stopped layer never leaves values from another file behind.
     */
    public static void disarm() {
        tuning = KairosTuning.defaults();
        kernel = KairosKernel.defaults();
        idleWork = KairosIdleWork.defaults();
        services = KairosServices.none();
    }

    /**
     * Returns the fund limits that came with the last start.
     *
     * @return the tuning to apply, never {@code null}; the shipped defaults when nothing was armed
     */
    public static KairosTuning tuning() {
        return tuning;
    }
}
