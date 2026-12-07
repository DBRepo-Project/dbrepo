package at.ac.tuwien.ifs.dbrepo.service;

import at.ac.tuwien.ifs.dbrepo.config.GatewayConfig;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.Database;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicaLocation;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.ReplicaTableLocation;
import at.ac.tuwien.ifs.dbrepo.core.entity.database.table.Table;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.endpoints.DistributedPurgePeerEndpoint;
import at.ac.tuwien.ifs.dbrepo.metadata.DatabaseRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TablePurgeJobRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.TableRepository;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.PurgeSite;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob;
import at.ac.tuwien.ifs.dbrepo.metadata.entity.TablePurgeJob.Status;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.Configuration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpHeaders;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.orm.jpa.SharedEntityManagerCreator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Collection;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withNoContent;

class DistributedPurgeTwoSiteTest {
    @TempDir Path temp;

    @Test
    void peerOutageAndLostFinalAcknowledgementRecoverAcrossRestarts() throws Exception {
        try (var primary = new Site(temp.resolve("primary")); var replica = new Site(temp.resolve("replica"))) {
            primary.configure(replica, primary);
            replica.configure(primary, primary);
            UUID op = primary.requests.request(primary.db, primary.table, "operator", "approved request").getOperationId();
            primary.expectLocalDeliveries(op);
            replica.expectLocalDeliveries(op);

            replica.offline = true;
            primary.tick(Status.FENCING);
            primary.tick(Status.PREPARED);
            primary.tick(Status.PREPARED);
            assertFalse(replica.jobs.existsById(replica.table));
            assertEquals(PurgeSite.Phase.WAITING, primary.snapshot().getSites().getLast().getPhase());

            replica.offline = false;
            primary.tick(Status.PREPARED);
            assertEquals(op, replica.snapshot().getOperationId());
            assertEquals("operator", replica.snapshot().getRequestedBy());
            assertEquals("approved request", replica.snapshot().getReason());
            replica.tick(Status.FENCING);
            replica.tick(Status.PREPARED);
            replica.tick(Status.PREPARED);
            verifyNoInteractions(primary.identifiers, replica.identifiers);

            replica.restart(primary, primary);
            assertEquals(Status.PREPARED, replica.snapshot().getStatus());
            assertEquals(op, replica.snapshot().getOperationId());
            primary.tick(Status.COMMITTING);
            replica.tick(Status.COMMITTING);
            primary.tick(Status.COMMITTING);
            assertNull(primary.snapshot().getCompletedAt());
            replica.tick(Status.COMPLETED);

            replica.loseNextResponse.set(true);
            primary.tick(Status.COMMITTING);
            assertFalse(replica.loseNextResponse.get());
            assertEquals(PurgeSite.Phase.PREPARED, primary.snapshot().getSites().getLast().getPhase());
            primary.restart(replica, primary);
            primary.tick(Status.COMPLETED);
            assertEquals(op, primary.snapshot().getOperationId());
            assertTrue(primary.snapshot().getSites().stream().allMatch(s -> s.getPhase() == PurgeSite.Phase.COMPLETED));
            for (var site : List.of(primary, replica)) {
                assertEquals(1, site.jobs.count());
                assertNotNull(site.snapshot().getCompletedAt());
                verify(site.identifiers).markDataUnavailable(eq(site.db), anyCollection(), any());
                site.deliveries.verify();
            }
        }
    }

    @TestConfiguration
    @EnableWebMvc
    static class Mvc {}

    /** Real peer HTTP routes, Jackson, JPA job repositories and workers.
     * The table catalog, dependency inventory, identifier update and intra-site service replies are fixtures. */
    private static class Site implements AutoCloseable {
        final UUID db = UUID.randomUUID(), table = UUID.randomUUID(), pid = UUID.randomUUID();
        final Path path;
        final IdentifierService identifiers = mock(IdentifierService.class);
        final RestTemplate local = new RestTemplate();
        final MockRestServiceServer deliveries = MockRestServiceServer.bindTo(local).build();
        final AtomicBoolean loseNextResponse = new AtomicBoolean();
        volatile boolean offline;
        GenericWebApplicationContext web;
        WebServer server;
        SessionFactory store;
        JpaTransactionManager transactions;
        TablePurgeJobRepository jobs;
        DistributedPurgePeers peers;
        TablePurgeWorker worker;
        TablePurgeService requests;

        Site(Path path) throws Exception {
            this.path = path;
            doAnswer(call -> {
                Collection<UUID> affected = call.getArgument(1);
                assertEquals(Set.of(pid), Set.copyOf(affected));
                return null;
            }).when(identifiers).markDataUnavailable(eq(db), anyCollection(), any());
            start(0);
        }

        String url() { return "http://127.0.0.1:" + server.getPort(); }

