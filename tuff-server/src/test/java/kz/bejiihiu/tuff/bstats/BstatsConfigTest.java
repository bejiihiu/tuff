package kz.bejiihiu.tuff.bstats;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The consent rules: which values switch reporting on, and which ones are refused instead of guessed.
 */
class BstatsConfigTest {

    @TempDir
    Path directory;

    @Test
    void aMissingFileLeavesReportingOff() {
        final BstatsConfig.Result result = BstatsConfig.readId(this.directory.resolve("tuff.yml"));

        assertEquals(0, result.serviceId());
        assertTrue(result.valid());
        assertFalse(result.enabled());
        assertNull(result.problem());
    }

    @Test
    void zeroIsAValidAnswerAndMeansOff() throws IOException {
        final Path file = this.write("bstats:\n  plugin-id: 0\n");

        final BstatsConfig.Result result = BstatsConfig.readId(file);

        assertEquals(0, result.serviceId());
        assertTrue(result.valid());
        assertFalse(result.enabled());
    }

    @Test
    void aPositiveIdTurnsReportingOn() throws IOException {
        final Path file = this.write("bstats:\n  plugin-id: 19904\n");

        final BstatsConfig.Result result = BstatsConfig.readId(file);

        assertEquals(19904, result.serviceId());
        assertTrue(result.valid());
        assertTrue(result.enabled());
    }

    @Test
    void aNegativeIdIsRefusedWithOneLine() throws IOException {
        final Path file = this.write("bstats:\n  plugin-id: -7\n");

        final BstatsConfig.Result result = BstatsConfig.readId(file);

        assertEquals(0, result.serviceId());
        assertFalse(result.valid());
        assertFalse(result.enabled());
        assertNotNull(result.problem());
        assertTrue(result.problem().contains("bstats.plugin-id"));
    }

    @Test
    void wordsAreRefusedInsteadOfParsedIntoAnId() throws IOException {
        final Path file = this.write("bstats:\n  plugin-id: tuff\n");

        final BstatsConfig.Result result = BstatsConfig.readId(file);

        assertEquals(0, result.serviceId());
        assertFalse(result.valid());
        assertNotNull(result.problem());
    }

    @Test
    void theSharedConfigIsCreatedWithAUuidOnFirstUse() {
        final Path file = this.directory.resolve("bStats").resolve("config.yml");

        final BstatsConfig.Consent consent = BstatsConfig.readConsent(file);

        assertTrue(Files.isRegularFile(file));
        assertTrue(consent.enabled());
        assertFalse(consent.serverUuid().isBlank());
        assertFalse(consent.logFailedRequests());
    }

    @Test
    void theSharedConfigOptOutIsHonoured() throws IOException {
        final Path file = this.directory.resolve("bStats").resolve("config.yml");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "enabled: false\nserverUuid: 8b7b1c8e-6d8a-4d33-9c29-3f2b3b6e1d5a\n");

        final BstatsConfig.Consent consent = BstatsConfig.readConsent(file);

        assertFalse(consent.enabled());
        assertEquals("8b7b1c8e-6d8a-4d33-9c29-3f2b3b6e1d5a", consent.serverUuid());
    }

    private Path write(final String yaml) throws IOException {
        final Path file = this.directory.resolve("tuff.yml");
        Files.writeString(file, yaml);
        return file;
    }
}
