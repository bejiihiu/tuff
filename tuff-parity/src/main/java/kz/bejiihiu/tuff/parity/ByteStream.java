package kz.bejiihiu.tuff.parity;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * The payload bytes of every packet one side produced, in send order.
 *
 * <p>This is the unit a packet comparison works on: not the packet objects, which carry mutable item
 * stacks and identity-based equality, but the bytes those objects turn into on the wire. Two streams
 * are equal when they hold the same number of packets and every packet is byte for byte identical,
 * which is exactly the claim an offloaded packet assembly has to prove.
 *
 * <p>Instances are immutable and safe to share. Each packet is copied in and copied out, so a caller
 * that reuses its buffer cannot corrupt a stream that was already recorded.
 */
public final class ByteStream {

    private final List<byte[]> packets;

    private ByteStream(final List<byte[]> packets) {
        this.packets = packets;
    }

    /**
     * Creates the stream of no packets at all.
     *
     * <p>That is the expected output of a diff that found nothing to send, and it is not the same as
     * a stream with one empty packet.
     *
     * @return the empty stream
     */
    public static ByteStream empty() {
        return new ByteStream(List.of());
    }

    /**
     * Creates a stream from already produced payloads, in send order.
     *
     * @param packets payloads of the packets, copied
     * @return the stream
     * @throws NullPointerException if the list or one of its elements is {@code null}
     */
    public static ByteStream of(final List<byte[]> packets) {
        Objects.requireNonNull(packets, "packets");
        final List<byte[]> copy = new ArrayList<>(packets.size());
        for (final byte[] packet : packets) {
            copy.add(Objects.requireNonNull(packet, "packet").clone());
        }
        return new ByteStream(List.copyOf(copy));
    }

    /**
     * Creates a stream from already produced payloads, in send order.
     *
     * @param packets payloads of the packets, copied
     * @return the stream
     * @throws NullPointerException if one of the elements is {@code null}
     */
    public static ByteStream of(final byte[]... packets) {
        return of(Arrays.asList(packets));
    }

    /**
     * Returns how many packets the stream holds.
     *
     * @return the packet count
     */
    public int count() {
        return this.packets.size();
    }

    /**
     * Returns the payload of one packet.
     *
     * @param index packet index, in send order
     * @return a copy of the payload
     * @throws IndexOutOfBoundsException if the index is outside the stream
     */
    public byte[] packet(final int index) {
        return this.packets.get(index).clone();
    }

    /**
     * Returns the payloads of all packets.
     *
     * @return copies of the payloads, in send order
     */
    public List<byte[]> packets() {
        final List<byte[]> copy = new ArrayList<>(this.packets.size());
        for (final byte[] packet : this.packets) {
            copy.add(packet.clone());
        }
        return Collections.unmodifiableList(copy);
    }

    /**
     * Returns the total number of payload bytes.
     *
     * @return the sum of the packet lengths
     */
    public long totalBytes() {
        long total = 0L;
        for (final byte[] packet : this.packets) {
            total += packet.length;
        }
        return total;
    }

    /**
     * Compares two streams packet by packet and byte by byte.
     *
     * @param other stream to compare against
     * @return {@code true} when both hold the same packets with the same bytes
     */
    @Override
    public boolean equals(final Object other) {
        if (this == other) {
            return true;
        }
        return other instanceof ByteStream stream && samePackets(this.packets, stream.packets);
    }

    private static boolean samePackets(final List<byte[]> first, final List<byte[]> second) {
        if (first.size() != second.size()) {
            return false;
        }
        for (int index = 0; index < first.size(); index++) {
            if (!Arrays.equals(first.get(index), second.get(index))) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int hash = 1;
        for (final byte[] packet : this.packets) {
            hash = 31 * hash + Arrays.hashCode(packet);
        }
        return hash;
    }

    @Override
    public String toString() {
        return "ByteStream[" + this.packets.size() + " packet(s), " + this.totalBytes() + " byte(s)]";
    }
}