        void start(int port) throws Exception {
            store = new Configuration().addAnnotatedClass(TablePurgeJob.class)
                    .setProperty("hibernate.connection.url", "jdbc:h2:file:" + path)
                    .setProperty("hibernate.connection.username", "sa")
                    .setProperty("hibernate.hbm2ddl.auto", "update")
                    .setProperty("hibernate.connection.provider_class",
                            "org.hibernate.engine.jdbc.connections.internal.DriverManagerConnectionProviderImpl")
                    .buildSessionFactory();
            transactions = new JpaTransactionManager(store);
            var entityManager = SharedEntityManagerCreator.createSharedEntityManager(store);
            jobs = new JpaRepositoryFactory(entityManager).getRepository(TablePurgeJobRepository.class);
            web = new GenericWebApplicationContext();
            new AnnotatedBeanDefinitionReader(web).register(Mvc.class);
            web.registerBean(DistributedPurgePeerEndpoint.class, () -> new DistributedPurgePeerEndpoint(peers));
            var factory = new TomcatServletWebServerFactory(port);
            factory.setAddress(InetAddress.getByName("127.0.0.1"));
            server = factory.getWebServer(context -> {
                context.addFilter("delivery", new HttpFilter() {
                    @Override protected void doFilter(HttpServletRequest request, HttpServletResponse response,
                            FilterChain chain) throws IOException, ServletException {
                        String credentials = HttpHeaders.encodeBasicAuth("replicator", "test-secret", null);
                        if (!("Basic " + credentials).equals(request.getHeader(HttpHeaders.AUTHORIZATION))) {
                            response.sendError(401);
                        } else if (offline) {
                            response.sendError(503);
                        } else if (loseNextResponse.compareAndSet(true, false)) {
                            // Let the real endpoint finish, then withhold its receipt from the caller.
                            var discarded = new ContentCachingResponseWrapper(response);
                            chain.doFilter(request, discarded);
                            if (discarded.getStatus() != 200) throw new ServletException("Expected successful receipt");
                            response.reset();
                            response.sendError(502);
                        } else {
                            chain.doFilter(request, response);
                        }
                    }
                }).addMappingForUrlPatterns(EnumSet.of(DispatcherType.REQUEST), false, "/*");
                context.addServlet("peer", new DispatcherServlet(web)).addMapping("/");
            });
            server.start();
        }

        void configure(Site remote, Site primary) throws Exception {
            var database = new Database();
            database.setId(db);
            database.setCreationLocation(primary.url());
            database.getReplicaUrls().add(ReplicaLocation.builder().url(remote.url()).replicaDatabaseId(remote.db).build());
            var archived = new Table();
            archived.setId(table);
            archived.setTdbid(db);
            archived.setInternalName("observations");
            archived.setArchivedAt(Instant.EPOCH);
            archived.setCreationLocation(primary.url());
            archived.getReplicaUrls().add(ReplicaTableLocation.builder().url(remote.url()).replicaTableId(remote.table).build());
            var dbs = mock(DatabaseRepository.class);
            var tables = mock(TableRepository.class);
            when(dbs.findForUpdateById(db)).thenReturn(Optional.of(database));
            when(tables.lockForPurge(table)).thenReturn(Optional.of(archived));

            var allowlist = new ReplicationPeers(remote.url());
            var gateway = new GatewayConfig(null);
            ReflectionTestUtils.setField(gateway, "replicationUsername", "replicator");
            ReflectionTestUtils.setField(gateway, "replicationPassword", "test-secret");
            peers = transactional(new DistributedPurgePeers(jobs, dbs, tables, gateway.purgePeerRestTemplate(allowlist),
                    allowlist, url()));
            requests = transactional(new TablePurgeService(dbs, tables, new PurgeRoster(url(), allowlist), jobs));
            var preflight = mock(TablePurgePreflightService.class);
            var report = mock(TablePurgePreflightService.Report.class);
            when(report.physicalId()).thenReturn(42L);
            when(report.affectedIdentifierIds()).thenReturn(List.of(pid));
            when(preflight.inspectCoordinated(eq(db), eq(table), anyList())).thenReturn(report);
            var distributed = new DistributedPurgeWorker(preflight, peers, local, local, identifiers, url());
            worker = transactional(new TablePurgeWorker(jobs, preflight, local, identifiers, distributed));
        }

        private <T> T transactional(T service) {
            var proxy = new ProxyFactory(service);
            proxy.setProxyTargetClass(true);
            proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
            @SuppressWarnings("unchecked") T advised = (T) proxy.getProxy();
            return advised;
        }

        void expectLocalDeliveries(UUID operation) {
            for (var phase : List.of("prepare", "commit")) {
                for (var prefix : List.of("/api/replication/database/", "/api/v1/database/")) {
                    deliveries.expect(requestTo(prefix + db + "/table/" + table + "/purge-" + phase + "?operationId=" + operation))
                            .andExpect(method(HttpMethod.POST)).andRespond(withNoContent());
                }
            }
        }

        TablePurgeJob snapshot() { return jobs.findById(table).orElseThrow(); }

        void tick(Status expected) throws Exception {
            // Advance the scheduled retry's due time so the test need not wait for wall-clock backoff.
            new TransactionTemplate(transactions).executeWithoutResult(tx ->
                    ReflectionTestUtils.setField(jobs.lockByTableId(table).orElseThrow(), "nextAttemptAt", Instant.EPOCH));
            worker.advance(table);
            var saved = snapshot();
            assertEquals(expected, saved.getStatus(), () -> "Job " + table + ": " + saved.getLastError());
        }

        void restart(Site remote, Site primary) throws Exception {
            int port = server.getPort();
            close();
            start(port);
            configure(remote, primary);
        }

        @Override public void close() {
            server.stop();
            web.close();
            store.close();
        }
    }
}
