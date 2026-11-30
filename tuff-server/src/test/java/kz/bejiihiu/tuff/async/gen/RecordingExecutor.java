package kz.bejiihiu.tuff.async.gen;

import ca.spottedleaf.concurrentutil.executor.PrioritisedExecutor;
import ca.spottedleaf.concurrentutil.util.Priority;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Moonrise's executor as the adapter sees it: a queue that runs bodies on its own threads.
 *
 * <p>The adapter only needs {@code createTask}/{@code queue}/{@code cancel} and the two lifecycle
 * calls it wires itself, so this double keeps the recording honest - which body ran, on which
 * thread, and how many times - without pretending to reimplement leafpile's ordering.
 */
final class RecordingExecutor implements PrioritisedExecutor {

    private final ExecutorService pool;
    private final AtomicLong subOrder = new AtomicLong();
    private final AtomicLong taskIds = new AtomicLong();
    private final AtomicInteger active = new AtomicInteger();
    private final List<Long> startedTaskIds = new CopyOnWriteArrayList<>();
    private final List<String> startedThreads = new CopyOnWriteArrayList<>();
    private final AtomicBoolean halted = new AtomicBoolean();
    private final AtomicBoolean shutdown = new AtomicBoolean();

    /**
     * Creates a recording executor.
     *
     * @param threads number of threads used to run bodies
     * @param name    thread name prefix
     */
    RecordingExecutor(final int threads, final String name) {
        final AtomicInteger sequence = new AtomicInteger();
        this.pool = Executors.newFixedThreadPool(threads, runnable -> {
            final Thread thread = new Thread(runnable, name + '-' + sequence.getAndIncrement());
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Returns the bodies that started, by task id.
     *
     * @return started task ids in start order
     */
    List<Long> startedTaskIds() {
        return List.copyOf(this.startedTaskIds);
    }

    /**
     * Returns the names of the threads the bodies ran on.
     *
     * @return thread names in start order
     */
    List<String> startedThreads() {
        return List.copyOf(this.startedThreads);
    }

    /**
     * Marks this executor halted, exactly like Moonrise's queue does on a chunk system halt.
     */
    void halt() {
        this.halted.set(true);
    }

    /**
     * Reports whether a body is running or queued.
     *
     * @return {@code true} while the fallback owns work
     */
    boolean isActive() {
        return this.active.get() > 0;
    }

    /**
     * Stops the pool.
     */
    void stop() {
        this.shutdown.set(true);
        this.pool.shutdownNow();
    }

    @Override
    public long getTotalTasksScheduled() {
        return this.subOrder.get();
    }

    @Override
    public long getTotalTasksExecuted() {
        return this.startedTaskIds.size();
    }

    @Override
    public long generateNextSubOrder() {
        return this.subOrder.getAndIncrement();
    }

    @Override
    public boolean executeTask() {
        return false;
    }

    @Override
    public boolean shutdown() {
        return this.shutdown.compareAndSet(false, true);
    }

    @Override
    public boolean isShutdown() {
        return this.shutdown.get();
    }

    @Override
    public PrioritisedTask queueTask(final Runnable task) {
        return this.queueTask(task, Priority.NORMAL);
    }

    @Override
    public PrioritisedTask queueTask(final Runnable task, final Priority priority) {
        final PrioritisedTask created = this.createTask(task, priority);
        created.queue();
        return created;
    }

    @Override
    public PrioritisedTask queueTask(final Runnable task, final Priority priority, final long sub, final long stream) {
        final PrioritisedTask created = this.createTask(task, priority, sub, stream);
        created.queue();
        return created;
    }

    @Override
    public PrioritisedTask createTask(final Runnable task) {
        return this.createTask(task, Priority.NORMAL);
    }

    @Override
    public PrioritisedTask createTask(final Runnable task, final Priority priority) {
        return this.createTask(task, priority, this.generateNextSubOrder(), 0L);
    }

    @Override
    public PrioritisedTask createTask(final Runnable task, final Priority priority, final long sub, final long stream) {
        return new RecordedTask(this, task, priority, sub, stream);
    }

    /**
     * Runs one task body on a pool thread, recording who started it.
     *
     * @param task task that was queued
     * @throws IllegalStateException if the executor was halted or shut down
     */
    private void submit(final RecordedTask task) {
        if (this.halted.get() || this.shutdown.get()) {
            throw new IllegalStateException("the Moonrise executor was shut down");
        }
        try {
            this.pool.execute(() -> {
                this.active.incrementAndGet();
                try {
                    task.runBody();
                } finally {
                    this.active.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException rejected) {
            throw new IllegalStateException("the Moonrise executor refused the task", rejected);
        }
    }

    /**
     * Task as this double implements it: one body, one claim, leafpile's method surface.
     */
    private static final class RecordedTask implements PrioritisedTask {

        private final RecordingExecutor owner;
        private final Runnable body;
        private final long taskId;
        private final AtomicBoolean claimed = new AtomicBoolean();
        private final AtomicBoolean queued = new AtomicBoolean();
        private volatile Priority priority;
        private volatile long subOrder;
        private volatile long stream;

        RecordedTask(
            final RecordingExecutor owner,
            final Runnable body,
            final Priority priority,
            final long subOrder,
            final long stream
        ) {
            this.owner = owner;
            this.body = body;
            this.priority = priority;
            this.subOrder = subOrder;
            this.stream = stream;
            this.taskId = this.owner.taskIds.incrementAndGet();
        }

        void runBody() {
            if (!this.claimed.compareAndSet(false, true)) {
                return;
            }
            this.owner.startedTaskIds.add(this.taskId);
            this.owner.startedThreads.add(Thread.currentThread().getName());
            this.body.run();
        }

        @Override
        public PrioritisedExecutor getExecutor() {
            return this.owner;
        }

        @Override
        public boolean queue() {
            if (!this.queued.compareAndSet(false, true)) {
                return false;
            }
            this.owner.submit(this);
            return true;
        }

        @Override
        public boolean isQueued() {
            return this.queued.get() && !this.claimed.get();
        }

        @Override
        public boolean cancel() {
            return this.claimed.compareAndSet(false, true);
        }

        @Override
        public boolean execute() {
            if (!this.claimed.compareAndSet(false, true)) {
                return false;
            }
            this.body.run();
            return true;
        }

        @Override
        public Priority getPriority() {
            return this.claimed.get() ? Priority.COMPLETING : this.priority;
        }

        @Override
        public boolean setPriority(final Priority priority) {
            if (this.claimed.get() || this.priority == priority) {
                return false;
            }
            this.priority = priority;
            return true;
        }

        @Override
        public boolean raisePriority(final Priority priority) {
            if (this.claimed.get() || this.priority.isHigherOrEqualPriority(priority)) {
                return false;
            }
            this.priority = priority;
            return true;
        }

        @Override
        public boolean lowerPriority(final Priority priority) {
            if (this.claimed.get() || this.priority.isLowerOrEqualPriority(priority)) {
                return false;
            }
            this.priority = priority;
            return true;
        }

        @Override
        public long getSubOrder() {
            return this.claimed.get() ? 0L : this.subOrder;
        }

        @Override
        public boolean setSubOrder(final long subOrder) {
            if (this.claimed.get() || this.subOrder == subOrder) {
                return false;
            }
            this.subOrder = subOrder;
            return true;
        }

        @Override
        public boolean raiseSubOrder(final long subOrder) {
            if (this.claimed.get() || this.subOrder >= subOrder) {
                return false;
            }
            this.subOrder = subOrder;
            return true;
        }

        @Override
        public boolean lowerSubOrder(final long subOrder) {
            if (this.claimed.get() || this.subOrder <= subOrder) {
                return false;
            }
            this.subOrder = subOrder;
            return true;
        }

        @Override
        public long getStream() {
            return this.claimed.get() ? 0L : this.stream;
        }

        @Override
        public boolean setStream(final long stream) {
            if (this.claimed.get() || this.stream == stream) {
                return false;
            }
            this.stream = stream;
            return true;
        }

        @Override
        public boolean setPrioritySubOrderStream(final Priority priority, final long subOrder, final long stream) {
            if (this.claimed.get()) {
                return false;
            }
            this.priority = priority;
            this.subOrder = subOrder;
            this.stream = stream;
            return true;
        }

        @Override
        public PriorityState getPriorityState() {
            return this.claimed.get() ? null : new PriorityState(this.priority, this.subOrder, this.stream);
        }
    }
}
