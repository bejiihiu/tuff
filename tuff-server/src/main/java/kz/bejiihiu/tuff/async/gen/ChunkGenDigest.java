package kz.bejiihiu.tuff.async.gen;

import io.papermc.paper.threadedregions.RegionizedServer;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.jspecify.annotations.Nullable;

/**
 * Dumps a byte level fingerprint of a square of generated chunks.
 *
 * <p>This is the comparison half of the parity gate, not a metric: two runs with the same seed have
 * to produce the same file, so the digest covers exactly the things a different execution thread
 * could change - the serialized chunk data, the persisted status and the generator the level was
 * built with. Anything that is only a property of the run (time, file order, thread names) is kept
 * out of the hashed part, which is why the header is separate from the line block.
 *
 * <p>Runs on region threads. Every chunk is read on the thread that owns it through the region task
 * queue, which is the same routing {@code RegionScheduler#execute} does and needs no plugin. Chunks
 * are never loaded by this command: a missing chunk is reported as {@code MISSING} so a harness
 * that forgot its {@code forceload} fails loudly instead of generating a different world mid-run.
 */
public final class ChunkGenDigest {

    private static final String OUTPUT_DIRECTORY = "debug/gen-digest";

    private static final HexFormat HEX = HexFormat.of();

    private ChunkGenDigest() {
    }

    /**
     * Result of one digest run.
     *
     * @param success     whether the file was written
     * @param lines       lines to show the sender
     * @param file        written file, or {@code null} when nothing was written
     * @param combinedSha digest of the chunk lines, or {@code null} on failure
     * @param chunks      number of chunks covered
     * @param missing     number of chunks that were not loaded
     */
    public record Result(
        boolean success,
        List<String> lines,
        @Nullable Path file,
        @Nullable String combinedSha,
        int chunks,
        int missing
    ) {
    }

    /**
     * Captures the square around chunk {@code (0, 0)}.
     *
     * <p>Must be called from a thread that may schedule region work, normally the global tick thread.
     * The callback runs once, on whichever region thread finishes the last chunk.
     *
     * @param level  level to read
     * @param radius chunks to each side, at least {@code 0}
     * @param done   receives the result
     * @throws NullPointerException     if an argument is {@code null}
     * @throws IllegalArgumentException if the radius is negative
     */
    public static void capture(final ServerLevel level, final int radius, final Consumer<Result> done) {
        final int side = 2 * radius + 1;
        final int total = side * side;
        final long startedNanos = System.nanoTime();
        final Map<Long, String> chunks = new ConcurrentHashMap<>(Math.max(16, total));
        final AtomicInteger remaining = new AtomicInteger(total);
        final AtomicBoolean finished = new AtomicBoolean();
        final String header = header(level, radius, total);
        final RegionizedServer server = RegionizedServer.getInstance();
        for (int chunkX = -radius; chunkX <= radius; chunkX++) {
            for (int chunkZ = -radius; chunkZ <= radius; chunkZ++) {
                final int x = chunkX;
                final int z = chunkZ;
                server.taskQueue.queueTickTaskQueue(level, x, z, () -> {
                    chunks.put(key(x, z), line(level, x, z));
                    if (remaining.decrementAndGet() != 0) {
                        return;
                    }
                    if (!finished.compareAndSet(false, true)) {
                        return;
                    }
                    done.accept(write(level, radius, header, chunks, startedNanos));
                });
            }
        }
    }

    /**
     * Builds the header lines that describe the run but are not part of the compared block.
     *
     * @param level  level being read
     * @param radius radius of the square
     * @param total  number of chunks in the square
     * @return the header text, newline terminated
     */
    private static String header(final ServerLevel level, final int radius, final int total) {
        final StringBuilder out = new StringBuilder(256);
        out.append("# tuff gen digest\n");
        out.append("# world=").append(level.getWorld().getName()).append('\n');
        out.append("# dimension=").append(level.dimension().identifier()).append('\n');
        out.append("# seed=").append(level.getSeed()).append('\n');
        out.append("# generator=").append(level.getChunkSource().getGenerator().getClass().getName()).append('\n');
        out.append("# biome-source=")
            .append(level.getChunkSource().getGenerator().getBiomeSource().getClass().getName())
            .append('\n');
        out.append("# center=0,0\n");
        out.append("# radius=").append(radius).append('\n');
        out.append("# chunks=").append(total).append('\n');
        return out.toString();
    }

