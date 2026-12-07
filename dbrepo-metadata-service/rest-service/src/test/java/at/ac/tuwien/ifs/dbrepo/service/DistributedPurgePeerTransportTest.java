package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.config.GatewayConfig;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestClientException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class DistributedPurgePeerTransportTest {
    @Test
    void sendsOnlyReplicationCredentialsToConfiguredOriginAndNeverFollowsRedirects() throws Exception {
        var peer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var other = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String site = "http://127.0.0.1:" + peer.getAddress().getPort();
        String otherSite = "http://127.0.0.1:" + other.getAddress().getPort();
        var authorization = new AtomicReference<String>();
        var requests = new AtomicInteger();
        other.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        peer.createContext("/", exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getResponseHeaders().set("Location", otherSite);
            exchange.sendResponseHeaders(307, -1);
            exchange.close();
        });
        peer.start();
        other.start();
        try {
            var gateway = new GatewayConfig(null);
            ReflectionTestUtils.setField(gateway, "replicationUsername", "replicator");
            ReflectionTestUtils.setField(gateway, "replicationPassword", "peer-test-secret");
            var client = gateway.purgePeerRestTemplate(new ReplicationPeers(site));
            assertThrows(RestClientException.class, () -> client.getForEntity(site + "/proof", String.class));
            assertEquals("Basic " + Base64.getEncoder().encodeToString("replicator:peer-test-secret".getBytes(StandardCharsets.UTF_8)),
                    authorization.get());
            assertThrows(IllegalArgumentException.class, () -> client.getForEntity(otherSite, String.class));
            assertEquals(0, requests.get());
        } finally {
            peer.stop(0);
            other.stop(0);
        }
    }
}
