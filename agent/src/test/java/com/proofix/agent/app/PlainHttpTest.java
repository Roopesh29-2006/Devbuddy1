package com.proofix.agent.app;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Java's web client asks for HTTP/2 with an "Upgrade" header unless told otherwise. Apps with live updates (socket.io, ws)
 * take every such request for theirs and never answer it, so DevBuddy talks plain HTTP/1.1 to the person's app.
 */
class PlainHttpTest {

    @Test
    void anAppThatTakesUpgradesForItsOwnStillAnswers() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try (Socket s = server.accept()) {
                        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                        boolean upgrade = false;
                        for (String l = in.readLine(); l != null && !l.isEmpty(); l = in.readLine()) upgrade |= l.toLowerCase().startsWith("upgrade:");
                        if (!upgrade) s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                    } catch (java.io.IOException e) {
                        return;
                    }
                }
            });
            assertTrue(ReadyCheck.answers("http://127.0.0.1:" + server.getLocalPort() + "/"));
        }
    }

    @Test
    void everyClientSaysSo() throws Exception {
        List<String> wrong;
        try (Stream<Path> agent = Files.walk(Path.of("src", "main", "java")); Stream<Path> runner = Files.walk(Path.of("..", "runner", "src", "main", "java"))) {
            wrong = Stream.concat(agent, runner).filter(p -> p.toString().endsWith(".java") && !p.endsWith("RemoteHostCheck.java")) // https only
                    .filter(p -> {
                        try {
                            String s = Files.readString(p);
                            return s.split("HttpClient\\.newBuilder\\(\\)", -1).length != s.split("HttpClient\\.newBuilder\\(\\)\\.version\\(HttpClient\\.Version\\.HTTP_1_1\\)", -1).length
                                    || s.contains("newHttpClient()");
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }).map(Path::toString).toList();
        }
        assertEquals(List.of(), wrong);
    }
}
