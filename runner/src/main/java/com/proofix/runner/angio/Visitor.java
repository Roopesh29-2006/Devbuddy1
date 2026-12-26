package com.proofix.runner.angio;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * A person who is logged in while the load runs. Without one (null) the generators send and read exactly what they always
 * did. With one, each answer is also judged, after it was timed, and the first that asks for the login ends the run with a
 * {@link LoginLostException}: such an answer is never a result.
 */
public interface Visitor {

    /** Adds the login to a request. */
    void apply(HttpRequest.Builder request, URI to);

    /** Whether this answer asks for the login. {@code body}: its first {@value #MOST_BYTES} bytes. */
    boolean asked(int status, HttpHeaders headers, byte[] body);

    int MOST_BYTES = 2 * 1024 * 1024;

    record Answer(int status, HttpHeaders headers, byte[] body) {}

    /** Sends the request and reads the whole answer. */
    static Answer send(HttpClient client, HttpRequest request) throws IOException, InterruptedException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        HttpResponse<Void> r = client.send(request, HttpResponse.BodyHandlers.ofByteArrayConsumer(part -> part.ifPresent(b -> {
            int room = Math.min(b.length, MOST_BYTES - body.size());
            if (room > 0) body.write(b, 0, room);
        })));
        return new Answer(r.statusCode(), r.headers(), body.toByteArray());
    }
}
