package kz.bejiihiu.tuff.parity;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The runner has to pass a correct candidate, fail a wrong one, and hand back a replay of the case that
 * broke - including when the candidate only breaks on one case in a thousand.
 */
class DifferentialRunTest {

    /**
     * Line "length" per case: how many packets a fake pipeline emits, taken from the case itself.
     *
     * @param packets how many packets the case produces
     * @param payload bytes per packet, filled with that value
     * @param broken  whether the candidate must disagree on this case
     */
    private record Case(int packets, int payload, boolean broken) {
    }

    @Test
    void aFaithfulCandidatePassesAndTheTotalsAddUp() {
        final List<Case> cases = List.of(new Case(3, 4, false), new Case(0, 0, false), new Case(7, 2, false));
        try (Lane.WorkerLane worker = Lane.Lanes.worker("parity-test-worker")) {
            final ParityReport<Case> report = DifferentialRun.<Case, ByteStream>builder("faithful")
                .seed(11L)
                .cases(cases)
                .describe(c -> c.packets() + "x" + c.payload())
                .reference(DifferentialRunTest::pipeline)
                .candidate(DifferentialRunTest::pipeline)
                .difference(Difference.bytes())
                .weight(ByteStream::totalBytes)
                .region(Lane.Lanes.region())
                .worker(worker)
                .build()
                .run();

            assertTrue(report.clean(), report.lines().toString());
            assertEquals(3, report.cases());
            assertEquals(0, report.mismatches());
            assertEquals(3 * 4 + 0 + 7 * 2, report.referenceWeight());
            assertEquals(report.referenceWeight(), report.candidateWeight());
            assertTrue(report.lines().getFirst().contains("3 case(s), seed 11, 0 mismatches"),
                report.lines().getFirst());
            assertTrue(report.repro().isEmpty());
            assertNotNull(worker.observed(), "the candidate must have run on the worker lane");
            assertNotEquals(Thread.currentThread(), worker.observed());
        }
    }

    @Test
    void oneBrokenCaseOutOfManyIsCaughtWithAReplayableDump(@TempDir final Path directory) throws IOException {
        final List<Case> cases = new ArrayList<>();
        for (int index = 0; index < 500; index++) {
            // exactly one case disagrees and it is not the first one
            cases.add(new Case(2, 3, index == 137));
        }
        try (Lane.WorkerLane worker = Lane.Lanes.worker("parity-test-worker")) {
            final ParityReport<Case> report = DifferentialRun.<Case, ByteStream>builder("one broken case")
                .seed(99L)
                .cases(cases)
                .describe(c -> "2 packets")
                .reference(DifferentialRunTest::pipeline)
                .candidate(DifferentialRunTest::brokenPipeline)
                .difference(Difference.bytes())
                .weight(ByteStream::totalBytes)
                .region(Lane.Lanes.region())
                .worker(worker)
                .build()
                .run();

            assertFalse(report.clean());
            assertEquals(1, report.mismatches());
            final Mismatch<Case> mismatch = report.recorded().getFirst();
            assertEquals(137, mismatch.caseIndex());
            assertEquals(Seeded.mix(99L, 137), mismatch.caseSeed());
            final ByteDiff diff = mismatch.byteDiff();
            assertNotNull(diff, "a packet difference must be located");
            assertEquals(1, diff.packetIndex(), "the second packet is the wrong one");

            final Repro dump = report.repro().orElseThrow();
            assertEquals(137, dump.caseIndex());
            assertTrue(dump.text().contains("gate: one broken case"), dump.text());
            assertTrue(dump.text().contains("seed: " + Seeded.mix(99L, 137)), dump.text());

            final Path file = directory.resolve("repro.txt");
            dump.write(file);
            assertEquals(dump.text(), Files.readString(file));
        }
    }

    @Test
    void aCandidateThatThrowsWhereTheReferenceDidNotIsAMismatch() {
        final List<Case> cases = List.of(new Case(1, 1, false), new Case(1, 1, true));
        try (Lane.WorkerLane worker = Lane.Lanes.worker("parity-test-worker")) {
            final ParityReport<Case> report = DifferentialRun.<Case, ByteStream>builder("throwing candidate")
                .seed(5L)
                .cases(cases)
                .describe(c -> "case")
                .reference(DifferentialRunTest::pipeline)
                .candidate(input -> {
                    if (input.broken()) {
                        throw new IllegalStateException("the pool died");
                    }
                    return pipeline(input);
                })
                .difference(Difference.bytes())
                .region(Lane.Lanes.region())
                .worker(worker)
                .build()
                .run();

            assertEquals(1, report.mismatches());
            assertTrue(report.recorded().getFirst().difference().contains("the candidate threw"),
                report.recorded().getFirst().difference());
        }
    }

    @Test
    void aMissingPacketIsReportedAsAnExtraOrMissingOne() {
        final List<Case> cases = List.of(new Case(2, 3, false));
        try (Lane.WorkerLane worker = Lane.Lanes.worker("parity-test-worker")) {
            final ParityReport<Case> report = DifferentialRun.<Case, ByteStream>builder("dropped packet")
                .seed(1L)
                .cases(cases)
                .describe(c -> "2 packets")
                .reference(DifferentialRunTest::pipeline)
                .candidate(input -> {
                    // the payload of the first packet is right, the second one is never sent
                    final byte[] payload = new byte[input.payload()];
                    Arrays.fill(payload, (byte) input.payload());
                    return ByteStream.of(payload);
                })
                .difference(Difference.bytes())
                .region(Lane.Lanes.region())
                .worker(worker)
                .build()
                .run();

            assertEquals(1, report.mismatches());
            final ByteDiff diff = report.recorded().getFirst().byteDiff();
            assertNotNull(diff);
            assertEquals(1, diff.packetIndex(), "the packet the candidate never sent");
            assertTrue(diff.lengthMismatch());
        }
    }

    /**
     * The synchronous reference: one packet per requested line, each filled with the payload byte.
     *
     * @param input case to render
     * @return the packet stream
     */
    private static ByteStream pipeline(final Case input) {
        return render(input, false);
    }

    /**
     * The candidate: identical to the reference except on a case marked broken, where it flips the last
     * byte of the second packet. That is the smallest possible offload bug.
     *
     * @param input case to render
     * @return the packet stream
     */
    private static ByteStream brokenPipeline(final Case input) {
        return render(input, input.broken());
    }

    private static ByteStream render(final Case input, final boolean breakIt) {
        final List<byte[]> packets = new ArrayList<>(input.packets());
        for (int packet = 0; packet < input.packets(); packet++) {
            final byte[] payload = new byte[input.payload()];
            Arrays.fill(payload, (byte) input.payload());
            if (breakIt && packet == 1) {
                payload[payload.length - 1] = (byte) (payload[payload.length - 1] + 1);
            }
            packets.add(payload);
        }
        return ByteStream.of(packets);
    }
}

