package at.ac.tuwien.ifs.dbrepo.config;

import at.ac.tuwien.ifs.dbrepo.auth.BasicRequestInterceptor;
import at.ac.tuwien.ifs.dbrepo.core.replication.ReplicationPeers;
import at.ac.tuwien.ifs.dbrepo.service.CredentialService;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.client.support.BasicAuthenticationInterceptor;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.DefaultUriBuilderFactory;

import java.net.http.HttpClient;
import java.time.Duration;

@Slf4j
@Getter
@Configuration
public class GatewayConfig {

    @Value("${dbrepo.endpoints.brokerService}")
    private String brokerEndpoint;

    @Value("${dbrepo.endpoints.dataService}")
    private String dataEndpoint;

    @Value("${dbrepo.endpoints.replicationService}")
    private String replicationEndpoint;

    @Value("${dbrepo.endpoints.analyseService}")
    private String analyseEndpoint;

    @Value("${dbrepo.endpoints.searchService}")
    private String searchEndpoint;

    @Value("${dbrepo.endpoints.dashboardService}")
    private String dashboardEndpoint;

    @Value("${dbrepo.endpoints.rorService}")
    private String rorEndpoint;

    @Value("${dbrepo.endpoints.crossRefService}")
    private String crossRefEndpoint;

    @Value("${dbrepo.endpoints.doiService}")
    private String doiEndpoint;

    @Value("${spring.rabbitmq.username}")
    private String brokerUsername;

    @Value("${spring.rabbitmq.password}")
    private String brokerPassword;

    @Value("${dbrepo.system.username}")
    private String systemUsername;

    @Value("${dbrepo.system.password}")
    private String systemPassword;

    @Value("${dbrepo.replication.username}")
    private String replicationUsername;

    @Value("${dbrepo.replication.password}")
    private String replicationPassword;

    private final CredentialService credentialService;

    @Autowired
    public GatewayConfig(CredentialService credentialService) {
        this.credentialService = credentialService;
    }

    @PostConstruct
    void validateServiceUsers() {
        if (systemUsername.equals(replicationUsername)) {
            throw new IllegalStateException("Replication username must differ from system username");
        }
    }

    @Bean("brokerRestTemplate")
    public RestTemplate brokerRestTemplate() {
        final SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(5_000);
        final RestTemplate restTemplate = new RestTemplate(factory);
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(brokerEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicAuthenticationInterceptor(brokerUsername, brokerPassword));
        return restTemplate;
    }

    @Bean
    public ReplicationPeers replicationPeers(@Value("${dbrepo.replication.allowedSites:}") String allowedSites) {
        return new ReplicationPeers(allowedSites);
    }

    @Bean("dataServiceRestTemplate")
    public RestTemplate dataServiceRestTemplate() {
        final RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(dataEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicRequestInterceptor(this));
        return restTemplate;
    }

    @Bean("replicationRestTemplate")
    public RestTemplate replicationRestTemplate() {
        final RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(replicationEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicRequestInterceptor(this));
        return restTemplate;
    }

    @Bean("purgePeerRestTemplate")
    public RestTemplate purgePeerRestTemplate(ReplicationPeers peers) {
        final HttpClient transport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        final var factory = new JdkClientHttpRequestFactory(transport);
        factory.setReadTimeout(Duration.ofSeconds(15));
        final var client = new RestTemplate(factory);
        client.getInterceptors().add((request, body, execution) -> {
            peers.requireAllowedRequest(request.getURI());
            request.getHeaders().setBasicAuth(replicationUsername, replicationPassword);
            final var response = execution.execute(request, body);
            if (response.getStatusCode().is3xxRedirection()) {
                response.close();
                throw new java.io.IOException("Purge peer returned a redirect");
            }
            return response;
        });
        return client;
    }

    @Bean("purgeDataRestTemplate")
    public RestTemplate purgeDataRestTemplate() {
        return purgeRestTemplate(dataEndpoint);
    }

    @Bean("purgeReplicationRestTemplate")
    public RestTemplate purgeReplicationRestTemplate() {
        return purgeRestTemplate(replicationEndpoint);
    }

    private RestTemplate purgeRestTemplate(String serviceUrl) {
        final var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5_000);
        factory.setReadTimeout(60_000);
        final var client = new RestTemplate(factory);
        client.setUriTemplateHandler(new DefaultUriBuilderFactory(serviceUrl));
        client.getInterceptors().add(new BasicRequestInterceptor(this));
        return client;
    }

    @Bean("analyseServiceRestTemplate")
    public RestTemplate analyseServiceRestTemplate() {
        final RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(analyseEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicRequestInterceptor(this));
        return restTemplate;
    }

    @Bean("searchServiceRestTemplate")
    public RestTemplate searchServiceRestTemplate() {
        final RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(searchEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicRequestInterceptor(this));
        return restTemplate;
    }

    @Bean("dashboardServiceRestTemplate")
    public RestTemplate dashboardServiceRestTemplate() {
        final org.springframework.http.client.SimpleClientHttpRequestFactory factory =
                new org.springframework.http.client.SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(30000);
        final RestTemplate restTemplate = new RestTemplate(factory);
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(dashboardEndpoint));
        restTemplate.getInterceptors()
                .add(new BasicRequestInterceptor(this));
        return restTemplate;
    }

    @Bean("doiServiceRestTemplate")
    public RestTemplate doiServiceRestTemplate() {
        final RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(doiEndpoint));
        return restTemplate;
    }

    @Bean("crossRefServiceRestTemplate")
    public RestTemplate crossRefServiceRestTemplate() {
        final RestTemplate restTemplate = new RestTemplate();
        restTemplate.setUriTemplateHandler(new DefaultUriBuilderFactory(crossRefEndpoint));
        return restTemplate;
    }

}
