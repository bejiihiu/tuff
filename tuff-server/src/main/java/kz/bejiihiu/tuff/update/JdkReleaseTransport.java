package kz.bejiihiu.tuff.update;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.jspecify.annotations.NullMarked;

/**
 * The real transport: {@link java.net.http.HttpClient}, no redirects, every wait bounded.
 */
@NullMarked
final class JdkReleaseTransport implements ReleaseTransport {

    private final HttpClient client;
    private final String userAgent;

    JdkReleaseTransport(final Duration connectTimeout, final String userAgent) {
        this.client = HttpClient.newBuilder()
            .connectTimeout(connectTimeout)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
        this.userAgent = userAgent;
    }

    @Override
    public Response get(final URI uri, final Duration timeout) throws IOException {
        final HttpRequest request = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("User-Agent", this.userAgent)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .GET()
            .build();
        try {
            final HttpResponse<String> response = this.client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(response.statusCode(), response.body());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted while asking GitHub for the latest Tuff release");
        } catch (final HttpTimeoutException ex) {
            throw new IOException("GitHub did not answer the Tuff update check in time", ex);
        }
    }
}
