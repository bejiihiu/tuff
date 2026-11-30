package kz.bejiihiu.tuff.async.tracking;

/**
 * One tracked entity, as the pipeline sees it.
 *
 * <p>The live implementation is the server entity that vanilla creates per tracked entity; the test
 * implementation is a deterministic entity with the same field set. Everything the pipeline needs to
 * know about the region lives behind these five calls, so the pipeline itself has no idea whether it
 * is running on a server or in a gate.
 *
 * <p>Every method is called on the thread that owns the entity. A worker never sees an instance.
 */
public interface TrackingSubject {

    /**
     * Answers whether this tick may be computed off the region.
     *
     * <p>This is the single gate for everything that has to stay on the region: visibility, entity
     * kind, pending attribute sync, pending velocity sync, and whether there is anything to send at
     * all. It must not mutate anything.
     *
     * @return {@link Eligibility#READY} when a capture may be taken
     */
    Eligibility eligibility();

    /**
     * Copies everything the planner needs out of the entity.
     *
     * <p>Called only when {@link #eligibility()} answered {@link Eligibility#READY}. It may consume the
     * interpolation step of this tick, but it must not clear the tracker: {@link #commitCapture()} does
     * that, and only after a submission was accepted, so a refused submission leaves the region in
     * exactly the state vanilla would find it in.
     *
     * @param tick game time of the region
     * @return the capture
     */
    TrackingInput capture(long tick);

    /**
     * Finishes a capture whose submission was accepted.
     *
     * <p>Clears the interpolation tracker, which vanilla clears before it sends the movement packet of
     * the same tick.
     */
    void commitCapture();

    /**
     * Sends a finished plan and adopts its state, or refuses it.
     *
     * <p>The packets go through the same synchronizer, to the viewers the entity has right now, in the
     * order the plan lists them. The state is adopted only after that, and the captured synched values
     * are cleared only if they are still the values the plan carried.
     *
     * <p>The capture travels with the plan because the interesting refusals are comparisons against it:
     * a viewer that started tracking after the capture needs an absolute position, which a relative
     * delta cannot give it, and a sync demand raised after the capture belongs to the next tick.
     *
     * @param captured the capture the plan was built from
     * @param update   finished plan
     * @param tick     game time of the region
     * @return what happened, for the counters
     */
    Outcome apply(TrackingInput captured, TrackingUpdate update, long tick);

    /**
     * Why a tick cannot be computed off the region.
     */
    enum Eligibility {

        /** The tick may be captured and planned on a worker. */
        READY("ready"),

        /** Nothing is due this tick, so there is nothing to plan. */
        NOTHING_TO_SEND("nothing to send"),

        /** No player tracks the entity, so no packet of this tick would have a destination. */
        NO_VIEWERS("no viewers"),

        /** The entity is a passenger, a new minecart or an item frame, which stay on the region. */
        ENTITY_KIND("entity kind"),

        /** A living entity has attribute updates to sync, and their packet must keep its place. */
        ATTRIBUTES("attributes"),

        /** The entity has a velocity sync pending, which fires a plugin event on the region. */
        VELOCITY("velocity");

        private final String label;

        Eligibility(final String label) {
            this.label = label;
        }

        /**
         * Returns the label the report prints for this reason.
         *
         * @return a lower case label
         */
        public String label() {
            return this.label;
        }
    }

    /**
     * Why a plan did not become packets on a connection.
     */
    enum Outcome {

        /** The plan was sent and its state adopted. */
        APPLIED("applied"),

        /** The entity was removed between the capture and the slot. */
        REMOVED("entity removed"),

        /** The entity is no longer in this level. */
        OTHER_LEVEL("other level"),

        /** The entity's update counter moved, so the plan describes an older tick. */
        TICK_MISMATCH("tick mismatch"),

        /** A viewer started tracking after the capture, so the plan cannot place it correctly. */
        NEW_VIEWER("new viewer"),

        /** The entity became hard colliding after the capture, so this tick needs its absolute sync. */
        HARD_COLLIDING("hard colliding"),

        /** The plan is older than the configured age budget. */
        TOO_OLD("too old");

        private final String label;

        Outcome(final String label) {
            this.label = label;
        }

        /**
         * Returns the label the report prints for this reason.
         *
         * @return a lower case label
         */
        public String label() {
            return this.label;
        }
    }
}
