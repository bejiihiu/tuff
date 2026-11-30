package kz.bejiihiu.tuff.async.blockentity;

/**
 * Why a cluster was not simulated, or why a running timeline was dropped.
 *
 * <p>Every refusal has a safe meaning: the cluster runs vanilla for that tick (or from the next tick
 * after a partial apply), and nothing is created or destroyed. The counters exist so an operator can
 * tell a quiet farm (few refusals) from one where a plugin or a border kept the path off.
 */
enum ClusterRefusal {

    /** Something outside the model changed a watched position or a member. */
    MISMATCH("mismatch"),

    /** A member or a container is not owned by the ticking region. */
    FOREIGN("foreign region"),

    /** A plugin listens for a hopper move or a container search. */
    PLUGIN("plugin listener"),

    /** A container carries a loot table, which {@code getFullState} would unpack. */
    LOOT("loot table"),

    /** {@code ticks-per.hopper-check} is above one, so vanilla already sleeps the hopper. */
    HOPPER_CHECK("hopper check"),

    /** A member stopped ticking, was removed, or its chunk unloaded while the timeline was in flight. */
    UNLOAD("chunk unload"),

    /** The region data was rebuilt (merge or split) or the region thread changed. */
    REGION("region changed"),

    /** A comparator or an observer is next to a container, so the delayed state would be visible. */
    OBSERVED("observed"),

    /** The hopper shape is not a block-container to block-container transfer. */
    INELIGIBLE("ineligible"),

    /** The cluster is larger than the configured ceiling or the snapshot budget is spent. */
    BUDGET("budget"),

    /** An item write found a stack it did not plan for, so the rest of the timeline was dropped. */
    APPLY_MISMATCH("apply mismatch"),

    /** No compute engine or no consumer, so the plan never left the region. */
    NO_ENGINE("no engine");

    private final String label;

    ClusterRefusal(final String label) {
        this.label = label;
    }

    String label() {
        return this.label;
    }
}