    /**
     * Fingerprints one chunk.
     *
     * @param level  level the chunk belongs to
     * @param chunkX chunk x
     * @param chunkZ chunk z
     * @return one line of the compared block
     */
    private static String line(final ServerLevel level, final int chunkX, final int chunkZ) {
        final @Nullable LevelChunk chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            return chunkX + " " + chunkZ + " MISSING -";
        }
        final String status = chunk.getPersistedStatus().getName();
        final String checksum;
        try {
            checksum = checksum(level, chunk);
        } catch (RuntimeException | IOException failure) {
            return chunkX + " " + chunkZ + ' ' + status + " ERROR " + failure.getClass().getSimpleName();
        }
        return chunkX + " " + chunkZ + ' ' + status + ' ' + checksum;
    }

    /**
     * Serializes one chunk and hashes the bytes.
     *
     * <p>{@link SerializableChunkData#copyOf(ServerLevel, net.minecraft.world.level.chunk.ChunkAccess)}
     * is the same snapshot the save path writes, built here on the region thread, so a comparison of
     * two runs compares the same artifact the server would have put on disk.
     *
     * @param level level the chunk belongs to
     * @param chunk chunk to serialize
     * @return lowercase hex sha-256 of the uncompressed NBT
     * @throws IOException if the NBT writer fails
     */
    private static String checksum(final ServerLevel level, final LevelChunk chunk) throws IOException {
        final CompoundTag tag = SerializableChunkData.copyOf(level, chunk).write();
        final ByteArrayOutputStream bytes = new ByteArrayOutputStream(64 * 1024);
        try (DataOutputStream output = new DataOutputStream(bytes)) {
            NbtIo.write(tag, output);
        }
        return HEX.formatHex(sha256().digest(bytes.toByteArray()));
    }

    /**
     * Writes the digest file and builds the result the sender sees.
     *
     * @param level        level that was read
     * @param radius       radius of the square
     * @param header       header block
     * @param chunks       captured lines keyed by chunk coordinates
     * @param startedNanos start of the run
     * @return the result
     */
    private static Result write(
        final ServerLevel level,
        final int radius,
        final String header,
        final Map<Long, String> chunks,
        final long startedNanos
    ) {
        final List<String> sorted = new ArrayList<>(chunks.values());
        sorted.sort(Comparator.comparing(ChunkGenDigest::sortKey));
        int missing = 0;
        for (final String line : sorted) {
            if (line.endsWith(" MISSING -")) {
                missing++;
            }
        }
        final String block = String.join("\n", sorted) + '\n';
        final String combined = HEX.formatHex(sha256().digest(block.getBytes(StandardCharsets.UTF_8)));
        final long elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L;
        final Path file = Path.of(OUTPUT_DIRECTORY, "seed-" + level.getSeed() + "-r" + radius + ".txt");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, header
                + "# chunks-captured=" + sorted.size() + '\n'
                + "# missing=" + missing + '\n'
                + "# sha256=" + combined + '\n'
                + block, StandardCharsets.UTF_8);
        } catch (IOException failure) {
            return new Result(
                false,
                List.of("gen digest: could not write " + file + " (" + failure.getClass().getSimpleName() + ')'),
                null,
                combined,
                sorted.size(),
                missing
            );
        }
        final List<String> lines = new ArrayList<>(4);
        lines.add("gen digest: " + sorted.size() + " chunks, " + missing + " missing, " + elapsedMillis + "ms");
        lines.add("sha256: " + combined);
        lines.add("file: " + file);
        if (missing > 0) {
            lines.add("the square was not fully loaded; run the forceload first, a digest over a half loaded "
                + "world cannot be compared between runs");
        }
        return new Result(true, List.copyOf(lines), file, combined, sorted.size(), missing);
    }

    /**
     * Sorts a captured line by chunk coordinates.
     *
     * <p>Lines start with {@code x z}, and region threads finish in any order, so the comparison has
     * to be made order independent here.
     *
     * @param line captured line
     * @return a sortable key with chunk x and z in the high bits
     */
    private static long sortKey(final String line) {
        final int firstSpace = line.indexOf(' ');
        final int secondSpace = line.indexOf(' ', firstSpace + 1);
        return key(
            Integer.parseInt(line.substring(0, firstSpace)),
            Integer.parseInt(line.substring(firstSpace + 1, secondSpace))
        );
    }

    /**
     * Packs chunk coordinates into a map key.
     *
     * @param chunkX chunk x
     * @param chunkZ chunk z
     * @return the key
     */
    private static long key(final int chunkX, final int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFF_FFFFL);
    }

    /**
     * Returns a fresh sha-256 digest.
     *
     * @return the digest
     * @throws IllegalStateException if the runtime does not have sha-256, which no supported JDK can
     *                               happen
     */
    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IllegalStateException("SHA-256 is unavailable", missing);
        }
    }
}
