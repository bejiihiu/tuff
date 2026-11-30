package kz.bejiihiu.tuff.maps;

import com.google.common.collect.Iterables;
import com.google.common.collect.LinkedHashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.collect.Multisets;
import net.minecraft.util.Mth;
import net.minecraft.world.level.material.MapColor;

/**
 * One map window, driven the way {@code MapItem.update} drives it, with only the colour picker swapped.
 *
 * <p>This exists because the real method needs a loaded level: nothing in this test source set can build
 * a {@code ServerLevel}, so the gate rebuilds the loop around a deterministic world and compares the two
 * pickers over it. Everything the patch does not touch is transcribed from
 * {@code MapItem.update} - the {@code step & 15} rotation, the {@code foundConsecutiveChanges} cascade,
 * the window and dither bounds, the water and height brightness - so a difference between the two runs
 * can only come from the picker. The wiring of the shipped method itself is held by the contract test.
 *
 * <p>The world is a pure function of block coordinates, so a case replays exactly: a cell of four by four
 * blocks gives its colour to most of its columns (that is what makes neighbouring samples agree and ties
 * common), one column in eight uses its own hash, and a changing world rotates every third cell once per
 * pass.
 */
final class MapBandHarness {

    /**
     * The two sides of the gate.
     */
    interface Tally {

        void reset();

        void add(MapColor color);

        void add(MapColor color, int weight);

        MapColor dominant();
    }

    /**
     * What vanilla did: a multiset per pixel, copied sorted by count to read the first entry.
     */
    static final class MultisetTally implements Tally {

        private Multiset<MapColor> counts = LinkedHashMultiset.create();

        @Override
        public void reset() {
            this.counts = LinkedHashMultiset.create();
        }

        @Override
        public void add(final MapColor color) {
            this.counts.add(color);
        }

        @Override
        public void add(final MapColor color, final int weight) {
            this.counts.add(color, weight);
        }

        @Override
        public MapColor dominant() {
            return Iterables.getFirst(Multisets.copyHighestCountFirst(this.counts), MapColor.NONE);
        }
    }

    /**
     * What the patch calls.
     */
    static final class ShippedTally implements Tally {

        private final MapColorTally tally = new MapColorTally();

        @Override
        public void reset() {
            this.tally.reset();
        }

        @Override
        public void add(final MapColor color) {
            this.tally.add(color);
        }

        @Override
        public void add(final MapColor color, final int weight) {
            this.tally.add(color, weight);
        }

        @Override
        public MapColor dominant() {
            return this.tally.dominant();
        }
    }

    /**
     * The colours the fixture world can show. {@link MapColor#NONE} is here on purpose: a column that
     * bottoms out at the world floor leaves it as the surface colour and vanilla counted it too.
     */
    private static final MapColor[] PALETTE = {
        MapColor.NONE,
        MapColor.GRASS,
        MapColor.SAND,
        MapColor.STONE,
        MapColor.DIRT,
        MapColor.WATER,
        MapColor.SNOW,
        MapColor.WOOD,
    };

    /**
     * {@code MapItem.IMAGE_WIDTH} and {@code MapItem.IMAGE_HEIGHT}, repeated so the harness does not load
     * the item class.
     */
    private static final int IMAGE = 128;

    private final int scale;
    private final boolean ceiling;
    private final boolean changing;

    /**
     * Describes one window: how many blocks a pixel covers, whether the dimension has a ceiling and whether
     * the world changes between passes.
     *
     * @param scale    blocks per pixel, {@code 1 << data.scale}
     * @param ceiling  whether the dimension halves the radius and paints a constant colour
     * @param changing whether every third cell of the world rotates its colour once per pass
     */
    MapBandHarness(final int scale, final boolean ceiling, final boolean changing) {
        this.scale = scale;
        this.ceiling = ceiling;
        this.changing = changing;
    }

    /**
     * The result of a whole run: the colours after every pass and how many bands each pass painted.
     *
     * @param colorsPerPass the colour array after each pass, copied
     * @param bandsPerPass  how many {@code imgX} bands each pass entered
     */
    record Run(byte[][] colorsPerPass, int[] bandsPerPass) {
    }

