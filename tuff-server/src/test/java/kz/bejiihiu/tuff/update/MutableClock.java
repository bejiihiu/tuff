package kz.bejiihiu.tuff.update;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.jspecify.annotations.NullMarked;

/**
 * A clock the test moves by hand, so the cache window is tested without sleeping.
 */
@NullMarked
final class MutableClock extends Clock {

    private Instant now;

    MutableClock(final Instant now) {
        this.now = now;
    }

    void advance(final Duration duration) {
        this.now = this.now.plus(duration);
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(final ZoneId zone) {
        return this;
    }

    @Override
    public Instant instant() {
        return this.now;
    }
}
