package kz.bejiihiu.tuff.parity;

import java.util.Optional;

/**
 * The first place two streams stop agreeing.
 *
 * <p>A diff is located, not summarised: which packet, which byte of that packet, what was expected and
 * what came out, with a short hex window on both sides. When the streams differ in length one side has
 * no byte at that position, which is reported as {@code -1} rather than as a length-only message,
 * because "the candidate sent a packet here and the reference did not" is the classic extra-packet bug.
 *
 * @param packetIndex    index of the first packet that differs, in send order
 * @param offset         byte offset inside that packet, or {@code -1} when the packet was absent
 * @param expected       expected byte value, or {@code -1} when the reference ended here
 * @param actual         produced byte value, or {@code -1} when the candidate ended here
 * @param expectedWindow hex window of the reference packet around the offset
 * @param actualWindow   hex window of the candidate packet around the offset
 */
public record ByteDiff(
    int packetIndex,
    int offset,
    int expected,
    int actual,
    String expectedWindow,
    String actualWindow
) {

    /**
     * Number of bytes shown on each side of the differing offset.
     *
     * <p>Eight is enough to recognise a container id, a state id or an item id varint in a container
     * set slot packet, and short enough to stay on one line of a test report.
     */
    private static final int WINDOW = 8;

    /**
     * Finds the first difference between two streams.
     *
     * @param expected stream the synchronous reference produced
     * @param actual   stream the asynchronous candidate produced
     * @return the first difference, or empty when the streams are identical
     */
    public static Optional<ByteDiff> first(final ByteStream expected, final ByteStream actual) {
        final int shared = Math.min(expected.count(), actual.count());
        for (int index = 0; index < shared; index++) {
            final byte[] reference = expected.packet(index);
            final byte[] candidate = actual.packet(index);
            final int length = Math.min(reference.length, candidate.length);
            for (int offset = 0; offset < length; offset++) {
                if (reference[offset] != candidate[offset]) {
                    return Optional.of(at(index, offset, reference, candidate));
                }
            }
            if (reference.length != candidate.length) {
                // the same packet, truncated on one side: the first byte one side never wrote
                return Optional.of(new ByteDiff(
                    index,
                    length,
                    reference.length > length ? reference[length] & 0xFF : -1,
                    candidate.length > length ? candidate[length] & 0xFF : -1,
                    window(reference, length),
                    window(candidate, length)
                ));
            }
        }
        if (expected.count() == actual.count()) {
            return Optional.empty();
        }
        // one side sent a packet the other did not, which is the extra-packet case
        final boolean referenceHasMore = expected.count() > shared;
        final boolean candidateHasMore = actual.count() > shared;
        return Optional.of(new ByteDiff(
            shared,
            -1,
            referenceHasMore ? leadingByte(expected.packet(shared)) : -1,
            candidateHasMore ? leadingByte(actual.packet(shared)) : -1,
            referenceHasMore ? window(expected.packet(shared), 0) : "<no packet>",
            candidateHasMore ? window(actual.packet(shared), 0) : "<no packet>"
        ));
    }

    private static int leadingByte(final byte[] packet) {
        return packet.length == 0 ? -1 : packet[0] & 0xFF;
    }

    private static ByteDiff at(final int index, final int offset, final byte[] reference, final byte[] candidate) {
        return new ByteDiff(
            index,
            offset,
            reference[offset] & 0xFF,
            candidate[offset] & 0xFF,
            window(reference, offset),
            window(candidate, offset)
        );
    }

    /**
     * Reports whether the streams differ in length rather than in content.
     *
     * <p>An extra or missing packet is a different bug from a wrong byte in a packet both sides sent,
     * and the report says which one it saw.
     *
     * @return {@code true} when one side ended before the other
     */
    public boolean lengthMismatch() {
        return this.expected < 0 || this.actual < 0 || this.offset < 0;
    }

    /**
     * Renders the difference for a test report.
     *
     * @return one line naming the packet, the offset and both windows
     */
    public String describe() {
        if (this.offset < 0) {
            return "packet #" + this.packetIndex + ": reference " + this.expectedWindow
                + ", candidate " + this.actualWindow;
        }
        return "packet #" + this.packetIndex + " byte " + this.offset
            + ": expected " + describeByte(this.expected) + ", got " + describeByte(this.actual)
            + " | expected [" + this.expectedWindow + "] got [" + this.actualWindow + ']';
    }

    private static String describeByte(final int value) {
        if (value < 0) {
            return "<end of packet>";
        }
        return "0x" + Integer.toHexString(value) + " (" + value + ')';
    }

    private static String window(final byte[] packet, final int offset) {
        final int from = Math.max(0, offset - WINDOW);
        final int to = Math.min(packet.length, offset + WINDOW);
        final StringBuilder out = new StringBuilder((to - from) * 3);
        for (int index = from; index < to; index++) {
            if (index > from) {
                out.append(' ');
            }
            final int value = packet[index] & 0xFF;
            if (value < 0x10) {
                out.append('0');
            }
            out.append(Integer.toHexString(value));
        }
        return out.toString();
    }
}
