/*
 * Copyright 2025-2026 Fulfillment WMS
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package com.fulfillmentwms.examples;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * A small client for the INSPIRE public REST API.
 *
 * <ol>
 *   <li><b>The API key.</b> An INSPIRE administrator makes it in Admin › Security › Users › (a user) › API keys. It is one
 *       value, {@code INSPIRE-...}: base64url of four lines — the API's address, the token address, the client id and
 *       the secret. Keep it like a password (an environment variable, never in code).</li>
 *   <li><b>An access token.</b> {@code POST <token address>} with {@code grant_type=client_credentials}, the client id
 *       and the secret answers an access token good for {@code expires_in} seconds (15 minutes). This client asks for a
 *       new one a minute before it runs out, and once more if a call says the token is no longer good (401).</li>
 *   <li><b>Calls.</b> {@code Authorization: Bearer <token>} on every call. The program acts as the key's user: it sees only
 *       that user's accounts and warehouses and needs the same permissions the user's screens need.</li>
 * </ol>
 *
 * Every refusal is JSON {@code {"code": "...", "message": "..."}}; this client throws it as {@link InspireApiException}.
 * A call over the licence's rate limit answers 429 with a {@code Retry-After} header: this client waits that long and
 * tries again (up to 3 times). Every answer says what is left in {@code RateLimit-Remaining}.
 */
public final class InspireClient {

    /** What a refused call said: its HTTP status, INSPIRE's code (NoPermission, NotFound, RateLimited…) and message. */
    public static final class InspireApiException extends IOException {
        public final int status;
        public final String code;

        InspireApiException(final int status, final String code, final String message) {
            super(status + " " + code + ": " + message);
            this.status = status;
            this.code = code;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_RATE_RETRIES = 3;

    private final String apiBase;
    private final String tokenUrl;
    private final String clientId;
    private final String secret;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    private String accessToken;
    private Instant renewAt = Instant.EPOCH;
    private String rateLimitRemaining;

    /** A client from the API key (the {@code INSPIRE-...} value shown once when the key was made). */
    public static InspireClient fromApiKey(final String apiKey) {
        if (apiKey == null || !apiKey.trim().startsWith("INSPIRE-"))
            throw new IllegalArgumentException("An INSPIRE API key starts with INSPIRE-");
        String decoded;
        try {
            decoded = new String(Base64.getUrlDecoder().decode(apiKey.trim().substring("INSPIRE-".length())), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The API key isn't complete: copy it again from INSPIRE.", e);
        }
        String[] lines = decoded.split("\n");
        if (lines.length != 4) throw new IllegalArgumentException("The API key isn't complete: copy it again from INSPIRE.");
        return new InspireClient(lines[0], lines[1], lines[2], lines[3]);
    }

    InspireClient(final String apiBase, final String tokenUrl, final String clientId, final String secret) {
        this.apiBase = apiBase.replaceAll("/+$", "");
        this.tokenUrl = tokenUrl;
        this.clientId = clientId;
        this.secret = secret;
    }

    /** The API's address the key names (e.g. https://api.example.com/rest/api). */
    public String apiBase() { return apiBase; }

    /** RateLimit-Remaining of the last answer: calls left in this minute (null before the first call). */
    public String rateLimitRemaining() { return rateLimitRemaining; }

    // ------------------------------------------------------------------ calls

    /** GET a path under the API (e.g. "v1/api/pub/lists/facilities/query") with optional query parameters. */
    public JsonNode get(final String path, final Map<String, String> query) throws IOException, InterruptedException {
        return send("GET", path + queryString(query), null);
    }

    /** POST a JSON body (any object Jackson can write, e.g. a Map) to a path under the API. */
    public JsonNode post(final String path, final Object body) throws IOException, InterruptedException {
        return send("POST", path, JSON.writeValueAsString(body));
    }

    private JsonNode send(final String method, final String path, final String json) throws IOException, InterruptedException {
        boolean renewed = false;
        for (int attempt = 0; ; attempt++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(apiBase + "/" + path.replaceAll("^/+", "")))
                    .timeout(Duration.ofSeconds(60))
                    .header("Authorization", "Bearer " + token())
                    .header("Accept", "application/json");
            b = json == null ? b.method(method, HttpRequest.BodyPublishers.noBody())
                    : b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(json));
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            r.headers().firstValue("RateLimit-Remaining").ifPresent(v -> rateLimitRemaining = v);

            if (r.statusCode() == 401 && !renewed) {
                // the token ended early (the key's session was ended, or the token expired in between): one new token, then again
                renewed = true;
                renewAt = Instant.EPOCH;
                continue;
            }
            if (r.statusCode() == 429 && attempt < MAX_RATE_RETRIES) {
                long wait = r.headers().firstValue("Retry-After").map(Long::parseLong).orElse(5L);
                System.err.println("  (rate limit reached: waiting " + wait + " s as INSPIRE asks)");
                Thread.sleep(Math.max(1, wait) * 1000L);
                continue;
            }
            if (r.statusCode() / 100 != 2) throw refusal(r.statusCode(), r.body());
            return r.body() == null || r.body().isBlank() ? JSON.nullNode() : JSON.readTree(r.body());
        }
    }

    // ------------------------------------------------------------------ the token

    /** A token good for at least another minute: asked for at the first call and a minute before each one runs out. */
    private synchronized String token() throws IOException, InterruptedException {
        if (accessToken != null && Instant.now().isBefore(renewAt)) return accessToken;
        String form = "grant_type=client_credentials&client_id=" + enc(clientId) + "&client_secret=" + enc(secret);
        HttpRequest req = HttpRequest.newBuilder(URI.create(tokenUrl))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            // OAuth answers {"error": "...", "error_description": "..."}
            JsonNode e = safeJson(r.body());
            throw new InspireApiException(r.statusCode(), e.path("error").asText("token_refused"),
                    e.path("error_description").asText("The API key was refused. Check it is still turned on in INSPIRE."));
        }
        JsonNode t = JSON.readTree(r.body());
        accessToken = t.path("access_token").asText();
        long seconds = t.path("expires_in").asLong(900);
        renewAt = Instant.now().plusSeconds(Math.max(30, seconds - 60));
        return accessToken;
    }

    // ------------------------------------------------------------------ small helpers

    private static InspireApiException refusal(final int status, final String body) {
        JsonNode e = safeJson(body);
        String code = e.path("code").asText(e.path("error").asText("Http" + status));
        String message = e.path("message").asText(e.path("error_description").asText(body == null ? "" : body));
        return new InspireApiException(status, code, message);
    }

    private static JsonNode safeJson(final String body) {
        try {
            return body == null || body.isBlank() ? JSON.createObjectNode() : JSON.readTree(body);
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    private static String queryString(final Map<String, String> q) {
        if (q == null || q.isEmpty()) return "";
        return "?" + q.entrySet().stream().filter(e -> e.getValue() != null)
                .map(e -> enc(e.getKey()) + "=" + enc(e.getValue())).collect(Collectors.joining("&"));
    }

    private static String enc(final String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
