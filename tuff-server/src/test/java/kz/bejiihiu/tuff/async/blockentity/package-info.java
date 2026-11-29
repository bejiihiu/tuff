/**
 * Gates of the hopper park and of the region ownership rule.
 *
 * <p>Two kinds of test live here: the parity gate, which runs a whole farm twice - once on the vanilla
 * tick body and once behind the park - and compares the inventories, the cooldowns and the change
 * notifications after every tick, and the guard gate, which pins down every situation where the park
 * has to say no, plus every way a parked hopper has to wake up.
 */
@NullMarked
package kz.bejiihiu.tuff.async.blockentity;

import org.jspecify.annotations.NullMarked;
