package kz.bejiihiu.tuff.bstats;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * A transport that records bodies instead of sending them, and can fail on demand.
 */
@NullMarked
final class FakeBstatsTransport implements BstatsTransport {

    private final List<String> bodies = new ArrayList<>();
    private @Nullable IOException failure;

    static FakeBstatsTransport capturing() {
        return new FakeBstatsTransport();
    }

    static FakeBstatsTransport failing(final IOException failure) {
        final FakeBstatsTransport transport = new FakeBstatsTransport();
        transport.failure = failure;
        return transport;
    }

    @Override
    public void post(final URI endpoint, final String json, final Duration timeout) throws IOException {
        final IOException broken = this.failure;
        if (broken != null) {
            throw broken;
        }
        this.bodies.add(json);
    }

    int submissions() {
        return this.bodies.size();
    }

    String lastBody() {
        if (this.bodies.isEmpty()) {
            throw new IllegalStateException("nothing was submitted");
        }
        return this.bodies.getLast();
    }
}
