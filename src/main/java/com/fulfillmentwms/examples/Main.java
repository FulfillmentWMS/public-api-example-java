/*
 * Copyright 2025-2026 Fulfillment WMS
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at http://www.apache.org/licenses/LICENSE-2.0
 */
package com.fulfillmentwms.examples;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A console tour of the INSPIRE public REST API. Set the environment variable {@code INSPIRE_API_KEY} to an API key,
 * then run one of:
 *
 * <pre>
 *   java -jar target/inspire-example.jar                    the tour: warehouses, newest orders, one order in full
 *   java -jar target/inspire-example.jar warehouses
 *   java -jar target/inspire-example.jar accounts
 *   java -jar target/inspire-example.jar orders [STATUS]    e.g. orders WAITING_PICK
 *   java -jar target/inspire-example.jar order ORDER_ID
 *   java -jar target/inspire-example.jar inventory [ITEMCODE]
 *   java -jar target/inspire-example.jar tasks
 * </pre>
 */
public final class Main {

    private Main() {}

    public static void main(final String[] args) throws Exception {
        String key = System.getenv("INSPIRE_API_KEY");
        if (key == null || key.isBlank()) {
            System.err.println("Set INSPIRE_API_KEY to your INSPIRE API key (Admin › Security › Users › a user › API keys).");
            System.exit(2);
        }
        InspireClient inspire = InspireClient.fromApiKey(key);
        String command = args.length == 0 ? "tour" : args[0];
        try {
            switch (command) {
                case "tour" -> tour(inspire);
                case "warehouses" -> warehouses(inspire);
                case "accounts" -> accounts(inspire);
                case "orders" -> orders(inspire, args.length > 1 ? args[1] : null, 10);
                case "order" -> order(inspire, required(args, "order needs an order_id (from the orders list)"));
                case "inventory" -> inventory(inspire, args.length > 1 ? args[1] : null);
                case "tasks" -> tasks(inspire);
                default -> {
                    System.err.println("Commands: tour, warehouses, accounts, orders [STATUS], order ORDER_ID, inventory [ITEMCODE], tasks");
                    System.exit(2);
                }
            }
            System.out.println();
            System.out.println("Calls left this minute: " + inspire.rateLimitRemaining());
        } catch (InspireClient.InspireApiException e) {
            // every refusal says what to do: NoPermission names the permission to ask for, RateLimited when to try again
            System.err.println("INSPIRE refused the call: " + e.getMessage());
            System.exit(1);
        }
    }

    /** Warehouses, the newest shipping orders, then the first one in full. */
    static void tour(final InspireClient inspire) throws Exception {
        System.out.println("INSPIRE at " + inspire.apiBase());
        System.out.println();
        warehouses(inspire);
        System.out.println();
        JsonNode rows = orders(inspire, null, 5);
        if (rows.size() > 0) {
            System.out.println();
            order(inspire, rows.get(0).path("order_id").asText());
        }
    }

    /** GET /v1/api/pub/lists/facilities/query: the key's user's warehouses. */
    static void warehouses(final InspireClient inspire) throws Exception {
        JsonNode rows = inspire.get("v1/api/pub/lists/facilities/query", null);
        System.out.println("Warehouses (" + rows.size() + ")");
        for (JsonNode w : rows) System.out.printf("  %-8s %-30s %s%n", w.path("code").asText(""), w.path("name").asText(), w.path("id").asText());
    }

    /** GET /v1/api/pub/lists/accounts/query: the key's user's client accounts. */
    static void accounts(final InspireClient inspire) throws Exception {
        JsonNode rows = inspire.get("v1/api/pub/lists/accounts/query", null);
        System.out.println("Client accounts (" + rows.size() + ")");
        for (JsonNode a : rows) System.out.printf("  %-12s %-30s %s%n", a.path("code").asText(""), a.path("name").asText(), a.path("id").asText());
    }

