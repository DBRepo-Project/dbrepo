package at.ac.tuwien.ifs.dbrepo.config;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class ExternalReplicationClientUnitTest {

    private RestTemplate client(String sites) {
        return client(sites, "");
    }

    private RestTemplate client(String sites, String credentials) {
        final GatewayConfig config = new GatewayConfig();
        ReflectionTestUtils.setField(config, "replicationUsername", "replication");
        ReflectionTestUtils.setField(config, "replicationPassword", "secret");
        return config.externalReplicationRestTemplate(sites, credentials);
    }

    @Test
    void peerCredentialsFollowTheOriginAcrossBootstrapSyncAndRetry() throws Exception {
        final String sites = "https://a.example,https://b.example,https://default.example";
        final var client = client(sites, """
                {"https://A.example:443/":{"username":"alice","password":"one"},
                 "https://b.example":{"username":"bob","password":"two"}}
                """);
        final var server = org.springframework.test.web.client.MockRestServiceServer.bindTo(client).build();
        for (String operation : java.util.List.of("database", "history")) {
            server.expect(requestTo("https://a.example/" + operation)).andExpect(header(HttpHeaders.AUTHORIZATION,
                    "Basic " + HttpHeaders.encodeBasicAuth("alice", "one", null))).andRespond(withSuccess());
            server.expect(requestTo("https://b.example/" + operation)).andExpect(header(HttpHeaders.AUTHORIZATION,
                    "Basic " + HttpHeaders.encodeBasicAuth("bob", "two", null))).andRespond(withSuccess());
        }
        for (int i = 0; i < 2; i++) {
            server.expect(requestTo("https://b.example/retry")).andExpect(header(HttpHeaders.AUTHORIZATION,
                    "Basic " + HttpHeaders.encodeBasicAuth("bob", "two", null)))
                    .andRespond(withStatus(org.springframework.http.HttpStatus.UNAUTHORIZED));
        }
        server.expect(requestTo("https://default.example/api")).andExpect(header(HttpHeaders.AUTHORIZATION,
                "Basic " + HttpHeaders.encodeBasicAuth("replication", "secret", null))).andRespond(withSuccess());
        for (String operation : java.util.List.of("database", "history")) {
            client.postForEntity("https://a.example/" + operation, null, Void.class);
            client.postForEntity("https://b.example/" + operation, null, Void.class);
        }
        for (int i = 0; i < 2; i++) {
            assertThrows(org.springframework.web.client.HttpClientErrorException.Unauthorized.class,
                    () -> client.getForEntity("https://b.example/retry", Void.class));
        }
        client.getForEntity("https://default.example/api", Void.class);
        server.verify();
    }

    @Test
    void malformedOrUnlistedCredentialsFailWithoutExposingTheSecret() {
        for (String json : java.util.List.of("{secret", """
                {"https://b.example":{"username":"bob","password":"secret"}}
                """, """
                {"https://a.example":{"password":"secret"}}
                """)) {
            var failure = assertThrows(IllegalArgumentException.class, () -> client("https://a.example", json));
            assertFalse(failure.getMessage().contains("secret"));
            assertNull(failure.getCause());
        }
    }

    @Test
    void timestampPatchIsSentWithTheOriginalBodyAndPeerCredentials() throws Exception {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final AtomicReference<String> received = new AtomicReference<>();
        server.createContext("/timestamps", exchange -> {
            received.set(exchange.getRequestMethod() + ":" + exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION)
                    + ":" + new String(exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            final String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            client(origin).exchange(origin + "/timestamps", HttpMethod.PATCH, new HttpEntity<>("[]"), Void.class);
            assertEquals("PATCH:Basic cmVwbGljYXRpb246c2VjcmV0:[]", received.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void untrustedDestinationReceivesNoRequest() throws Exception {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final AtomicInteger requests = new AtomicInteger();
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            assertThrows(IllegalArgumentException.class, () -> client("https://trusted.example")
                    .getForEntity("http://127.0.0.1:" + server.getAddress().getPort() + "/api", String.class));
            assertEquals(0, requests.get());
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {301, 302, 303, 307, 308})
    void trustedDestinationReceivesCredentialsButRedirectsAreNeverFollowed(int status) throws Exception {
        final HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        final AtomicReference<String> authorization = new AtomicReference<>();
        final AtomicInteger redirectedRequests = new AtomicInteger();
        server.createContext("/api", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst(HttpHeaders.AUTHORIZATION));
            exchange.getResponseHeaders().set(HttpHeaders.LOCATION, "/capture");
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.createContext("/capture", exchange -> {
            redirectedRequests.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            final String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            assertThrows(RestClientException.class, () -> client(origin).getForEntity(origin + "/api", String.class));
            assertEquals("Basic cmVwbGljYXRpb246c2VjcmV0", authorization.get());
            assertEquals(0, redirectedRequests.get());
        } finally {
            server.stop(0);
        }
    }
}
