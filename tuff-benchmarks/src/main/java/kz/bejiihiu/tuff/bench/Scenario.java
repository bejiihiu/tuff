package kz.bejiihiu.tuff.bench;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The command program a profile will send, frozen before the run.
 *
 * <p>A profile is only a scenario if it is a fixed program: the same setup, the same periodic commands,
 * in the same order, for every run of the same options. The fingerprint is a SHA-256 over that program,
 * written into the manifest before the server starts. Two runs of one block therefore share one number,
 * a run that quietly changed its own load does not, and a report can point at the exact program it
 * measured instead of at a profile name.
 *
 * <p>The program covers the warm-up and the measurement window. Drift in the sampler can add or drop a
 * sample, which is why the fingerprint is a plan and not a count: the beats are keyed off the sample
 * index, so an extra sample shifts nothing but itself.
 */
final class Scenario {

    private Scenario() {
    }

    /**
     * Describes the load of a block: the profile, its expectation and the program digest.
     *
     * @param spec         load shape
     * @param profile      load profile
     * @param warmupSeconds warm-up length
     * @param measureSeconds measurement length
     * @param sampleMillis sampling interval
     * @return ordered map for the manifest
     */
    static Map<String, Object> describe(
        final LoadSpec spec,
        final LoadProfile profile,
        final int warmupSeconds,
        final int measureSeconds,
        final int sampleMillis
    ) {
        final Map<String, Object> map = new LinkedHashMap<>();
        map.put("profile", profile.cli());
        map.put("what", profile.what());
        map.put("loads", profile.loads());
        map.put("areas", spec.areas());
        map.put("area_chunks", spec.areaChunks());
        map.put("area_step", spec.areaStep());
        map.put("farm_units", spec.farmUnits());
        map.put("path_mobs", spec.pathMobs());
        map.put("map_frames", spec.mapFrames());
        map.put("map_chests", spec.mapChests());
        map.put("map_carriers", spec.mapCarriers());
        map.put("track_entities", spec.trackEntities());
        map.put("churn_entities", spec.churnEntities());
        map.put("churn_entity_type", spec.churnEntityType());
        map.put("warmup_s", warmupSeconds);
        map.put("measure_s", measureSeconds);
        map.put("sample_ms", sampleMillis);
        map.put("expectation", profile.expectation(spec).toMap());
        if (profile == LoadProfile.MAPS) {
            // what the profile must make MapItem.update do, counted from the program: a run can compare
            // its own tick series with this and a reader can check the claim without a profiler
            map.put("map_budget", profile.mapBudget(spec, sampleMillis).toMap());
        }
        map.put("program_sha256", fingerprint(spec, profile, warmupSeconds, measureSeconds, sampleMillis));
        map.put("program_commands", program(spec, profile, warmupSeconds, measureSeconds, sampleMillis).size());
        return map;
    }

    /**
     * Digests the whole command program of a run.
     *
     * @param spec         load shape
     * @param profile      load profile
     * @param warmupSeconds warm-up length
     * @param measureSeconds measurement length
     * @param sampleMillis sampling interval
     * @return lowercase hex SHA-256
     */
    static String fingerprint(
        final LoadSpec spec,
        final LoadProfile profile,
        final int warmupSeconds,
        final int measureSeconds,
        final int sampleMillis
    ) {
        final MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (final NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("the JDK has no SHA-256", impossible);
        }
        for (final String command : program(spec, profile, warmupSeconds, measureSeconds, sampleMillis)) {
            digest.update(command.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /**
     * Builds the ordered commands of a run, phase marker included.
     *
     * @param spec         load shape
     * @param profile      load profile
     * @param warmupSeconds warm-up length
     * @param measureSeconds measurement length
     * @param sampleMillis sampling interval
     * @return the program
     */
    static List<String> program(
        final LoadSpec spec,
        final LoadProfile profile,
        final int warmupSeconds,
        final int measureSeconds,
        final int sampleMillis
    ) {
        final List<String> commands = new java.util.ArrayList<>();
        commands.add("# setup");
        commands.addAll(profile.setup(spec));
        commands.add("# warmup");
        appendPhase(commands, spec, profile, warmupSeconds, sampleMillis);
        commands.add("# measure");
        appendPhase(commands, spec, profile, measureSeconds, sampleMillis);
        return List.copyOf(commands);
    }

    private static void appendPhase(
        final List<String> commands,
        final LoadSpec spec,
        final LoadProfile profile,
        final int seconds,
        final int sampleMillis
    ) {
        final long steps = samplesIn(seconds, sampleMillis);
        for (long step = 0L; step < steps; ++step) {
            commands.addAll(profile.periodic(spec, step, sampleMillis));
        }
    }

    /**
     * Returns how many samples fit into a phase.
     *
     * <p>The run loop stops a phase when either the sample budget or the wall clock is used up, so a
     * program built from this count is the program the loop will send.
     *
     * @param seconds      phase length
     * @param sampleMillis sampling interval
     * @return number of samples, at least zero
     */
    static long samplesIn(final int seconds, final int sampleMillis) {
        final int interval = Math.max(1, sampleMillis);
        return Math.max(0L, (seconds * 1_000L + interval - 1L) / interval);
    }
}
