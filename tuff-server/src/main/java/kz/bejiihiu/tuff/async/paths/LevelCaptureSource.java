package kz.bejiihiu.tuff.async.paths;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.jspecify.annotations.Nullable;

/**
 * Reads sections of a running server level for {@link SectionSnapshotCache}.
 *
 * <p>Every method here must be called on the region thread that owns the level, which is the caller
 * of the capture. Nothing is cached, nothing is held: the source exists for the duration of one
 * capture and only answers questions about the live world.
 */
final class LevelCaptureSource implements SectionSnapshotCache.CaptureSource {

    private final ServerLevel level;

    /**
     * Creates a source over a level.
     *
     * @param level level whose sections are read
     */
    LevelCaptureSource(final ServerLevel level) {
        this.level = level;
    }

    @Override
    public boolean isChunkLoaded(final int chunkX, final int chunkZ) {
        return this.level.getChunkSource().getChunkNow(chunkX, chunkZ) != null;
    }

    @Override
    public int highestFilledSectionIndex(final int chunkX, final int chunkZ) {
        final @Nullable LevelChunk chunk = this.level.getChunkSource().getChunkNow(chunkX, chunkZ);
        return chunk == null ? -1 : chunk.getHighestFilledSectionIndex();
    }

    @Override
    public @Nullable PalettedContainer<BlockState> states(final int chunkX, final int chunkZ, final int sectionIndex) {
        final @Nullable LevelChunk chunk = this.level.getChunkSource().getChunkNow(chunkX, chunkZ);
        if (chunk == null) {
            return null;
        }
        final LevelChunkSection[] sections = chunk.getSections();
        if (sectionIndex < 0 || sectionIndex >= sections.length) {
            return null;
        }
        final @Nullable LevelChunkSection section = sections[sectionIndex];
        return section == null ? null : section.getStates();
    }

    @Override
    public int minY() {
        return this.level.getMinY();
    }

    @Override
    public int height() {
        return this.level.getHeight();
    }

    @Override
    public WorldBorder border() {
        return this.level.getWorldBorder();
    }
}
