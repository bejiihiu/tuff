/**
 * Gates of the entity tracking offload.
 *
 * <p>Four of them, and they answer different questions:
 *
 * <ul>
 *     <li>{@code SynchedEntityDataDirtyTest} - does the capture that does not consume the dirty flags
 *     really lose nothing, and does a late clear really spare a newer write;</li>
 *     <li>{@code TrackingPlannerTest} - does the plan of one tick carry the packets vanilla would have
 *     built, and does a relative delta decode to the position it describes;</li>
 *     <li>{@code TrackingSequenceTest} - does a run of fifty viewers and five hundred entities receive
 *     the same packets as the synchronous tracker, including under churn and under a broken pool;</li>
 *     <li>{@code TrackingWiringTest} - is the consumer registered, bounded, and does the report say what
 *     happened.</li>
 * </ul>
 *
 * <p>{@code TrackingField} is the world the sequence gate runs on: no server, no chunks, just the field
 * set of one tracked entity, the viewers around it, and a packet stream per connection.
 */
@NullMarked
package kz.bejiihiu.tuff.async.tracking;

import org.jspecify.annotations.NullMarked;
