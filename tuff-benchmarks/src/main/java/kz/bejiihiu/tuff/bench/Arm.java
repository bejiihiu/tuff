package kz.bejiihiu.tuff.bench;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * One comparison arm of the scheduler design.
 *
 * <p>The product leaves exactly one scheduler choice open, and it lives in {@code paper-global.yml}:
 * {@code EDF}, {@code WORK_STEALING} or {@code KAIROS}. Everything else that used to be a switch -
 * the compute engine, pool management, metrics, the Kairos fund - is always on, and the Kairos fund is
 * elastic by construction. An arm that claims to run "Kairos with elasticity off" would therefore be a
 * lie about what the run did, so that arm does not exist any more.
 *
 * <p>The stand compares two schedulers and repeats each of them once: {@code EDF} against
 * {@code KAIROS} is the on/off comparison, and {@code EDF2} / {@code KAIROS2} are the same
 * configuration measured a second time. The repeats are not treatments; their only job is to show how
 * much difference the stand produces from a configuration against itself.
 *
 * <p>Arms differ by exactly one factor - the scheduler class - plus its ceiling, which only Kairos
 * reads. Both arms get byte identical {@code tuff.yml}; the scheduler is the only line that changes in
 * {@code paper-global.yml}.
 */
enum Arm {

    /** Folia's earliest-deadline-first scheduler; the baseline of the comparison. */
    EDF("EDF", Role.BASELINE, Scheduler.EDF),

    /** The baseline measured a second time; the label is the only difference from {@link #EDF}. */
    EDF2("EDF2", Role.REPEAT, Scheduler.EDF),

    /** Kairos with an elastic fund: floor from {@code threaded-regions.threads}, ceiling from {@code kairos.max-threads}. */
    KAIROS("KAIROS", Role.TREATMENT, Scheduler.KAIROS),

    /** The treatment measured a second time; the label is the only difference from {@link #KAIROS}. */
    KAIROS2("KAIROS2", Role.REPEAT, Scheduler.KAIROS);

    /** Scheduler values {@code paper-global.yml} accepts. */
    private enum Scheduler {

        EDF,
        KAIROS
    }

    /** What an arm is for; a repeat is calibration, never a treatment. */
    enum Role {

        BASELINE,
        TREATMENT,
        REPEAT
    }

    private final String label;
    private final Role role;
    private final Scheduler scheduler;

    Arm(final String label, final Role role, final Scheduler scheduler) {
        this.label = label;
        this.role = role;
        this.scheduler = scheduler;
    }

    /**
     * Returns the label written into artifacts and used by the analyzer.
     *
     * @return {@code EDF}, {@code EDF2}, {@code KAIROS} or {@code KAIROS2}
     */
    String label() {
        return this.label;
    }

    /**
     * Returns what the arm is for.
     *
     * @return the role
     */
    Role role() {
        return this.role;
    }

    /**
     * Returns the value for {@code threaded-regions.scheduler} in {@code config/paper-global.yml}.
     *
     * @return {@code EDF} or {@code KAIROS}
     */
    String scheduler() {
        return this.scheduler.name();
    }

    /**
     * Returns whether the fund behind this arm has a ceiling above its floor.
     *
     * <p>Kairos is always elastic now, so this is a fact about the scheduler, not a switch.
     *
     * @return {@code true} for the Kairos arms
     */
    boolean fundHasCeiling() {
        return this.scheduler == Scheduler.KAIROS;
    }

    /**
     * Returns the arm this one repeats, if it is a repeat.
     *
     * @return the calibrated arm, or empty for a real arm
     */
    Optional<Arm> calibrationOf() {
        if (this.role != Role.REPEAT) {
            return Optional.empty();
        }
        for (final Arm arm : values()) {
            if (arm.role != Role.REPEAT && arm.scheduler == this.scheduler) {
                return Optional.of(arm);
            }
        }
        throw new IllegalStateException("no arm is repeated by " + this.label);
    }

