package kz.bejiihiu.tuff.bars;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The one thing the reference implementation deliberately does not do: a bar choice that survives a
 * relogin. A broken file is a warning, never a crash, and a write is atomic.
 */
class BarStoreTest {

    @TempDir
    Path directory;

    private final List<String> warnings = new ArrayList<>();

    private final UUID alice = UUID.fromString("00000000-0000-0000-0000-00000000000a");

    private final UUID bob = UUID.fromString("00000000-0000-0000-0000-00000000000b");

    @Test
    void aChoiceSurvivesAWriteAndARead() {
        final Path file = this.directory.resolve("tuff-bars.json");
        final BarStore store = new BarStore(file, this.warnings::add);

        store.save(Map.of(this.alice, BarId.RAM, this.bob, BarId.WORLD));
        final Map<UUID, BarId> loaded = new BarStore(file, this.warnings::add).load();

        assertEquals(Map.of(this.alice, BarId.RAM, this.bob, BarId.WORLD), loaded);
        assertTrue(this.warnings.isEmpty(), () -> "a clean round trip warns about nothing: " + this.warnings);
    }

    @Test
    void aMissingFileIsAnEmptyMapAndNotAWarning() {
        final BarStore store = new BarStore(this.directory.resolve("never-written.json"), this.warnings::add);

        assertTrue(store.load().isEmpty());
        assertTrue(this.warnings.isEmpty(), () -> "a fresh server is not a problem: " + this.warnings);
    }

    @Test
    void aChoiceThatWasTurnedOffIsGoneFromTheFile() {
        final Path file = this.directory.resolve("tuff-bars.json");
        final BarStore store = new BarStore(file, this.warnings::add);
        store.save(Map.of(this.alice, BarId.RAM));

        store.save(Map.of());

        assertTrue(new BarStore(file, this.warnings::add).load().isEmpty());
    }

    @Test
    void aCorruptFileStartsEmptyAndIsReported() throws IOException {
        final Path file = this.directory.resolve("tuff-bars.json");
        Files.writeString(file, "{ this is not json", StandardCharsets.UTF_8);

        final Map<UUID, BarId> loaded = new BarStore(file, this.warnings::add).load();

        assertTrue(loaded.isEmpty(), "a broken file must not take a player's login down");
        assertEquals(1, this.warnings.size(), () -> "one line, not one per player: " + this.warnings);
        assertTrue(this.warnings.get(0).contains("not a valid bars file"), this.warnings.get(0));
    }

    @Test
    void entriesNamingAnUnknownBarOrAPlayerAreDroppedOneByOne() {
        final String text = """
            {"players": {
              "00000000-0000-0000-0000-00000000000a": "ram",
              "00000000-0000-0000-0000-00000000000b": "net",
              "not-a-uuid": "tps"
            }}
            """;

        final Map<UUID, BarId> loaded = BarStore.decode(text);

        assertEquals(Map.of(this.alice, BarId.RAM), loaded, "net is not a bar of this build, and the uuid is junk");
        assertFalse(loaded.containsKey(this.bob));
    }

    @Test
    void whatIsWrittenIsWhatIsRead() {
        final Map<UUID, BarId> choices = Map.of(this.alice, BarId.MSPT);

        final Map<UUID, BarId> parsed = BarStore.decode(BarStore.encode(choices));

        assertEquals(choices, parsed);
    }

    @Test
    void aWriteLeavesNoTemporaryFileBehind() throws IOException {
        final Path file = this.directory.resolve("tuff-bars.json");
        final BarStore store = new BarStore(file, this.warnings::add);

        store.save(Map.of(this.alice, BarId.TPS));

        assertTrue(Files.isRegularFile(file), "the file is there");
        assertFalse(Files.exists(this.directory.resolve("tuff-bars.json.tmp")), "the rename consumed the temporary file");
        assertTrue(Files.readString(file, StandardCharsets.UTF_8).contains("\"tps\""), "the store writes the bar key");
    }

    @Test
    void theStoreCreatesItsParentDirectories() {
        final Path file = this.directory.resolve("missing").resolve("deeper").resolve("tuff-bars.json");
        final BarStore store = new BarStore(file, this.warnings::add);

        store.save(Map.of(this.alice, BarId.RAM));

        assertTrue(Files.isRegularFile(file), "the store creates its parent directories");
        assertTrue(this.warnings.isEmpty(), () -> "creating the folder worked: " + this.warnings);
    }
}
