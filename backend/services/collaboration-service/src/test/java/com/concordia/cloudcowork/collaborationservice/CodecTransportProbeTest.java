package com.concordia.cloudcowork.collaborationservice;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Read-only diagnostic, not an optimization: same tiny valid Yjs update and live codec. */
@EnabledIfEnvironmentVariable(named = "COLLAB_LOAD_TEST", matches = "true")
class CodecTransportProbeTest {
    @Test void compareJavaHttpVersions() throws Exception {
        var rows = new ArrayList<Map<String, Object>>();
        try (var http = org.apache.hc.client5.http.impl.classic.HttpClients.custom()
                .disableAutomaticRetries().disableRedirectHandling().build()) {
            var times = new ArrayList<Double>();
            for (int i = 0; i < 60; i++) {
                var request = new org.apache.hc.client5.http.classic.methods.HttpPost("http://localhost:18090/validate");
                request.setHeader("X-Codec-Token", "local-codec-development-token");
                request.setEntity(new org.apache.hc.core5.http.io.entity.StringEntity("{\"update\":\"AAA=\"}",
                        org.apache.hc.core5.http.ContentType.APPLICATION_JSON));
                long start = System.nanoTime();
                http.execute(request, response -> {
                    assertEquals(200, response.getCode());
                    org.apache.hc.core5.http.io.entity.EntityUtils.consume(response.getEntity());
                    return null;
                });
                if (i >= 10) times.add((System.nanoTime() - start) / 1_000_000.0);
            }
            times.sort(Double::compareTo);
            rows.add(Map.of("requested", "ApacheHttpClient5", "samples", times.size(),
                    "meanMs", times.stream().mapToDouble(Double::doubleValue).average().orElseThrow(),
                    "p95Ms", times.get((int)Math.ceil(times.size() * .95) - 1)));
        }
        for (String url : System.getProperty("probe.urls", "http://localhost:18090,http://127.0.0.1:18090").split(",")) {
        for (var version : HttpClient.Version.values()) {
            try (var http = HttpClient.newBuilder().version(version).connectTimeout(Duration.ofSeconds(2)).build()) {
                var request = HttpRequest.newBuilder(URI.create(url + "/validate"))
                        .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                        .header("X-Codec-Token", "local-codec-development-token")
                        .POST(HttpRequest.BodyPublishers.ofString("{\"update\":\"AAA=\"}")).build();
                var times = new ArrayList<Double>();
                String actual = "";
                for (int i = 0; i < 60; i++) {
                    long start = System.nanoTime();
                    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, response.statusCode()); actual = response.version().name();
                    if (i >= 10) times.add((System.nanoTime() - start) / 1_000_000.0);
                }
                times.sort(Double::compareTo);
                rows.add(Map.of("url", url, "requested", version.name(), "negotiated", actual, "samples", times.size(),
                        "meanMs", times.stream().mapToDouble(Double::doubleValue).average().orElseThrow(),
                        "p95Ms", times.get((int)Math.ceil(times.size() * .95) - 1)));
            }
        }
        // Same request with the legacy synchronous client: isolate transport behavior, not recommend an API swap.
        var times = new ArrayList<Double>();
        for (int i = 0; i < 60; i++) {
            long start = System.nanoTime();
            var connection = (java.net.HttpURLConnection) URI.create(url + "/validate").toURL().openConnection();
            connection.setConnectTimeout(2000); connection.setReadTimeout(5000);
            connection.setRequestMethod("POST"); connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("X-Codec-Token", "local-codec-development-token");
            try (var body = connection.getOutputStream()) { body.write("{\"update\":\"AAA=\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
            assertEquals(200, connection.getResponseCode());
            try (var body = connection.getInputStream()) { body.readAllBytes(); }
            if (i >= 10) times.add((System.nanoTime() - start) / 1_000_000.0);
        }
        times.sort(Double::compareTo);
        rows.add(Map.of("url", url, "requested", "HttpURLConnection", "samples", times.size(),
                "meanMs", times.stream().mapToDouble(Double::doubleValue).average().orElseThrow(),
                "p95Ms", times.get((int)Math.ceil(times.size() * .95) - 1)));
        }
        Path output = Path.of("target", "codec-transport-probe-" + System.currentTimeMillis() + ".json");
        Files.writeString(output, DocumentContentClusterTest.JSON.writerWithDefaultPrettyPrinter().writeValueAsString(rows));
        System.out.println("Codec transport probe: " + rows + " -> " + output.toAbsolutePath());
    }
}
