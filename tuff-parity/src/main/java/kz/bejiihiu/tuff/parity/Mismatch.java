package kz.bejiihiu.tuff.parity;

import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * One case where the candidate disagreed with the reference.
 *
 * <p>A mismatch is stored with everything needed to understand it without re-running the gate: the
 * case index, the seed that generated that case, the input, both rendered results and, for a packet
 * stream, the first differing byte.
 *
 * @param caseIndex       position of the case in the run
 * @param caseSeed        seed that generated this case, replayable on its own
 * @param input           the case input
 * @param description     rendered input, for the report
 * @param expected        rendered reference result
 * @param actual          rendered candidate result
 * @param difference      one line naming what differs
 * @param byteDiff        structured byte location, when the results are packet streams
 * @param <S>             type of a case input
 */
public record Mismatch<S>(
    int caseIndex,
    long caseSeed,
    S input,
    String description,
    String expected,
    String actual,
    String difference,
    @Nullable ByteDiff byteDiff
) {

    /**
     * Renders the mismatch as report lines.
     *
     * @return the lines of this mismatch
     */
    public List<String> lines() {
        return List.of(
            "  case " + this.caseIndex + " (seed " + this.caseSeed + "): " + this.description,
            "    " + this.difference,
            "    reference: " + this.expected,
            "    candidate: " + this.actual
        );
    }
}
