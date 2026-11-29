package kz.bejiihiu.tuff.threads.kairos;

/**
 * The edge events the supervisor writes: a permit that came too late and a queue that stayed overdue.
 *
 * <p>Production hands them to JFR. The scheduler talks to this interface instead of the event classes
 * directly, so a test can record the exact call the supervisor makes without starting a recording and
 * parsing a dump. Both events are rate limited by the caller, never per tick.
 */
interface KairosEventRecorder {

    /**
     * Records one lease wait above the configured timeout.
     *
     * @param sample the measured edge
     */
    void leaseWait(LeaseWait sample);

    /**
     * Records one pass whose queue held ticks past the overdue threshold.
     *
     * @param sample the measured edge
     */
    void queuedOverdue(QueuedOverdue sample);

    /**
     * The worst waits of one warning window.
     *
     * @param queuedRegionId region whose queued wait was the longest, or {@code -1}
     * @param parkedRegionId region whose parked wait was the longest, or {@code -1}
     * @param queuedNanos    longest wait between a deadline and its permit
     * @param parkedNanos    longest wait between a permit and the body start
     * @param timeoutNanos   configured timeout that was exceeded
     * @param periodNanos    observed tick period the fund is judging against
     * @param grants         permits handed out so far
     * @param timeouts       grants past the timeout so far
     * @param liveThreads    live runners when the warning fired
     */
    record LeaseWait(
        long queuedRegionId,
        long parkedRegionId,
        long queuedNanos,
        long parkedNanos,
        long timeoutNanos,
        long periodNanos,
        long grants,
        long timeouts,
        int liveThreads
    ) {
    }

    /**
     * The queue state of one overdue warning.
     *
     * @param regionId     region of the oldest overdue tick, or {@code -1}
     * @param overdueNanos how long that tick has been past its deadline
     * @param periodNanos  observed tick period the threshold was derived from
     * @param overdueTicks ticks past the threshold at the moment of the warning
     * @param liveThreads  live runners
     * @param maxThreads   fund ceiling
     * @param saturated    whether the fund was already at the ceiling
     */
    record QueuedOverdue(
        long regionId,
        long overdueNanos,
        long periodNanos,
        int overdueTicks,
        int liveThreads,
        int maxThreads,
        boolean saturated
    ) {
    }
}
