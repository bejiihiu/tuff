package kz.bejiihiu.tuff.threads.kairos;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * A tick stayed in the wait queue past the overdue threshold while the fund could not serve it.
 *
 * <p>Emitted only when the rate limited warning fires, never once per pass: the recording then holds
 * the edges an operator lines up with a TPS graph instead of a flood that hides them. The cluster of
 * fields is the same one the warning prints, so a recording explains itself without the log.
 *
 * <p>JFR is off unless a recording asks for this event, so the object is cheap on a server that never
 * profiles; the {@code isEnabled} check still guards the field writes.
 */
@Name("tuff.scheduler.QueuedOverdue")
@Label("Kairos Queued Tick Overdue")
@Description("A tick waited in the Kairos queue past the overdue threshold")
@Category({"Tuff", "Scheduler"})
@StackTrace(false)
public final class KairosQueuedOverdueEvent extends Event {

    /**
     * Id of the region whose tick waited longest, or {@code -1} when the tick was not a region handle.
     */
    @Label("Region Id")
    public long regionId;

    /**
     * How long the oldest overdue tick has been past its deadline, in nanoseconds.
     */
    @Label("Overdue Age (ns)")
    public long overdueNanos;

    /**
     * Observed tick period the threshold was derived from, in nanoseconds.
     */
    @Label("Observed Period (ns)")
    public long periodNanos;

    /**
     * Queued ticks past the threshold at the moment of the warning.
     */
    @Label("Overdue Ticks")
    public int overdueTicks;

    /**
     * Live tick threads when the warning fired.
     */
    @Label("Live Threads")
    public int liveThreads;

    /**
     * Ceiling the fund is allowed to reach.
     */
    @Label("Max Threads")
    public int maxThreads;

    /**
     * {@code true} when the fund was already at its ceiling, so growing cannot help.
     */
    @Label("Saturated")
    public boolean saturated;

    /**
     * Emits the event when a recording has it enabled.
     *
     * @param sample the measured edge
     */
    static void emit(final KairosEventRecorder.QueuedOverdue sample) {
        try {
            if (!FlightRecorder.isInitialized()) {
                // no recording was ever started, so there is not even a dormant event to fill
                return;
            }
            final KairosQueuedOverdueEvent event = new KairosQueuedOverdueEvent();
            if (!event.isEnabled()) {
                return;
            }
            event.regionId = sample.regionId();
            event.overdueNanos = sample.overdueNanos();
            event.periodNanos = sample.periodNanos();
            event.overdueTicks = sample.overdueTicks();
            event.liveThreads = sample.liveThreads();
            event.maxThreads = sample.maxThreads();
            event.saturated = sample.saturated();
            event.commit();
        } catch (Throwable _) {
            // profiling must never break the supervisor
        }
    }
}
