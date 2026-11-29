package kz.bejiihiu.tuff.threads.kairos;

import jdk.jfr.Category;
import jdk.jfr.Description;
import jdk.jfr.Event;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/**
 * A permit was handed out and the tick still had to wait longer than the configured lease timeout.
 *
 * <p>Emitted only when the rate limited warning fires, so a recording holds the edges an operator
 * lines up with a TPS graph instead of one event per tick. Two waits are carried, because they
 * point at different causes: {@code queuedNanos} is the wait before a permit existed (too few tick
 * threads, the R5 signal), {@code parkedNanos} is the wait after it existed (the runner was parked
 * on its deadline or lost the CPU). The region fields say who paid each wait.
 *
 * <p>JFR is off unless a recording asks for this event, so the object is cheap on a server that never
 * profiles; the {@code isEnabled} check still guards the field writes.
 */
@Name("tuff.scheduler.LeaseWait")
@Label("Kairos Lease Wait Timeout")
@Description("A tick waited for its Kairos permit longer than the configured lease timeout")
@Category({"Tuff", "Scheduler"})
@StackTrace(false)
public final class KairosLeaseWaitEvent extends Event {

    /**
     * Region whose queued wait was the longest, or {@code -1} when it was not a region handle.
     */
    @Label("Queued Region Id")
    public long queuedRegionId;

    /**
     * Region whose parked wait was the longest, or {@code -1} when it was not a region handle.
     */
    @Label("Parked Region Id")
    public long parkedRegionId;

    /**
     * Longest wait between the tick deadline and the permit grant, in nanoseconds.
     */
    @Label("Queued Wait (ns)")
    public long queuedNanos;

    /**
     * Longest wait between the permit grant and the tick start, in nanoseconds.
     */
    @Label("Parked Wait (ns)")
    public long parkedNanos;

    /**
     * Configured timeout that was exceeded, in nanoseconds.
     */
    @Label("Timeout (ns)")
    public long timeoutNanos;

    /**
     * Observed tick period the warning was judged against, in nanoseconds.
     */
    @Label("Observed Period (ns)")
    public long periodNanos;

    /**
     * Permits handed out since the process began.
     */
    @Label("Grants")
    public long grants;

    /**
     * Grants whose wait exceeded the timeout since the process began.
     */
    @Label("Timeouts")
    public long timeouts;

    /**
     * Live tick threads when the warning fired.
     */
    @Label("Live Threads")
    public int liveThreads;

    /**
     * Emits the event when a recording has it enabled.
     *
     * @param sample the measured edge
     */
    static void emit(final KairosEventRecorder.LeaseWait sample) {
        try {
            if (!FlightRecorder.isInitialized()) {
                // no recording was ever started, so there is not even a dormant event to fill
                return;
            }
            final KairosLeaseWaitEvent event = new KairosLeaseWaitEvent();
            if (!event.isEnabled()) {
                return;
            }
            event.queuedRegionId = sample.queuedRegionId();
            event.parkedRegionId = sample.parkedRegionId();
            event.queuedNanos = sample.queuedNanos();
            event.parkedNanos = sample.parkedNanos();
            event.timeoutNanos = sample.timeoutNanos();
            event.periodNanos = sample.periodNanos();
            event.grants = sample.grants();
            event.timeouts = sample.timeouts();
            event.liveThreads = sample.liveThreads();
            event.commit();
        } catch (Throwable _) {
            // profiling must never break the supervisor
        }
    }
}
