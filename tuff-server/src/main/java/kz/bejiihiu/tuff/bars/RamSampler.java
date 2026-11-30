package kz.bejiihiu.tuff.bars;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.concurrent.TimeUnit;
import org.bukkit.plugin.Plugin;
import org.jspecify.annotations.Nullable;

/**
 * Heap used against the maximum heap, sampled once per interval into a volatile snapshot.
 *
 * <p>The management bean answers from any thread, but it is not free and it is not something a region
 * thread should call once per player per second. One async sampler writes the snapshot; the bar tasks
 * and the command only read it, so the cost is the same whether nobody or everybody has the bar on.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class RamSampler {

    private static final long MILLIS_PER_TICK = 50L;

    private final Plugin plugin;
    private volatile @Nullable Snapshot snapshot;
    private @Nullable ScheduledTask task;

    /**
     * Creates a sampler bound to the task owner.
     *
     * @param plugin the task owner the async scheduler insists on
     */
    public RamSampler(final Plugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Takes the first sample and starts the repeating one.
     *
     * <p>The async scheduler speaks real time, not ticks, so the configured interval is converted at
     * fifty milliseconds per tick.
     *
     * @param intervalTicks how often to sample, in game ticks
     */
    public synchronized void start(final long intervalTicks) {
        if (this.task != null) {
            return;
        }
        final long periodMillis = Math.max(1L, intervalTicks) * MILLIS_PER_TICK;
        this.sample();
        this.task = this.plugin.getServer().getAsyncScheduler().runAtFixedRate(
            this.plugin,
            scheduled -> this.sample(),
            0L,
            periodMillis,
            TimeUnit.MILLISECONDS
        );
    }

    /**
     * Stops the sampler; the last snapshot stays readable until the next start.
     */
    public synchronized void stop() {
        if (this.task != null) {
            this.task.cancel();
            this.task = null;
        }
    }

    /**
     * Returns the last sample.
     *
     * @return the snapshot, or {@code null} before the first sample
     */
    public @Nullable Snapshot snapshot() {
        return this.snapshot;
    }

    private void sample() {
        final MemoryUsage usage = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        // a negative maximum means "no fixed ceiling"; the runtime knows the real xmx
        final long max = usage.getMax() > 0L ? usage.getMax() : Runtime.getRuntime().maxMemory();
        this.snapshot = new Snapshot(usage.getUsed(), max);
    }

    /**
     * What the sampler saw.
     *
     * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
     *
     * @param used heap in use, bytes
     * @param max  the maximum heap, bytes
     */
    public record Snapshot(long used, long max) {
    }
}
