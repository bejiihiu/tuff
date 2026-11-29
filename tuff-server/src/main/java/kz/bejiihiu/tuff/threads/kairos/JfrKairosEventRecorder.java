package kz.bejiihiu.tuff.threads.kairos;

/**
 * Commits the two edge events to JFR.
 *
 * <p>The event classes keep the {@code isEnabled} guard, so a server without a recording pays one
 * boolean per edge, not one object per tick.
 */
final class JfrKairosEventRecorder implements KairosEventRecorder {

    static final JfrKairosEventRecorder INSTANCE = new JfrKairosEventRecorder();

    private JfrKairosEventRecorder() {
    }

    @Override
    public void leaseWait(final LeaseWait sample) {
        KairosLeaseWaitEvent.emit(sample);
    }

    @Override
    public void queuedOverdue(final QueuedOverdue sample) {
        KairosQueuedOverdueEvent.emit(sample);
    }
}
