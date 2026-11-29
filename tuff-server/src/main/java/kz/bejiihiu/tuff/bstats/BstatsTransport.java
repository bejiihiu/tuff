package kz.bejiihiu.tuff.bstats;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import org.jspecify.annotations.NullMarked;

/**
 * One submission behind an interface, so the reporter can be exercised with scripted answers and
 * the tests never touch the network.
 */
@NullMarked
interface BstatsTransport {

    /**
     * Sends one body.
     *
     * @param endpoint the bStats data endpoint
     * @param json     the json body
     * @param timeout  the upper bound for the whole exchange
     * @throws IOException when the request could not be completed at all
     */
    void post(URI endpoint, String json, Duration timeout) throws IOException;
}
