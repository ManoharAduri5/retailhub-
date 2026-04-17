// ─── Order.java ──────────────────────────────────────────────────────────────
package com.retailhub.orders.model;

import com.azure.spring.data.cosmos.core.mapping.Container;
import com.azure.spring.data.cosmos.core.mapping.PartitionKey;
import lombok.*;
import org.springframework.data.annotation.Id;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Order document stored in Azure CosmosDB.
 *
 * WHY COSMOS instead of SQL?
 * Orders have variable line item structures, event history, and need
 * high-throughput writes (think Black Friday). CosmosDB partitioned
 * by storeId gives us horizontal scale without schema migrations.
 */
@Container(containerName = "orders")
@Data @NoArgsConstructor @AllArgsConstructor @Builder
public class Order {

    @Id
    private String id;             // e.g. "ORD-9841"

    @PartitionKey
    private String storeId;        // e.g. "STORE-1042" — CosmosDB partition key

    private String customerId;
    private String customerName;
    private String customerEmail;

    private List<OrderLineItem> lineItems;
    private BigDecimal totalAmount;

    private OrderStatus status;
    private OrderType type;        // PURCHASE or RETURN

    private String createdBy;      // employee userId from JWT
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    private String notes;

    @Data @NoArgsConstructor @AllArgsConstructor
    public static class OrderLineItem {
        private String sku;
        private String productName;
        private int quantity;
        private BigDecimal unitPrice;
        private BigDecimal lineTotal;
    }

    public enum OrderStatus { PENDING, PROCESSING, READY, COMPLETE, CANCELLED, RETURN_REQUESTED, RETURNED }
    public enum OrderType   { PURCHASE, RETURN }
}


// ─── OrderRepository.java ────────────────────────────────────────────────────
package com.retailhub.orders.repository;

import com.retailhub.orders.model.Order;
import com.azure.spring.data.cosmos.repository.CosmosRepository;
import org.springframework.stereotype.Repository;
import java.util.List;

@Repository
public interface OrderRepository extends CosmosRepository<Order, String> {
    List<Order> findByStoreId(String storeId);
    List<Order> findByStoreIdAndStatus(String storeId, Order.OrderStatus status);
    List<Order> findByCustomerId(String customerId);
}


// ─── OrdersKafkaConsumer.java ────────────────────────────────────────────────
package com.retailhub.orders.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.retailhub.orders.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Listens to inventory-events topic from the Inventory Service.
 * When stock runs out, automatically flags pending orders containing that SKU.
 *
 * This demonstrates Kafka async decoupling between microservices:
 * Inventory Service publishes → Orders Service consumes
 * No direct HTTP call between services. Fully decoupled.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OrdersKafkaConsumer {

    private final OrderService orderService;
    private final ObjectMapper objectMapper;

    @KafkaListener(topics = "inventory-events", groupId = "orders-service-group")
    public void handleInventoryEvent(String message) {
        try {
            var event = objectMapper.readTree(message);
            String eventType = event.get("eventType").asText();
            String sku = event.get("sku").asText();

            if ("STOCK_OUT".equals(eventType)) {
                log.warn("Stock out for SKU: {}. Flagging pending orders.", sku);
                orderService.flagOrdersForStockOut(sku);
            }
        } catch (Exception e) {
            log.error("Failed to process inventory event: {}", message, e);
            // In production: this goes to a Dead Letter Queue (DLQ)
        }
    }
}


// ─── OrderService.java ───────────────────────────────────────────────────────
package com.retailhub.orders.service;

import com.retailhub.orders.model.Order;
import com.retailhub.orders.repository.OrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class OrderService {

    private final OrderRepository orderRepository;

    public List<Order> getOrdersByStore(String storeId) {
        return orderRepository.findByStoreId(storeId);
    }

    public Order createOrder(Order order) {
        order.setId("ORD-" + UUID.randomUUID().toString().substring(0, 6).toUpperCase());
        order.setStatus(Order.OrderStatus.PENDING);
        order.setCreatedAt(LocalDateTime.now());
        order.setUpdatedAt(LocalDateTime.now());
        return orderRepository.save(order);
    }

    public Order updateStatus(String orderId, Order.OrderStatus newStatus) {
        Order order = orderRepository.findById(orderId)
            .orElseThrow(() -> new RuntimeException("Order not found: " + orderId));
        order.setStatus(newStatus);
        order.setUpdatedAt(LocalDateTime.now());
        return orderRepository.save(order);
    }

    public Order processReturn(String orderId) {
        Order order = orderRepository.findById(orderId)
            .orElseThrow(() -> new RuntimeException("Order not found: " + orderId));
        order.setStatus(Order.OrderStatus.RETURN_REQUESTED);
        order.setType(Order.OrderType.RETURN);
        order.setUpdatedAt(LocalDateTime.now());
        log.info("Return initiated for order: {}", orderId);
        return orderRepository.save(order);
    }

    /**
     * Called by Kafka consumer when inventory runs out for a SKU.
     * Flags all pending orders containing that SKU with a note.
     */
    public void flagOrdersForStockOut(String sku) {
        // In a real system, query pending orders containing this SKU
        // For now: log and handle via service bus notification
        log.warn("Flagging pending orders containing SKU: {} due to stock out", sku);
    }
}


// ─── OrdersController.java ────────────────────────────────────────────────────
package com.retailhub.orders.controller;

import com.retailhub.orders.model.Order;
import com.retailhub.orders.service.OrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import java.util.List;

@RestController
@RequestMapping("/api/orders")
@RequiredArgsConstructor
public class OrdersController {

    private final OrderService orderService;

    @GetMapping("/store/{storeId}")
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<List<Order>> getOrdersByStore(@PathVariable String storeId) {
        return ResponseEntity.ok(orderService.getOrdersByStore(storeId));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Order> createOrder(@RequestBody Order order) {
        return ResponseEntity.ok(orderService.createOrder(order));
    }

    @PatchMapping("/{orderId}/status")
    @PreAuthorize("hasAnyRole('DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Order> updateStatus(@PathVariable String orderId,
                                               @RequestParam Order.OrderStatus status) {
        return ResponseEntity.ok(orderService.updateStatus(orderId, status));
    }

    @PostMapping("/{orderId}/return")
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Order> processReturn(@PathVariable String orderId) {
        return ResponseEntity.ok(orderService.processReturn(orderId));
    }
}
