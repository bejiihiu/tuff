package kz.bejiihiu.tuff.parity;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * A self contained replay of one case: the smallest thing a person needs to debug a mismatch.
 *
 * <p>The dump names the gate, the seed, the case index and the input, and shows both results. With the
 * seed and the index a generator reproduces exactly that case, so nobody has to bisect a ten thousand
 * case run to find the one that broke.
 *
 * @param gate       name of the differential run
 * @param seed       seed of the case
 * @param caseIndex  position of the case in the run
 * @param input      rendered input of the case
 * @param difference one line naming what differs
 * @param expected   rendered reference result
 * @param actual     rendered candidate result
 */
public record Repro(
    String gate,
    long seed,
    int caseIndex,
    String input,
    String difference,
    String expected,
    String actual
) {

    /**
     * Renders the dump.
     *
     * @return the dump as text, one fact per line
     */
    public String text() {
        return String.join("\n", List.of(
            "gate: " + this.gate,
            "seed: " + this.seed,
            "case: " + this.caseIndex,
            "input: " + this.input,
            "difference: " + this.difference,
            "reference: " + this.expected,
            "candidate: " + this.actual
        )) + '\n';
    }

    /**
     * Writes the dump to a file.
     *
     * @param file destination, created or replaced
     * @throws IOException if the file cannot be written
     */
    public void write(final Path file) throws IOException {
        final Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, this.text(), StandardCharsets.UTF_8);
    }
}
