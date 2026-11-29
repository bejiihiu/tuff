package kz.bejiihiu.tuff.parity;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Byte level comparison: the gate has to name the packet and the byte, not just say "different".
 */
class ByteStreamTest {

    @Test
    void identicalStreamsAreEqualAndDifferentOnesAreLocated() {
        final ByteStream reference = ByteStream.of(new byte[] {1, 2, 3}, new byte[] {4, 5});
        final ByteStream same = ByteStream.of(new byte[] {1, 2, 3}, new byte[] {4, 5});
        final ByteStream wrongByte = ByteStream.of(new byte[] {1, 2, 3}, new byte[] {4, 9});

        assertEquals(reference, same);
        assertEquals(reference.hashCode(), same.hashCode());
        assertNotEquals(reference, wrongByte);

        final ByteDiff diff = ByteDiff.first(reference, wrongByte).orElseThrow();
        assertEquals(1, diff.packetIndex(), "the second packet is the one that differs");
        assertEquals(1, diff.offset(), "byte 1 of that packet");
        assertEquals(5, diff.expected());
        assertEquals(9, diff.actual());
        assertTrue(diff.describe().contains("expected 0x5 (5), got 0x9 (9)"), diff.describe());
    }

    @Test
    void anExtraPacketIsReportedAsALengthMismatch() {
        final ByteStream reference = ByteStream.of(new byte[] {1, 2});
        final ByteStream extra = ByteStream.of(new byte[] {1, 2}, new byte[] {7});

        final ByteDiff diff = ByteDiff.first(reference, extra).orElseThrow();
        assertEquals(1, diff.packetIndex(), "the packet the candidate added");
        assertEquals(-1, diff.offset());
        assertEquals(-1, diff.expected(), "the reference has no packet here");
        assertEquals(7, diff.actual());
        assertTrue(diff.lengthMismatch());
    }

    @Test
    void aTruncatedPacketIsReportedAtTheFirstMissingByte() {
        final ByteStream reference = ByteStream.of(new byte[] {1, 2, 3, 64});
        final ByteStream truncated = ByteStream.of(new byte[] {1, 2, 3});

        final ByteDiff diff = ByteDiff.first(reference, truncated).orElseThrow();
        assertEquals(0, diff.packetIndex());
        assertEquals(3, diff.offset());
        assertEquals(64, diff.expected());
        assertEquals(-1, diff.actual());
        assertTrue(diff.lengthMismatch());
    }

    @Test
    void aStreamCopiesItsPacketsSoTheCallerCannotEditItAfterwards() {
        final byte[] payload = {1, 2, 3};
        final ByteStream stream = ByteStream.of(List.of(payload));
        payload[0] = 99;
        assertEquals(1, stream.packet(0)[0], "the stream must not alias the caller's buffer");

        final byte[] read = stream.packet(0);
        read[1] = 42;
        assertEquals(2, stream.packet(0)[1], "and must not hand out its own buffer either");
        assertEquals(3L, stream.totalBytes());
    }

    @Test
    void emptyStreamsAreEqualButOneEmptyPacketIsNot() {
        assertEquals(ByteStream.empty(), ByteStream.of(List.of()));
        // "nothing to send" and "one packet with no payload" are different answers
        assertNotEquals(ByteStream.empty(), ByteStream.of(new byte[] {}));
        assertNotEquals(ByteStream.empty(), ByteStream.of(new byte[] {0}));
        assertEquals(Optional.empty(), ByteDiff.first(ByteStream.empty(), ByteStream.empty()));
        assertFalse(ByteDiff.first(ByteStream.empty(), ByteStream.of(new byte[] {1})).isEmpty());
    }
}
