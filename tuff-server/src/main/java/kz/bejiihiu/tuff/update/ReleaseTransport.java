package kz.bejiihiu.tuff.update;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import org.jspecify.annotations.NullMarked;

/**
 * One HTTP GET behind an interface, so the update checker can be exercised with canned answers and
 * never touches the network in tests.
 */
@NullMarked
interface ReleaseTransport {

    /**
     * Performs the request.
     *
     * @param uri     the url to get
     * @param timeout the upper bound for the whole exchange
     * @return the status code and the body
     * @throws IOException when the request could not be completed at all
     */
    Response get(URI uri, Duration timeout) throws IOException;

    record Response(int status, String body) {
    }
}
