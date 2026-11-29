/**
 * Differential harness for the "compute it elsewhere, apply it here" pipelines.
 *
 * <p>Every async offload in Tuff has the same contract: a synchronous path exists, the asynchronous
 * path claims to produce the same thing, and a wrong answer is a desync or a traffic bug rather than
 * an exception. This package is the gate for that claim. A feature describes its inputs as data, runs
 * the synchronous reference and the asynchronous candidate over the same inputs, and compares the
 * results - by bytes when the output is a packet stream.
 *
 * <p>The pieces, and what each is for:
 * <ul>
 *     <li>{@link kz.bejiihiu.tuff.parity.Seeded} - a seeded generator, so a run is reproducible from
 *     one number and a case can be replayed alone;</li>
 *     <li>{@link kz.bejiihiu.tuff.parity.Lanes} - the two sides of a run: the region side executes
 *     the reference on the calling thread, the worker side executes the candidate on a pool thread;</li>
 *     <li>{@link kz.bejiihiu.tuff.parity.DifferentialRun} - the runner: same inputs, both sides,
 *     compare, collect the mismatches;</li>
 *     <li>{@link kz.bejiihiu.tuff.parity.ByteStream} and {@link kz.bejiihiu.tuff.parity.ByteDiff} -
 *     packet-level comparison, down to the first differing byte of the first differing packet;</li>
 *     <li>{@link kz.bejiihiu.tuff.parity.Repro} - the dump that makes the first mismatch replayable
 *     without re-running ten thousand cases.</li>
 * </ul>
 *
 * <p>Nothing in here is production code and nothing in here may be reached from a running server.
 */
@NullMarked
package kz.bejiihiu.tuff.parity;

import org.jspecify.annotations.NullMarked;
