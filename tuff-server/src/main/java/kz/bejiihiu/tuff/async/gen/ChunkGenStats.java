package kz.bejiihiu.tuff.async.gen;

/**
 * Point in time picture of the chunk generation rental.
 *
 * <p>Counters are monotonic for the life of the process, gauges describe the moment the snapshot
 * was taken. The split that matters for an operator is {@code active}/{@code limit} against
 * {@code queued}: rented bodies occupy compute workers, the queue holds stage tasks that are waiting
 * for one, and a body that fell back to Moonrise's own pool is counted separately.
 *
 * @param worlds               how many chunk systems (worlds) currently hold a rental adapter
 * @param limit                absolute number of concurrent rented bodies the consumer allows
 * @param active               rented bodies executing right now
 * @param queued               rented tasks waiting in the compute queue right now
 * @param rented               submissions the compute engine accepted since startup
 * @param fallback             stage tasks put on Moonrise's own queue instead of the compute pool
 * @param rejected             submissions the compute engine refused or could not take
 * @param degraded             fallback submissions caused by a refusal or a missing engine
 * @param priorityMoves        engine queue moves performed for a Moonrise priority change
 * @param cancelledBeforeStart cancellations won by the body-started gate before the body ran
 * @param startedAfterCancel   compute bodies that reached the gate after a cancellation had claimed it
 */
public record ChunkGenStats(
    int worlds,
    int limit,
    int active,
    int queued,
    long rented,
    long fallback,
    long rejected,
    long degraded,
    long priorityMoves,
    long cancelledBeforeStart,
    long startedAfterCancel
) {

    /**
     * Returns an empty snapshot, used before any world installed a rental.
     *
     * @return all zero counters and gauges
     */
    public static ChunkGenStats empty() {
        return new ChunkGenStats(0, 0, 0, 0, 0L, 0L, 0L, 0L, 0L, 0L, 0L);
    }

    /**
     * Checks whether anything was rented at all.
     *
     * <p>The gate for a live stand is "rented above zero and degraded explained": a rental that
     * silently falls back for every task looks healthy in timing but proves nothing.
     *
     * @return {@code true} if the compute engine accepted at least one submission
     */
    public boolean rentsAnything() {
        return this.rented > 0L;
    }
}
