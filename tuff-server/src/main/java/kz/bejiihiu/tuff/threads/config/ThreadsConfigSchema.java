package kz.bejiihiu.tuff.threads.config;

import java.util.Set;

/**
 * The keys of {@code thread-management} that were removed with the always-on refactor.
 *
 * <p>A retired key is not "unknown": it was part of the schema, an existing file may still carry it,
 * and the build simply no longer reads it. Two places need that distinction and both live outside the
 * parser: the unknown key scan (which must stay silent) and the reload diff (which must not report a
 * retired key as a change, or every operator who deletes one gets a restart notice for a key that does
 * not exist).
 *
 * <p>When a whole section is retired, listing the section path is enough: every key inside it is
 * retired by the same commit.
 */
public final class ThreadsConfigSchema {

    private static final String SECTION = "thread-management";
    private static final String RESOURCES = SECTION + ".resources";
    private static final String REGION = SECTION + ".region-execution";
    private static final String KAIROS = REGION + ".kairos";
    private static final String IDLE = KAIROS + ".idle-work";
    private static final String ASYNC_COMPUTE = SECTION + ".async-compute";
    private static final String TICK_PRESSURE = ASYNC_COMPUTE + ".tick-pressure";
    private static final String METRICS = SECTION + ".metrics";

    /**
     * Retired leaves, by full dotted path.
     */
    private static final Set<String> RETIRED_KEYS = Set.of(
        SECTION + ".enabled",
        RESOURCES + ".cpu-aware",
        RESOURCES + ".load-shedding",
        REGION + ".managed",
        REGION + ".preserve-folia-scheduling",
        REGION + ".scheduler",
        REGION + ".grid-exponent",
        REGION + ".kairos-unstable",
        KAIROS + ".elastic",
        IDLE + ".enabled",
        IDLE + ".mid-tick",
        IDLE + ".utmi-jobs",
        ASYNC_COMPUTE + ".managed",
        ASYNC_COMPUTE + ".max-threads",
        TICK_PRESSURE + ".enabled",
        METRICS + ".enabled"
    );

    /**
     * Retired subtrees: every key inside them is gone with the same commit.
     */
    private static final Set<String> RETIRED_SECTIONS = Set.of(
        SECTION + ".lifecycle",
        SECTION + ".execution-pools"
    );

    private ThreadsConfigSchema() {
    }

    /**
     * Checks whether a dotted path names a removed key or sits inside a removed section.
     *
     * @param path full dotted path of a leaf
     * @return {@code true} when the key is retired
     */
    public static boolean isRetired(final String path) {
        if (RETIRED_KEYS.contains(path)) {
            return true;
        }
        for (final String section : RETIRED_SECTIONS) {
            if (path.equals(section) || path.startsWith(section + ".")) {
                return true;
            }
        }
        return false;
    }
}
