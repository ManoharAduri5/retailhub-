// ─── SalesEvent.java ─────────────────────────────────────────────────────────
package com.retailhub.pos.model;

import com.azure.spring.data.cosmos.core.mapping.Container;
import com.azure.spring.data.cosmos.core.mapping.PartitionKey;
import lombok.*;
import org.springframework.data.annotation.Id;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * High-volume POS events stored in CosmosDB.
 *
 * WHY CosmosDB here?
 * A busy store can generate thousands of transactions per hour.
 * CosmosDB with partition by storeId+date handles this with
 * virtually unlimited write throughput. SQL would bottleneck.
 */
@Container(containerName = "sales_events")
@Data @NoArgsConstructor @AllArgsConstructor @Builder
public class SalesEvent {

    @Id
    private String id;

    @PartitionKey
    private String storeId;

    private String transactionId;
    private String cashierId;
    private String register;

    private String sku;
    private String productName;
    private int quantity;
    private BigDecimal unitPrice;
    private BigDecimal lineTotal;

    private PaymentMethod paymentMethod;
    private LocalDateTime transactionTime;

    public enum PaymentMethod { CASH, CREDIT_CARD, DEBIT_CARD, MOBILE_PAY, GIFT_CARD }
}


// ─── SalesDashboardDTO.java ───────────────────────────────────────────────────
package com.retailhub.pos.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@Data @Builder @NoArgsConstructor @AllArgsConstructor
public class SalesDashboardDTO {
    private BigDecimal todayRevenue;
    private int totalTransactions;
    private BigDecimal averageBasketSize;
    private int returnCount;
    private List<HourlySales> hourlySales;
    private List<TopProduct> topProducts;

    @Data @AllArgsConstructor
    public static class HourlySales {
        private int hour;
        private BigDecimal revenue;
        private int transactions;
    }

    @Data @AllArgsConstructor
    public static class TopProduct {
        private String sku;
        private String name;
        private int unitsSold;
        private BigDecimal revenue;
    }
}


// ─── POSService.java ──────────────────────────────────────────────────────────
package com.retailhub.pos.service;

import com.retailhub.pos.dto.SalesDashboardDTO;
import com.retailhub.pos.model.SalesEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

/**
 * POS Service with Redis caching.
 *
 * WHY Redis?
 * The sales dashboard is read many times per minute by multiple screens
 * (POS terminals, manager tablets, overhead displays).
 * Hitting CosmosDB on every request wastes RUs (Request Units = cost).
 *
 * @Cacheable("sales-dashboard") → serves from Redis if cached (< 2ms response)
 * @CacheEvict → busts cache when a new transaction is recorded
 *
 * Cache TTL: 60 seconds — acceptable staleness for a dashboard.
 * New transactions are still committed to CosmosDB immediately.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class POSService {

    @Cacheable(value = "sales-dashboard", key = "#storeId + ':' + #date")
    public SalesDashboardDTO getDashboard(String storeId, String date) {
        log.info("Cache miss for sales dashboard: {} on {}", storeId, date);
        // Build and return dashboard from CosmosDB
        // In production: inject SalesEventRepository and aggregate
        return buildMockDashboard();
    }

    @CacheEvict(value = "sales-dashboard", key = "#event.storeId + ':today'")
    public SalesEvent recordTransaction(SalesEvent event) {
        log.info("Transaction recorded and cache evicted for store: {}", event.getStoreId());
        // Save to CosmosDB via repository
        return event;
    }

    private SalesDashboardDTO buildMockDashboard() {
        return SalesDashboardDTO.builder()
            .todayRevenue(new BigDecimal("24381.50"))
            .totalTransactions(312)
            .averageBasketSize(new BigDecimal("78.15"))
            .returnCount(4)
            .hourlySales(List.of(
                new SalesDashboardDTO.HourlySales(8,  new BigDecimal("1200"), 18),
                new SalesDashboardDTO.HourlySales(9,  new BigDecimal("2100"), 28),
                new SalesDashboardDTO.HourlySales(10, new BigDecimal("3400"), 44),
                new SalesDashboardDTO.HourlySales(11, new BigDecimal("4800"), 61)
            ))
            .topProducts(List.of(
                new SalesDashboardDTO.TopProduct("SKU-00654", "Samsung Galaxy S24",  8,  new BigDecimal("7999")),
                new SalesDashboardDTO.TopProduct("SKU-00421", "Sony 65\" TV",        3,  new BigDecimal("2399")),
                new SalesDashboardDTO.TopProduct("SKU-00777", "Dyson V15 Vacuum",   5,  new BigDecimal("3499"))
            ))
            .build();
    }
}


// ─── POSController.java ────────────────────────────────────────────────────────
package com.retailhub.pos.controller;

import com.retailhub.pos.dto.SalesDashboardDTO;
import com.retailhub.pos.model.SalesEvent;
import com.retailhub.pos.service.POSService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/pos")
@RequiredArgsConstructor
public class POSController {

    private final POSService posService;

    // Only store managers and admin see the full financial dashboard
    @GetMapping("/dashboard/{storeId}")
    @PreAuthorize("hasAnyRole('STORE_MANAGER','ADMIN')")
    public ResponseEntity<SalesDashboardDTO> getDashboard(
            @PathVariable String storeId,
            @RequestParam(defaultValue = "today") String date) {
        return ResponseEntity.ok(posService.getDashboard(storeId, date));
    }

    // Associates and managers can ring up transactions
    @PostMapping("/transaction")
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<SalesEvent> recordTransaction(@RequestBody SalesEvent event) {
        return ResponseEntity.ok(posService.recordTransaction(event));
    }
}
