package at.ac.tuwien.ifs.dbrepo.config;

import at.ac.tuwien.ifs.dbrepo.auth.BasicRequestInterceptor;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.service.transport.ReplicationPeerTransport;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.DefaultResponseErrorHandler;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Getter
@Configuration
public class GatewayConfig {

    @Autowired
    private ReplicationPeerTransport peerTransport;

    @Value("${dbrepo.endpoints.dataService}")
    private String dataServiceEndpoint;

    @Value("${dbrepo.endpoints.metadataService}")
    private String metadataServiceEndpoint;

    @Value("${dbrepo.system.username}")
    private String systemUsername;

    @Value("${dbrepo.system.password}")
    private String systemPassword;

    @Value("${dbrepo.replication.username}")
    private String replicationUsername;

    @Value("${dbrepo.replication.password}")
    private String replicationPassword;

    @PostConstruct
    void validateServiceUsers() {
        if (systemUsername.equals(replicationUsername)) {
            throw new IllegalStateException("Replication username must differ from system username");
        }
    }

    @Bean("metadataServiceRestTemplate")
    public RestTemplate metadataServiceRestTemplate() {
        final RestTemplate restTemplate = timeoutRestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(metadataServiceEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicRequestInterceptor(systemUsername, systemPassword));
        return restTemplate;
    }

    @Bean("dataServiceRestTemplate")
    public RestTemplate dataServiceRestTemplate() {
        final RestTemplate restTemplate = timeoutRestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(dataServiceEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicRequestInterceptor(systemUsername, systemPassword));
        return restTemplate;
    }

    @Bean("externalReplicationRestTemplate")
    public RestTemplate externalReplicationRestTemplate(
            @Value("${dbrepo.replication.allowedSites:}") String allowedSites,
            @Value("${REPLICATION_PEER_CREDENTIALS:}") String credentials) {
        final ReplicationPeers peers = new ReplicationPeers(allowedSites);
        final RestTemplate restTemplate = timeoutRestTemplate();
        restTemplate.setErrorHandler(new DefaultResponseErrorHandler() {
            @Override
            protected boolean hasError(HttpStatusCode status) {
                return status.is3xxRedirection() || super.hasError(status);
            }
        });
        final var defaults = new BasicRequestInterceptor(replicationUsername, replicationPassword);
        final var overrides = peerCredentials(peers, credentials);
        restTemplate.getInterceptors().add((request, body, execution) -> {
            final String target = peers.requireAllowedRequest(request.getURI());
            return overrides.getOrDefault(target, defaults).intercept(request, body, execution);
        });
        if (peerTransport != null) restTemplate.getInterceptors().add(peerTransport);
        return restTemplate;
    }

    private Map<String, BasicRequestInterceptor> peerCredentials(ReplicationPeers peers, String json) {
        if (json.isBlank()) return Map.of();
        final Map<String, BasicRequestInterceptor> result = new HashMap<>();
        try {
            final var config = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                    .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
            if (!config.isObject()) throw new IllegalArgumentException();
            config.fields().forEachRemaining(entry -> {
                final String site = peers.requireAllowedSite(entry.getKey());
                final String username = entry.getValue().path("username").textValue();
                final String password = entry.getValue().path("password").textValue();
                if (username == null || username.isBlank() || username.contains(":") || username.equals(systemUsername)
                        || password == null || password.isBlank() || result.containsKey(site)) {
                    throw new IllegalArgumentException();
                }
                result.put(site, new BasicRequestInterceptor(username, password));
            });
        } catch (com.fasterxml.jackson.core.JsonProcessingException | IllegalArgumentException e) {
            // Parser errors may contain the original secret.
            throw new IllegalArgumentException("Invalid REPLICATION_PEER_CREDENTIALS. Check allowed origins and credentials.");
        }
        return result;
    }

    private RestTemplate timeoutRestTemplate() {
        final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        final JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(30));
        return new RestTemplate(factory);
    }

}
