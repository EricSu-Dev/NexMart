package com.nex.nexmart.service.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nex.nexmart.controller.spring.ai.ProductPriceAnalysisController;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.boot.web.servlet.context.AnnotationConfigServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.filter.DelegatingFilterProxy;
import org.springframework.web.servlet.DispatcherServlet;
import jakarta.servlet.DispatcherType;

import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.nex.nexmart.service.ai.ProductPriceEvidenceTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real MVC + production security/controller/service, with only local data/search/model peers. */
class ProductPriceAnalysisHttpIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void realHttpPreservesSelectedSpecResultStatesZeroPriceAndAuthentication() throws Exception {
        try (var web = new AnnotationConfigServletWebServerApplicationContext(Web.class)) {
            String base = "http://127.0.0.1:" + web.getWebServer().getPort();
            var controls = web.getBean(Controls.class);
            var fixture = web.getBean(AiProductPriceAnalysisServiceTest.Fixture.class);
            var guest = post(base, "", "{\"specId\":10}");
            assertEquals(401, guest.statusCode());
            assertEquals(401, JSON.readTree(guest.body()).path("code").asInt());
            assertTrue(controls.peer.requests.isEmpty());

            var missing = post(base, "account", "{}");
            assertNotEquals(200, JSON.readTree(missing.body()).path("code").asInt());
            assertTrue(controls.peer.requests.isEmpty());

            var supported = post(base, "account", "{\"specId\":10}");
            JsonNode payload = JSON.readTree(supported.body());
            assertEquals(200, supported.statusCode());
            assertEquals(200, payload.path("code").asInt());
            var data = payload.path("data");
            assertEquals("SUPPORTED", data.path("status").asText());
            assertEquals("SAME_PRODUCT", data.path("analysisBasis").asText());
            assertTrue(data.path("references").isArray());
            assertEquals(2, data.path("sources").size());
            assertEquals(JD, data.path("sources").get(0).path("url").asText());
            assertEquals(SUNING, data.path("sources").get(1).path("url").asText());
            assertEquals("2026-12-19T12:00:00+08:00", data.path("searchedAt").asText());
            assertTrue(controls.peer.requests.getFirst().body().path("query").asText().contains("黑色"));
            assertEquals(1, controls.peer.requests.size());

            // The other selected variant has no same-spec evidence in the same peer response.
            fixture.spec.setSpecName("白色");
            var insufficientResponse = post(base, "account", "{\"specId\":10}");
            var insufficient = JSON.readTree(insufficientResponse.body()).path("data");
            assertEquals("INSUFFICIENT", insufficient.path("status").asText());
            assertEquals("PRODUCT_ONLY", insufficient.path("analysisBasis").asText());
            assertEquals(0, insufficient.path("sources").size());
            assertFalse(insufficient.has("marketLow"));
            assertEquals(2, controls.peer.requests.size());

            fixture.product.setName("OPPO Find X9 Pro 16GB+512GB");
            fixture.spec.setSpecName("追光红");
            String official = "https://www.oppo.com/cn/smartphones/series-find-x/find-x9-pro/specs/";
            controls.peer.body = JSON.writeValueAsString(Map.of("results", List.of(
                    Map.of("title", "OPPO Find X9 Pro 规格参数", "url", official, "content", "屏幕尺寸：6.78英寸"))));
            var webResponse = post(base, "account", "{\"specId\":10}");
            var context = JSON.readTree(webResponse.body()).path("data");
            assertEquals("INSUFFICIENT", context.path("status").asText());
            assertEquals("WEB_CONTEXT", context.path("analysisBasis").asText());
            assertTrue(context.path("analysis").asText().contains("6.78 英寸"));
            assertEquals(0, context.path("sources").size());
            assertFalse(context.has("marketHigh"));
            assertEquals(official, context.path("references").get(0).path("url").asText());
            assertFalse(context.path("references").get(0).has("price"));

            controls.enabled = false;
            fixture.product.setPrice(java.math.BigDecimal.ZERO);
            var unavailableResponse = post(base, "account", "{\"specId\":10}");
            var unavailable = JSON.readTree(unavailableResponse.body()).path("data");
            assertEquals("UNAVAILABLE", unavailable.path("status").asText());
            assertEquals("PRODUCT_ONLY", unavailable.path("analysisBasis").asText());
            assertEquals(0, unavailable.path("currentPrice").decimalValue().signum());
            assertEquals(0, unavailable.path("sources").size());
            assertFalse(unavailable.has("searchedAt"));
            assertEquals(3, controls.peer.requests.size());

            fixture.product.setHasSpec(0);
            assertEquals(200, JSON.readTree(post(base, "account", "{}").body()).path("code").asInt());
            // Pass the real MVC response bodies to the frontend fixture without shared services.
            Files.writeString(Path.of("target", "price-analysis-http-responses.json"), JSON.writeValueAsString(Map.of(
                    "SUPPORTED", payload, "INSUFFICIENT", JSON.readTree(insufficientResponse.body()),
                    "WEB_CONTEXT", JSON.readTree(webResponse.body()),
                    "UNAVAILABLE", JSON.readTree(unavailableResponse.body()))));
        }
    }

    private static HttpResponse<String> post(String base, String token, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + "/api/ai/product-price-analysis/7"))
                .timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
                .header("Authorization", token.isEmpty() ? "" : "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    static final class Controls implements AutoCloseable {
        final TavilyPriceSearchClientTest.Peer peer = new TavilyPriceSearchClientTest.Peer();
        final StructuredOutputPeer model = new StructuredOutputPeer("{\"relation\":\"below\",\"advice\":\"warranty\"}", """
                {"analysis":"经常在路上阅读的话，6.78 英寸的屏幕可以作为选购条件之一。",
                 "advice":"先把手边手机和常用包袋比一比，再核对整机重量。","referenceIds":[1]}
                """);
        volatile boolean enabled = true;
        Controls() throws Exception {
            peer.body = JSON.writeValueAsString(Map.of("results", List.of(
                    Map.of("title", SKU, "url", JD, "content", SKU + " 售价 ¥120.00"),
                    Map.of("title", SKU, "url", SUNING, "content", SKU + " 售价 ¥149.00"))));
        }
        @Override public void close() { peer.close(); model.close(); }
    }

    @Configuration
    @org.springframework.web.servlet.config.annotation.EnableWebMvc
    @Import({com.nex.nexmart.config.SecurityConfig.class,
            com.nex.nexmart.exception.GlobalExceptionHandler.class, ProductPriceAnalysisController.class})
    static class Web extends AiProductPriceAnalysisServiceTest.Web {
        @Bean Controls controls() throws Exception { return new Controls(); }
        @Override @Bean AiProductPriceAnalysisServiceTest.Fixture fixture() {
            return new AiProductPriceAnalysisServiceTest.Fixture();
        }
        @Bean @Override AiProductPriceAnalysisService priceAnalysisService(AiProductPriceAnalysisServiceTest.Fixture fixture) {
            Controls controls = controlsUnchecked();
            var peer = controls.peer.client("local-search-only");
            var search = new TavilyPriceSearchClient(JSON, "", URI.create("http://127.0.0.1:1"),
                    Duration.ofMillis(100), TavilyPriceSearchClientTest.CLOCK) {
                @Override boolean configured() { return controls.enabled; }
                @Override SearchResult search(String query) { return peer.search(query); }
            };
            return fixture.service(search, controls.model.client());
        }
        private Controls controlsUnchecked() {
            try { return controls(); } catch (Exception e) { throw new IllegalStateException(e); }
        }
        @Bean TomcatServletWebServerFactory serverFactory() throws Exception {
            var factory = new TomcatServletWebServerFactory(0);
            factory.setAddress(InetAddress.getByName("127.0.0.1"));
            var dir = Files.createTempDirectory(Path.of("target"), "price-mvc-").toFile();
            factory.setBaseDirectory(dir); factory.setDocumentRoot(dir);
            return factory;
        }
        @Bean ServletRegistrationBean<DispatcherServlet> dispatcher(WebApplicationContext context) {
            return new ServletRegistrationBean<>(new DispatcherServlet(context), "/");
        }
        @Bean FilterRegistrationBean<DelegatingFilterProxy> securityRegistration() {
            var registration = new FilterRegistrationBean<>(new DelegatingFilterProxy("springSecurityFilterChain"));
            registration.setDispatcherTypes(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR);
            registration.setAsyncSupported(true); registration.setOrder(-100);
            return registration;
        }
    }
}
