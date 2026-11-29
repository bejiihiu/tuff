/**
 * Adaptive concurrency control.
 *
 * <p>The controller watches how tasks behave and moves the pool wide concurrency limit up or down.
 * It exists because a fixed worker count is a guess: on a busy server the same pool can be
 * underutilised at one moment and thrashing the memory subsystem the next. The controller only ever
 * produces a number; applying it to the worker pool is the engine's job.
 *
 * <p>Invariants every implementation must keep:
 * <ul>
 *     <li>the limit never leaves {@code [minLimit, maxLimit]};</li>
 *     <li>it never reaches zero, so the pool always makes progress;</li>
 *     <li>it changes at most once per sample window and only after enough samples arrived;</li>
 *     <li>it steers unconditionally: there is no off mode, and an explicit
 *     {@code workers.threads} is the only thing that pins the limit.</li>
 * </ul>
 */
@NullMarked
package kz.bejiihiu.tuff.compute.internal.adaptive;

import org.jspecify.annotations.NullMarked;
