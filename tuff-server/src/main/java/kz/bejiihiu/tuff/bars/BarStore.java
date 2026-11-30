package kz.bejiihiu.tuff.bars;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Per player bar choices on disk, durable across relogins.
 *
 * <p>This file is the feature, not an implementation detail: the reference implementation this package
 * is ported from lets the choice die with the session and calls that behaviour. A player who turns on the
 * ram bar expects it the next evening too.
 *
 * <p>The file is {@code config/tuff-bars.json}, keyed by player uuid. It starts as an empty map and only
 * grows when someone actually toggles a bar. Writes are atomic - a temporary file in the same directory,
 * then a rename - so a crash mid-write leaves the previous file intact instead of half a json document.
 * They are also synchronous: a toggle is a rare, human paced event, and a few hundred bytes on the
 * command thread are cheaper than a queue that loses the last choice on a hard stop.
 *
 * <p>A file that does not parse is not an error: the server keeps running with no stored choices, logs
 * one line, and the next toggle rewrites the file. Entries naming a bar or a surface this build does not
 * know are dropped one by one.
 *
 * <p>Ported from ServerCore bars (https://github.com/bejiihiu/servercore).
 */
public final class BarStore {

    private static final String PLAYERS = "players";

    private final Path file;
    private final Consumer<String> warnings;

    /**
     * Creates the store.
     *
     * @param file     the json file to read and write
     * @param warnings where a broken file or a failed write is reported
     */
    public BarStore(final Path file, final Consumer<String> warnings) {
        this.file = file;
        this.warnings = warnings;
    }

    /**
     * Reads the stored choices.
     *
     * @return player to bar; empty when the file does not exist, is unreadable or names nothing usable
     */
    public Map<UUID, BarId> load() {
        if (Files.notExists(this.file)) {
            return Map.of();
        }
        final String text;
        try {
            text = Files.readString(this.file, StandardCharsets.UTF_8);
        } catch (final IOException ex) {
            this.warnings.accept("bars store: " + this.file + " could not be read (" + ex.getMessage() + "), starting empty");
            return Map.of();
        }
        try {
            return decode(text);
        } catch (final JsonSyntaxException | IllegalStateException ex) {
            this.warnings.accept("bars store: " + this.file + " is not a valid bars file (" + ex.getMessage()
                + "), starting empty; the next toggle rewrites it");
            return Map.of();
        }
    }

    /**
     * Writes the choices atomically.
     *
     * @param choices player to bar, usually {@link BarPreferences#snapshot()}
     */
    public void save(final Map<UUID, BarId> choices) {
        final String text = encode(choices);
        final Path absolute = this.file.toAbsolutePath();
        final Path temporary = absolute.resolveSibling(absolute.getFileName() + ".tmp");
        try {
            final Path parent = absolute.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(temporary, text, StandardCharsets.UTF_8);
            this.move(temporary, absolute);
        } catch (final IOException ex) {
            this.warnings.accept("bars store: " + absolute + " could not be written (" + ex.getMessage() + ")");
        }
    }

    /**
     * Renders choices as the json document this store reads.
     *
     * @param choices player to bar
     * @return the document, with a trailing newline
     */
    static String encode(final Map<UUID, BarId> choices) {
        final JsonObject players = new JsonObject();
        for (final Map.Entry<UUID, BarId> entry : choices.entrySet()) {
            players.addProperty(entry.getKey().toString(), entry.getValue().key());
        }
        final JsonObject root = new JsonObject();
        root.add(PLAYERS, players);
        return root + "\n";
    }

    /**
     * Reads the json document this store writes.
     *
     * @param text the file contents
     * @return player to bar; entries naming an unknown bar are dropped
     * @throws IllegalStateException if the document's shape is not the one this store writes
     */
    static Map<UUID, BarId> decode(final String text) {
        final JsonElement parsed = JsonParser.parseString(text);
        final Map<UUID, BarId> choices = new LinkedHashMap<>();
        if (!parsed.isJsonObject()) {
            throw new IllegalStateException("the root is not an object");
        }
        final JsonElement players = parsed.getAsJsonObject().get(PLAYERS);
        if (players == null || players.isJsonNull()) {
            return Map.of();
        }
        if (!players.isJsonObject()) {
            throw new IllegalStateException("'" + PLAYERS + "' is not an object");
        }
        for (final Map.Entry<String, JsonElement> entry : players.getAsJsonObject().entrySet()) {
            final UUID uuid;
            try {
                uuid = UUID.fromString(entry.getKey());
            } catch (IllegalArgumentException _) {
                continue;
            }
            if (!entry.getValue().isJsonPrimitive() || !entry.getValue().getAsJsonPrimitive().isString()) {
                continue;
            }
            final BarId bar = BarId.byKey(entry.getValue().getAsString());
            if (bar != null) {
                choices.put(uuid, bar);
            }
        }
        return Map.copyOf(choices);
    }

    private void move(final Path from, final Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException _) {
            // not every filesystem can rename atomically; replacing is still better than truncating
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
