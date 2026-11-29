package kz.bejiihiu.tuff.bench;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the {@code maps} profile asks {@code MapItem.update} to do, counted instead of guessed.
 *
 * <p>A map in a player's main hand is ticked once per player tick: {@code Player.aiStep} runs
 * {@code Inventory.tick}, which calls {@code ItemStack.inventoryTick} with {@code MAINHAND} for the
 * selected slot, and only that slot type reaches {@code MapItem.update}. One carrier therefore means
 * exactly one {@code update} call per tick, and nothing else in the profile reaches it - frames refresh
 * decorations only and chests are not ticked at all.
 *
 * <p>Inside one {@code update} the vanilla loop computes the columns whose low nibble matches
 * {@code holdingPlayer.step}. On a 128 pixel map that is 8 columns of 128 pixels, so a regular update
 * covers 1024 pixels, or one band. When any pixel of a band changes colour the rest of the window is
 * computed in the same call ({@code foundConsecutiveChanges}), so that update covers all 16 bands, or
 * 16384 pixels.
 *
 * <p>The profile teleports its carriers once per sample onto the next point of a fixed circle, and the
 * ground under the circle is a fixed per-block pattern, so exactly one update per carrier per sample is
 * the cascade one: the tick after the teleport sees new block colours, every later tick of the sample
 * sees a world that did not move and falls back to a single band. That is why the numbers below are
 * exact rather than an average over an unknown mix, and why {@code self-check} can assert them.
 *
 * @param carriers            players holding a map in the main hand
 * @param ticksPerSample      server ticks in one sampling interval
 * @param updatesPerTick      {@code MapItem.update} calls per tick, one per carrier
 * @param rotationPixels      pixels of a regular single-band update
 * @param cascadePixels       pixels of an update that fell through to the whole window
 * @param rotationUpdatesPerCarrier regular updates one carrier has inside one sample
 * @param cascadeUpdatesPerCarrier  cascading updates one carrier has inside one sample
 */
record MapBudget(
    int carriers,
    int ticksPerSample,
    int updatesPerTick,
    long rotationPixels,
    long cascadePixels,
    long rotationUpdatesPerCarrier,
    long cascadeUpdatesPerCarrier
) {

    /** Pixels of a 128x128 map. */
    static final long MAP_PIXELS = 128L * 128L;

    /** Columns one regular update computes: {@code 128 / 16}. */
    static final int BAND_COLUMNS = 8;

    /** Pixels one regular update computes. */
    static final long BAND_PIXELS = BAND_COLUMNS * 128L;

    /** Bands a cascade update computes: the whole window. */
    static final int CASCADE_BANDS = 16;

    /** Server tick length the expectations are stated in. */
    static final int TICK_MILLIS = 50;

    /**
     * Builds the budget of one sampling interval.
     *
     * @param carriers     players that must hold a map in the main hand
     * @param sampleMillis sampling interval
     * @return the budget
     * @throws IllegalArgumentException if the sampling interval is not positive
     */
    static MapBudget of(final int carriers, final int sampleMillis) {
        if (sampleMillis <= 0) {
            throw new IllegalArgumentException("sampleMillis must be positive, got " + sampleMillis);
        }
        final int ticks = Math.max(1, sampleMillis / TICK_MILLIS);
        // one teleport per sample, so the first tick after it carries the cascade and the rest rotate
        return new MapBudget(
            carriers,
            ticks,
            carriers,
            BAND_PIXELS,
            MAP_PIXELS,
            Math.max(0L, ticks - 1L),
            carriers <= 0 ? 0L : 1L
        );
    }

    /**
     * Returns the calls the whole sample must produce.
     *
     * @return {@code update} calls per sample across all carriers
     */
    long updatesPerSample() {
        return (long) this.carriers * this.ticksPerSample;
    }

    /**
     * Returns the colour bands computed in one sample.
     *
     * @return bands per sample across all carriers
     */
    long bandsPerSample() {
        return (long) this.carriers
            * (this.rotationUpdatesPerCarrier + CASCADE_BANDS * this.cascadeUpdatesPerCarrier);
    }

    /**
     * Returns the pixels sampled in one sample.
     *
     * @return pixels per sample across all carriers
     */
    long pixelsPerSample() {
        return (long) this.carriers
            * (this.rotationUpdatesPerCarrier * this.rotationPixels + this.cascadeUpdatesPerCarrier * this.cascadePixels);
    }

    /**
     * Returns the calls a phase of the given length must produce.
     *
     * @param seconds      phase length
     * @param sampleMillis sampling interval
     * @return {@code update} calls in the phase
     */
    long updatesIn(final int seconds, final int sampleMillis) {
        return this.updatesPerSample() * Scenario.samplesIn(seconds, sampleMillis);
    }

    /**
     * Returns the pixels a phase of the given length must sample.
     *
     * @param seconds      phase length
     * @param sampleMillis sampling interval
     * @return pixels in the phase
     */
    long pixelsIn(final int seconds, final int sampleMillis) {
        return this.pixelsPerSample() * Scenario.samplesIn(seconds, sampleMillis);
    }

    /**
     * Serialises the budget into the manifest, so the promised cost is auditable after the run.
     *
     * @return ordered map with snake case keys
     */
    Map<String, Object> toMap() {
        final Map<String, Object> map = new LinkedHashMap<>();
        map.put("carriers", this.carriers);
        map.put("ticks_per_sample", this.ticksPerSample);
        map.put("updates_per_tick", this.updatesPerTick);
        map.put("updates_per_sample", this.updatesPerSample());
        map.put("rotation_updates_per_carrier", this.rotationUpdatesPerCarrier);
        map.put("cascade_updates_per_carrier", this.cascadeUpdatesPerCarrier);
        map.put("rotation_pixels", this.rotationPixels);
        map.put("cascade_pixels", this.cascadePixels);
        map.put("bands_per_sample", this.bandsPerSample());
        map.put("pixels_per_sample", this.pixelsPerSample());
        // one colour accumulator reset per pixel: the same count before and after the allocation-free
        // band rewrite, because the rewrite changes what an accumulator is made of, not how often it runs
        map.put("accumulator_resets_per_sample", this.pixelsPerSample());
        return map;
    }
}
