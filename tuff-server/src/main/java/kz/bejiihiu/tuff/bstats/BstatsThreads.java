package kz.bejiihiu.tuff.bstats;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Where the reporting timer gets its thread.
 *
 * <p>The production answer is the thread layer's {@code service} pool, so the timer is created by the
 * factory provider and the registry accounts it. Tests answer with a recording stand-in; nothing in
 * this package builds a thread of its own.
 */
@NullMarked
@FunctionalInterface
interface BstatsThreads {

    /**
     * Creates the timer thread.
     *
     * @param name    thread name
     * @param body    the loop to run
     * @param failure receiver of an uncaught failure
     * @return the thread, or {@code null} when no accounted thread can be created
     */
    @Nullable Thread create(String name, Runnable body, Thread.UncaughtExceptionHandler failure);
}
