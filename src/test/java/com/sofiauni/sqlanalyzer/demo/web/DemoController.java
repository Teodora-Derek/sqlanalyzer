package com.sofiauni.sqlanalyzer.demo.web;

import com.sofiauni.sqlanalyzer.demo.service.CatalogService;
import com.sofiauni.sqlanalyzer.demo.service.LoadService;
import com.sofiauni.sqlanalyzer.demo.service.OrderService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * Demo endpoints, each deliberately exercising one inefficient access pattern so the analyzer has
 * something to detect, except the healthy {@code GET /orders/{id}}. This controller is part of the test harness and is not shipped with the library.
 */
@RestController
@RequestMapping("/api/demo")
public class DemoController {

    private static final int MAX_FLOOD_QUERIES = 50_000;
    private static final int MAX_SLOW_MS = 5_000;

    private final OrderService orderService;
    private final CatalogService catalogService;
    private final LoadService loadService;

    public DemoController(OrderService orderService, CatalogService catalogService, LoadService loadService) {
        this.orderService = orderService;
        this.catalogService = catalogService;
        this.loadService = loadService;
    }

    @GetMapping("/orders")
    public List<OrderService.OrderSummary> orders() {
        return orderService.listOrdersWithItemCounts();
    }

    @GetMapping("/orders/{id}")
    public ResponseEntity<OrderService.OrderDetails> order(@PathVariable Long id) {
        return ResponseEntity.of(orderService.findOrder(id));
    }

    @GetMapping("/orders/{id}/repeated")
    public Map<String, Integer> repeated(@PathVariable Long id) {
        return Map.of("itemCount", orderService.repeatedLookup(id));
    }

    @GetMapping("/products")
    public Map<String, Integer> products() {
        return Map.of("count", catalogService.countAllProducts());
    }

    @GetMapping("/products/raw")
    public Map<String, Integer> productsRaw() {
        return Map.of("count", catalogService.countAllProductsRaw());
    }

    @PostMapping("/import")
    public Map<String, Object> importProducts(@RequestParam(defaultValue = "60") int count,
                                              @RequestParam(defaultValue = "false") boolean rollback) {
        catalogService.importProducts(count, rollback);
        return Map.of("imported", count, "rolledBack", rollback);
    }

    /** Load test: one request that runs {@code queries} lookups. */
    @GetMapping("/flood")
    public ResponseEntity<Map<String, Integer>> flood(@RequestParam(defaultValue = "2000") int queries) {
        if (queries < 1 || queries > MAX_FLOOD_QUERIES) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(Map.of("queries", queries, "found", loadService.flood(queries)));
    }

    /** Load test: one query that sleeps {@code ms} in the database. */
    @GetMapping("/slow")
    public ResponseEntity<Map<String, Integer>> slow(@RequestParam(defaultValue = "600") int ms) {
        if (ms < 0 || ms > MAX_SLOW_MS) {
            return ResponseEntity.badRequest().build();
        }
        loadService.slow(ms);
        return ResponseEntity.ok(Map.of("sleptMs", ms));
    }
}
