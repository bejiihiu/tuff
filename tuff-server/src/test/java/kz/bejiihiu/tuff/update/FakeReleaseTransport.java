package kz.bejiihiu.tuff.update;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicInteger;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The fake HTTP layer: canned answers and failures, plus a counter so a test can prove the network
 * was never touched.
 */
@NullMarked
final class FakeReleaseTransport implements ReleaseTransport {

    private final Deque<Object> answers = new ArrayDeque<>();
    private final AtomicInteger requests = new AtomicInteger();

    private volatile @Nullable URI lastUri;
    private volatile @Nullable Duration lastTimeout;

    static FakeReleaseTransport answering(final int status, final String body) {
        final FakeReleaseTransport transport = new FakeReleaseTransport();
        return transport.then(status, body);
    }

    static FakeReleaseTransport failing(final IOException failure) {
        final FakeReleaseTransport transport = new FakeReleaseTransport();
        return transport.thenFail(failure);
    }

    FakeReleaseTransport then(final int status, final String body) {
        this.answers.add(new Response(status, body));
        return this;
    }

    FakeReleaseTransport thenFail(final IOException failure) {
        this.answers.add(failure);
        return this;
    }

    int requests() {
        return this.requests.get();
    }

    @Nullable URI lastUri() {
        return this.lastUri;
    }

    @Nullable Duration lastTimeout() {
        return this.lastTimeout;
    }

    @Override
    public Response get(final URI uri, final Duration timeout) throws IOException {
        this.requests.incrementAndGet();
        this.lastUri = uri;
        this.lastTimeout = timeout;
        final Object next = this.answers.poll();
        if (next == null) {
            throw new IllegalStateException("the update check made an unscripted request to " + uri);
        }
        if (next instanceof final IOException failure) {
            throw failure;
        }
        return (Response) next;
    }
}