    /** POST /v1/api/pub/order/orders/query: shipping orders, newest first (a status narrows them). */
    static JsonNode orders(final InspireClient inspire, final String status, final int limit) throws Exception {
        Map<String, Object> query = new LinkedHashMap<>();
        if (status != null) query.put("statuses", List.of(status.toUpperCase()));
        query.put("limit", limit);
        JsonNode rows = inspire.post("v1/api/pub/order/orders/query", query);
        System.out.println("Shipping orders" + (status == null ? "" : " " + status.toUpperCase()) + ", newest first (" + rows.size() + ")");
        for (JsonNode o : rows) {
            System.out.printf("  %-16s %-14s %-24s %-18s %s pcs%n", o.path("trans_number").asText(), o.path("order_number").asText(""),
                    o.path("status_name").asText(), o.path("account").asText(), o.path("pieces").asText("0"));
            if (!o.path("waiting_for").isMissingNode() && !o.path("waiting_for").isNull())
                System.out.println("                   on hold / issue: " + o.path("waiting_for").asText());
        }
        return rows;
    }

    /** GET /v1/api/pub/order/orders/{id}: one order as INSPIRE has it now, lines and packages. */
    static void order(final InspireClient inspire, final String orderId) throws Exception {
        JsonNode o = inspire.get("v1/api/pub/order/orders/" + orderId, null);
        System.out.println("Order " + o.path("trans_number").asText() + " (" + o.path("order_number").asText("") + ")");
        System.out.println("  status:    " + o.path("status").asText());
        System.out.println("  warehouse: " + o.path("warehouse").asText(""));
        System.out.println("  carrier:   " + o.path("carrier").asText("") + " " + o.path("ship_method").asText(""));
        if (!o.path("completed_on").isNull()) System.out.println("  shipped:   " + o.path("completed_on").asText(""));
        System.out.println("  lines:");
        for (JsonNode l : o.path("lines"))
            System.out.printf("    %-24s ordered %-6s shipped %s%n", l.path("itemcode").asText(), l.path("ordered").asText(), l.path("done").asText("0"));
        for (JsonNode p : o.path("packages"))
            System.out.println("  package " + p.path("parcelid").asText() + " tracking " + p.path("tracking_code").asText(""));
    }

    /** POST /v1/api/pub/inv/query: stock summed per item, account and warehouse (an item code narrows it). */
    static void inventory(final InspireClient inspire, final String itemcode) throws Exception {
        Map<String, Object> query = new LinkedHashMap<>();
        if (itemcode != null) query.put("itemcode", itemcode);
        JsonNode rows = inspire.post("v1/api/pub/inv/query", query);
        System.out.println("Inventory (" + rows.size() + " rows)");
        int shown = 0;
        for (JsonNode r : rows) {
            if (shown++ == 25) { System.out.println("  …"); break; }
            System.out.printf("  %-24s %-12s %-20s %8s pcs%n", r.path("itemcode").asText(), r.path("internalstatus").asText(),
                    r.path("facility_name").asText(), r.path("qty_pcs_total").asText("0"));
        }
    }

    /** POST /v1/api/pub/mtask/query: warehouse task stops still open. */
    static void tasks(final InspireClient inspire) throws Exception {
        Map<String, Object> query = new LinkedHashMap<>();
        query.put("statuses", List.of("PENDING", "RELEASED_UNASSIGNED", "RELEASED_ASSIGNED", "WORKING"));
        query.put("limit", 20);
        JsonNode rows = inspire.post("v1/api/pub/mtask/query", query);
        System.out.println("Open warehouse tasks (" + rows.size() + ")");
        for (JsonNode t : rows)
            System.out.printf("  %-14s %-12s %-20s %-12s %s%n", t.path("kind").asText(), t.path("reference").asText(""), t.path("status").asText(),
                    t.path("location").asText(""), t.path("itemcode").asText(""));
    }

    private static String required(final String[] args, final String why) {
        if (args.length < 2) {
            System.err.println(why);
            System.exit(2);
        }
        return args[1];
    }
}
