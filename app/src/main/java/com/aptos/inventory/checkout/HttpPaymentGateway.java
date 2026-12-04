package com.aptos.inventory.checkout;

import com.aptos.inventory.web.Json;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Talks to the payment provider over HTTP (the mock lives in harness/payment_mock.py). */
public final class HttpPaymentGateway implements PaymentGateway {

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(1))
            .build();
    private final String baseUrl;
    private final Duration timeout;

    public HttpPaymentGateway(String baseUrl, int timeoutMillis) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.timeout = Duration.ofMillis(timeoutMillis);
    }

    @Override
    public Result charge(String ref, long amountMinor, String token) {
        String body = Json.write(Json.obj("ref", ref, "amountMinor", amountMinor, "token", token));
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(baseUrl + "/charges"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        if (r == null) {
            return Result.UNKNOWN;
        }
        if (r.statusCode() == 200 || r.statusCode() == 201) {
            return "CHARGED".equals(status(r)) ? Result.CHARGED : Result.UNKNOWN;
        }
        if (r.statusCode() == 402) {
            return Result.DECLINED; // declined, or rejected because we voided this ref earlier
        }
        return Result.UNKNOWN;
    }

    @Override
    public Result lookup(String ref) {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(baseUrl + "/charges/" + ref)).GET());
        if (r == null) {
            return Result.UNKNOWN;
        }
        if (r.statusCode() == 404) {
            return Result.NOT_FOUND;
        }
        return r.statusCode() == 200 ? parse(status(r)) : Result.UNKNOWN;
    }

    @Override
    public Result voidCharge(String ref) {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(baseUrl + "/charges/" + ref + "/void"))
                .POST(HttpRequest.BodyPublishers.noBody()));
        if (r == null) {
            return Result.UNKNOWN;
        }
        return r.statusCode() == 200 || r.statusCode() == 409 ? parse(status(r)) : Result.UNKNOWN;
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) {
        try {
            return client.send(builder.timeout(timeout).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            return null; // includes HttpTimeoutException: the outcome is unknown, not failed
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static String status(HttpResponse<String> r) {
        try {
            JsonNode node = Json.MAPPER.readTree(r.body());
            return node.path("status").asText("");
        } catch (IOException e) {
            return "";
        }
    }

    private static Result parse(String status) {
        return switch (status) {
            case "CHARGED" -> Result.CHARGED;
            case "DECLINED" -> Result.DECLINED;
            case "VOIDED" -> Result.VOIDED;
            default -> Result.UNKNOWN;
        };
    }
}