    /**
     * Returns the baseline arm.
     *
     * @return {@link #EDF}
     */
    static Arm baseline() {
        return EDF;
    }

    /**
     * Returns the arm under test.
     *
     * @return {@link #KAIROS}
     */
    static Arm treatment() {
        return KAIROS;
    }

    /**
     * Returns the arms of a block, in a stable order.
     *
     * @return every arm
     */
    static List<Arm> suite() {
        return List.of(values());
    }

    /**
     * Builds the run plan of this arm.
     *
     * @param threads    tick thread count, which is also the fund floor
     * @param maxThreads ceiling for a scheduler that reads one
     * @param tickJfr    whether the scheduler emits its per-tick and per-pass events
     * @return the plan written into the manifest
     */
    Plan plan(final int threads, final int maxThreads, final boolean tickJfr) {
        return new Plan(
            this.label,
            this.scheduler.name(),
            this.role.name(),
            threads,
            this.fundHasCeiling() ? maxThreads : threads,
            tickJfr
        );
    }

    /**
     * Checks whether a recorded run could have been produced by the arm it names.
     *
     * <p>This is the reproducibility rule: a summary carries the arm label, the scheduler and the two
     * thread counts, and those alone must rebuild the plan. A run whose recorded scheduler cannot be
     * derived from its label was not the experiment it claims to be - an old fixed-fund run is the
     * obvious example - and the analyzer refuses it instead of pooling it.
     *
     * @param arm         recorded arm label
     * @param scheduler   recorded scheduler value
     * @param floor       recorded tick thread count
     * @param ceiling     recorded thread ceiling
     * @return {@code true} when the label explains the configuration
     */
    static boolean reproducible(final String arm, final String scheduler, final int floor, final int ceiling) {
        final Arm parsed;
        try {
            parsed = parse(arm);
        } catch (final IllegalArgumentException unknown) {
            return false;
        }
        if (floor < 1) {
            return false;
        }
        if (!parsed.scheduler().equals(scheduler.strip().toUpperCase(Locale.ROOT))) {
            return false;
        }
        if (parsed.fundHasCeiling()) {
            // a Kairos fund can legally sit on its floor, but never below it
            return ceiling >= floor;
        }
        return ceiling == floor;
    }

    /**
     * Parses an arm label.
     *
     * @param raw label, case insensitive
     * @return the arm
     * @throws IllegalArgumentException if the label is unknown
     */
    static Arm parse(final String raw) {
        final String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (final Arm arm : values()) {
            if (arm.label.equals(normalized)) {
                return arm;
            }
        }
        throw new IllegalArgumentException(
            "unknown arm '" + raw + "'; the design is EDF, EDF2, KAIROS, KAIROS2 "
                + "(arms A/B/C belonged to the fixed-fund comparison, which no longer exists)"
        );
    }

    /**
     * What one run of one arm is configured with.
     *
     * @param arm        arm label
     * @param scheduler  value written to {@code threaded-regions.scheduler}
     * @param role       baseline, treatment or repeat
     * @param floor      {@code threaded-regions.threads}, also the fund floor
     * @param ceiling    highest fund size; equals the floor when the scheduler has no ceiling
     * @param tickJfr    whether the per-tick and per-pass events are armed
     */
    record Plan(String arm, String scheduler, String role, int floor, int ceiling, boolean tickJfr) {

        /**
         * Serialises the plan into the manifest.
         *
         * @return ordered map with snake case keys
         */
        Map<String, Object> toMap() {
            final Map<String, Object> map = new LinkedHashMap<>();
            map.put("arm", this.arm);
            map.put("scheduler", this.scheduler);
            map.put("role", this.role);
            map.put("threads", this.floor);
            map.put("ceiling", this.ceiling);
            map.put("tick_jfr", this.tickJfr);
            return map;
        }
    }
}
