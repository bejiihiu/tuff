package kz.bejiihiu.tuff.parity;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * The outcome of one differential run.
 *
 * <p>Carries the totals a gate is judged on - how many cases ran, how many disagreed, how many bytes
 * each side produced - plus the recorded mismatches and a replayable dump for the first one.
 *
 * @param name             name of the gate
 * @param seed             seed the run was generated from
 * @param cases            number of cases that ran
 * @param mismatches       number of cases the candidate got wrong
 * @param recorded         the first few mismatches, in case order
 * @param referenceWeight  total weight the reference produced
 * @param candidateWeight  total weight the candidate produced
 * @param <S>              type of a case input
 */
public record ParityReport<S>(
    String name,
    long seed,
    int cases,
    int mismatches,
    List<Mismatch<S>> recorded,
    long referenceWeight,
    long candidateWeight
) {

    /**
     * Freezes the recorded list.
     *
     * @param recorded mismatches kept by the run
     */
    public ParityReport {
        recorded = List.copyOf(recorded);
    }

    /**
     * Reports whether the candidate matched the reference on every case.
     *
     * @return {@code true} when no case disagreed
     */
    public boolean clean() {
        return this.mismatches == 0;
    }

    /**
     * Builds the replay dump of the first recorded mismatch.
     *
     * @return the dump, or empty when nothing disagreed
     */
    public Optional<Repro> repro() {
        if (this.recorded.isEmpty()) {
            return Optional.empty();
        }
        final Mismatch<S> first = this.recorded.getFirst();
        return Optional.of(new Repro(
            this.name,
            first.caseSeed(),
            first.caseIndex(),
            first.description(),
            first.difference(),
            first.expected(),
            first.actual()
        ));
    }

    /**
     * Renders the report as lines.
     *
     * <p>One summary line, then the recorded mismatches, then the dump. The summary is what a green
     * run prints, so a passing gate still proves how much it covered.
     *
     * @return the report lines
     */
    public List<String> lines() {
        final List<String> lines = new ArrayList<>();
        lines.add("[" + this.name + "] " + this.cases + " case(s), seed " + this.seed + ", "
            + (this.clean() ? "0 mismatches" : this.mismatches + " mismatch(es)")
            + ", reference " + this.referenceWeight + " byte(s), candidate " + this.candidateWeight + " byte(s)");
        for (final Mismatch<S> mismatch : this.recorded) {
            lines.addAll(mismatch.lines());
        }
        if (this.mismatches > this.recorded.size()) {
            lines.add("  ... " + (this.mismatches - this.recorded.size()) + " more mismatch(es) not shown");
        }
        final @Nullable Repro dump = this.repro().orElse(null);
        if (dump != null) {
            lines.add("  minimal repro:");
            for (final String line : dump.text().split("\n")) {
                lines.add("    " + line);
            }
        }
        return List.copyOf(lines);
    }
}
