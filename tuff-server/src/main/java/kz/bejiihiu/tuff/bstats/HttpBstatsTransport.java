package kz.bejiihiu.tuff.bstats;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.HttpsURLConnection;
import org.jspecify.annotations.NullMarked;

/**
 * The real request: one gzipped POST to bStats over HTTPS.
 *
 * <p>Every wait is bounded by the caller's timeout, the response body is read to a fixed cap and
 * the connection is dropped afterwards. A non-2xx answer surfaces as an {@link IOException}, which
 * the reporter turns into a single log line.
 */
@NullMarked
final class HttpBstatsTransport implements BstatsTransport {

    private static final int MAX_RESPONSE_BYTES = 4096;
    private static final String USER_AGENT = "Tuff bStats (https://github.com/bejiihiu/tuff)";

    @Override
    public void post(final URI endpoint, final String json, final Duration timeout) throws IOException {
        final byte[] body = compress(json);
        final int millis = Math.toIntExact(timeout.toMillis());
        final URL url = endpoint.toURL();
        final HttpsURLConnection connection = (HttpsURLConnection) url.openConnection();
        try {
            connection.setConnectTimeout(millis);
            connection.setReadTimeout(millis);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Accept", "application/json");
            connection.setRequestProperty("Connection", "close");
            connection.setRequestProperty("Content-Encoding", "gzip");
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Content-Length", Integer.toString(body.length));
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setDoOutput(true);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            try (InputStream in = connection.getInputStream()) {
                // we do not care about the answer, but reading it closes the exchange cleanly
                in.readNBytes(MAX_RESPONSE_BYTES);
            }
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] compress(final String json) throws IOException {
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(buffer)) {
            gzip.write(json.getBytes(StandardCharsets.UTF_8));
        }
        return buffer.toByteArray();
    }
}
