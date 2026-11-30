/**
 * Chunk generation rental: the bodies of parallel capable generation stages run on threads rented
 * from the Tuff compute pool.
 *
 * <p>Moonrise keeps the stage machine. It still decides which stage runs next, in which order, with
 * which ticket priority, and it still owns the area lock, the IO and everything that depends on
 * neighbouring chunks. The rental only changes where the {@code Runnable} of one parallel capable
 * stage executes.
 *
 * <p>Correctness rules this package exists to keep:
 * <ul>
 *     <li>a body never runs inline, because {@code queue()} can be called on a region tick thread;</li>
 *     <li>a cancel that returns {@code true} means the body will never start, and the body starting
 *     means every later cancel returns {@code false} - never both;</li>
 *     <li>area dependent stages (the four argument create path) are never rented;</li>
 *     <li>a rented task the engine drops is handed back to Moonrise's own queue, so the stage chain
 *     cannot be abandoned by a compute shutdown;</li>
 *     <li>the rental is closed and drained before the compute engine stops.</li>
 * </ul>
 *
 * <p>Entry point: {@link kz.bejiihiu.tuff.async.gen.TuffChunkGen}.
 */
@NullMarked
package kz.bejiihiu.tuff.async.gen;

import org.jspecify.annotations.NullMarked;