    /**
     * Runs {@code passes} updates of the window, exactly as many as a map takes to cover itself once.
     *
     * @param passes how many updates to run
     * @param tally  the picker under test
     * @return the colours and band counts of every pass
     */
    Run run(final int passes, final Tally tally) {
        final byte[][] colorsPerPass = new byte[passes][];
        final int[] bandsPerPass = new int[passes];
        final byte[] colors = new byte[IMAGE * IMAGE];

        final int radius = this.ceiling ? IMAGE / this.scale / 2 : IMAGE / this.scale;
        final int centerX = 0;
        final int centerZ = 0;
        final int playerImgX = 64;
        final int playerImgY = 64;
        int step = 0;

        for (int pass = 0; pass < passes; pass++) {
            step++;
            final int epoch = pass;
            boolean foundConsecutiveChanges = false;
            int bands = 0;

            for (int imgX = playerImgX - radius + 1; imgX < playerImgX + radius; imgX++) {
                if ((imgX & 15) == (step & 15) || foundConsecutiveChanges) {
                    foundConsecutiveChanges = false;
                    bands++;
                    double previousAverageAreaHeight = 0.0;

                    for (int imgY = playerImgY - radius - 1; imgY < playerImgY + radius; imgY++) {
                        if (imgX >= 0 && imgY >= -1 && imgX < IMAGE && imgY < IMAGE) {
                            final int distanceToPlayerSqr = Mth.square(imgX - playerImgX) + Mth.square(imgY - playerImgY);
                            final boolean ditherBlack = distanceToPlayerSqr > (radius - 2) * (radius - 2);
                            final int minX = (centerX / this.scale + imgX - 64) * this.scale;
                            final int minZ = (centerZ / this.scale + imgY - 64) * this.scale;

                            tally.reset();
                            int waterDepth = 0;
                            double averageAreaHeight = 0.0;
                            if (this.ceiling) {
                                int ceilingNoise = minX + minZ * 231871;
                                ceilingNoise = ceilingNoise * ceilingNoise * 31287121 + ceilingNoise * 11;
                                if ((ceilingNoise >> 20 & 1) == 0) {
                                    tally.add(MapColor.DIRT, 10);
                                } else {
                                    tally.add(MapColor.STONE, 100);
                                }
                                averageAreaHeight = 100.0;
                            } else {
                                for (int deltaX = 0; deltaX < this.scale; deltaX++) {
                                    for (int deltaZ = 0; deltaZ < this.scale; deltaZ++) {
                                        final int blockX = minX + deltaX;
                                        final int blockZ = minZ + deltaZ;
                                        final MapColor surface = this.surface(blockX, blockZ, epoch);
                                        if (surface == MapColor.WATER) {
                                            waterDepth += this.waterDepth(blockX, blockZ);
                                        }
                                        averageAreaHeight += (double) this.columnY(blockX, blockZ) / (this.scale * this.scale);
                                        tally.add(surface);
                                    }
                                }
                            }

                            waterDepth /= this.scale * this.scale;
                            final MapColor color = tally.dominant();
                            final MapColor.Brightness brightness;
                            if (color == MapColor.WATER) {
                                final double diff = waterDepth * 0.1 + (imgX + imgY & 1) * 0.2;
                                if (diff < 0.5) {
                                    brightness = MapColor.Brightness.HIGH;
                                } else if (diff > 0.9) {
                                    brightness = MapColor.Brightness.LOW;
                                } else {
                                    brightness = MapColor.Brightness.NORMAL;
                                }
                            } else {
                                final double diff = (averageAreaHeight - previousAverageAreaHeight) * 4.0 / (this.scale + 4)
                                    + ((imgX + imgY & 1) - 0.5) * 0.4;
                                if (diff > 0.6) {
                                    brightness = MapColor.Brightness.HIGH;
                                } else if (diff < -0.6) {
                                    brightness = MapColor.Brightness.LOW;
                                } else {
                                    brightness = MapColor.Brightness.NORMAL;
                                }
                            }

                            previousAverageAreaHeight = averageAreaHeight;
                            if (imgY >= 0 && distanceToPlayerSqr < radius * radius && (!ditherBlack || (imgX + imgY & 1) != 0)) {
                                foundConsecutiveChanges |= updateColor(colors, imgX, imgY, color.getPackedId(brightness));
                            }
                        }
                    }
                }
            }

            bandsPerPass[pass] = bands;
            colorsPerPass[pass] = colors.clone();
        }
        return new Run(colorsPerPass, bandsPerPass);
    }

    /**
     * Writes one pixel exactly the way {@code MapItemSavedData.updateColor} does, minus the synchronized
     * block and the holder fan out.
     *
     * @param colors   the image being painted
     * @param x        image column
     * @param y        image row
     * @param newColor the packed id of the new colour
     * @return whether the pixel actually changed
     */
    private static boolean updateColor(final byte[] colors, final int x, final int y, final byte newColor) {
        final int index = x + y * IMAGE;
        if (colors[index] != newColor) {
            colors[index] = newColor;
            return true;
        }
        return false;
    }

    /**
     * The colour a column surfaces with, from a stable hash of its block coordinates.
     *
     * @param blockX block column
     * @param blockZ block row
     * @param epoch  pass number, used only by the changing world
     * @return the surface colour of the column
     */
    private MapColor surface(final int blockX, final int blockZ, final int epoch) {
        final int cell = hash(blockX >> 2, blockZ >> 2);
        final int fine = hash(blockX, blockZ);
        int index = Math.floorMod((fine & 7) == 0 ? fine : cell, PALETTE.length);
        if (this.changing && Math.floorMod(cell, 3) == 0) {
            index = Math.floorMod(index + epoch, PALETTE.length);
        }
        return PALETTE[index];
    }

    /**
     * The height the column's surface block sits at.
     *
     * @param blockX block column
     * @param blockZ block row
     * @return the surface height of the column
     */
    private int columnY(final int blockX, final int blockZ) {
        return 64 + Math.floorMod(hash(blockX, blockZ), 6);
    }

    /**
     * How many fluid blocks sit under a water surface, as the descent in the real loop would count them.
     *
     * @param blockX block column
     * @param blockZ block row
     * @return the water depth of the column
     */
    private int waterDepth(final int blockX, final int blockZ) {
        return 1 + Math.floorMod(hash(blockX, blockZ) >>> 4, 3);
    }

    private static int hash(final int x, final int z) {
        int mixed = x * 374761393 + z * 668265263;
        mixed = (mixed ^ (mixed >>> 13)) * 1274126177;
        return mixed ^ (mixed >>> 16);
    }
}
