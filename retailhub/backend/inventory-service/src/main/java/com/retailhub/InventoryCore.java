// ─── Product.java ───────────────────────────────────────────────────────────
package com.retailhub.inventory.model;

import jakarta.persistence.*;
import lombok.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;

@Entity
@Table(name = "products")
@Data @NoArgsConstructor @AllArgsConstructor @Builder
public class Product {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true, nullable = false)
    private String sku;

    @Column(nullable = false)
    private String name;

    private String category;
    private String location;

    @Column(nullable = false)
    private Integer quantity;

    @Column(name = "min_level")
    private Integer minLevel;

    @Column(name = "unit_price", precision = 10, scale = 2)
    private BigDecimal unitPrice;

    @Enumerated(EnumType.STRING)
    private StockStatus status;

    @Column(name = "last_updated")
    private LocalDateTime lastUpdated;

    @PreUpdate @PrePersist
    public void updateTimestamp() {
        this.lastUpdated = LocalDateTime.now();
        this.status = quantity == 0 ? StockStatus.OUT_OF_STOCK
                    : quantity <= minLevel ? StockStatus.LOW_STOCK
                    : StockStatus.IN_STOCK;
    }

    public enum StockStatus { IN_STOCK, LOW_STOCK, OUT_OF_STOCK }
}


// ─── ProductRepository.java ─────────────────────────────────────────────────
package com.retailhub.inventory.repository;

import com.retailhub.inventory.model.Product;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProductRepository extends JpaRepository<Product, Long> {
    Optional<Product> findBySku(String sku);
    List<Product> findByCategory(String category);
    List<Product> findByStatusIn(List<Product.StockStatus> statuses);
}


// ─── InventoryEvent.java ────────────────────────────────────────────────────
package com.retailhub.inventory.event;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data @NoArgsConstructor @AllArgsConstructor
public class InventoryEvent {
    private String eventType;   // STOCK_LOW, STOCK_OUT, RESTOCK
    private String sku;
    private String productName;
    private int currentQuantity;
    private String timestamp;
}


// ─── InventoryKafkaProducer.java ─────────────────────────────────────────────
package com.retailhub.inventory.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.retailhub.inventory.event.InventoryEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryKafkaProducer {

    private static final String TOPIC = "inventory-events";
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    public void publishStockAlert(InventoryEvent event) {
        try {
            String message = objectMapper.writeValueAsString(event);
            kafkaTemplate.send(TOPIC, event.getSku(), message);
            log.info("Published inventory event: {} for SKU: {}", event.getEventType(), event.getSku());
        } catch (Exception e) {
            log.error("Failed to publish inventory event for SKU: {}", event.getSku(), e);
        }
    }
}


// ─── InventoryService.java ───────────────────────────────────────────────────
package com.retailhub.inventory.service;

import com.retailhub.inventory.event.InventoryEvent;
import com.retailhub.inventory.kafka.InventoryKafkaProducer;
import com.retailhub.inventory.model.Product;
import com.retailhub.inventory.repository.ProductRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class InventoryService {

    private final ProductRepository productRepository;
    private final InventoryKafkaProducer kafkaProducer;

    public List<Product> getAllProducts() {
        return productRepository.findAll();
    }

    public Optional<Product> getProductBySku(String sku) {
        return productRepository.findBySku(sku);
    }

    public List<Product> getLowStockAlerts() {
        return productRepository.findByStatusIn(
            List.of(Product.StockStatus.LOW_STOCK, Product.StockStatus.OUT_OF_STOCK)
        );
    }

    @Transactional
    public Product createProduct(Product product) {
        return productRepository.save(product);
    }

    @Transactional
    public Product updateStock(String sku, int newQuantity) {
        Product product = productRepository.findBySku(sku)
            .orElseThrow(() -> new RuntimeException("Product not found: " + sku));

        int previous = product.getQuantity();
        product.setQuantity(newQuantity);
        Product saved = productRepository.save(product);

        // Publish Kafka event if stock changed to low/out
        if (saved.getStatus() != Product.StockStatus.IN_STOCK) {
            String eventType = newQuantity == 0 ? "STOCK_OUT" : "STOCK_LOW";
            kafkaProducer.publishStockAlert(new InventoryEvent(
                eventType, sku, product.getName(), newQuantity,
                LocalDateTime.now().toString()
            ));
            log.warn("Stock alert sent: {} for {} (was: {}, now: {})", eventType, sku, previous, newQuantity);
        }

        return saved;
    }

    @Transactional
    public void deleteProduct(String sku) {
        Product product = productRepository.findBySku(sku)
            .orElseThrow(() -> new RuntimeException("Product not found: " + sku));
        productRepository.delete(product);
    }
}


// ─── InventoryController.java ────────────────────────────────────────────────
package com.retailhub.inventory.controller;

import com.retailhub.inventory.model.Product;
import com.retailhub.inventory.service.InventoryService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/inventory")
@RequiredArgsConstructor
public class InventoryController {

    private final InventoryService inventoryService;

    // All authenticated users can view inventory
    @GetMapping
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<List<Product>> getAllProducts() {
        return ResponseEntity.ok(inventoryService.getAllProducts());
    }

    @GetMapping("/{sku}")
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Product> getProduct(@PathVariable String sku) {
        return inventoryService.getProductBySku(sku)
            .map(ResponseEntity::ok)
            .orElse(ResponseEntity.notFound().build());
    }

    @GetMapping("/alerts/low-stock")
    @PreAuthorize("hasAnyRole('DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<List<Product>> getLowStockAlerts() {
        return ResponseEntity.ok(inventoryService.getLowStockAlerts());
    }

    // Only managers and admin can create/modify
    @PostMapping
    @PreAuthorize("hasAnyRole('DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Product> createProduct(@RequestBody Product product) {
        return ResponseEntity.ok(inventoryService.createProduct(product));
    }

    @PatchMapping("/{sku}/stock")
    @PreAuthorize("hasAnyRole('DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Product> updateStock(@PathVariable String sku,
                                               @RequestParam int quantity) {
        return ResponseEntity.ok(inventoryService.updateStock(sku, quantity));
    }

    // Only Admin can delete
    @DeleteMapping("/{sku}")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<Void> deleteProduct(@PathVariable String sku) {
        inventoryService.deleteProduct(sku);
        return ResponseEntity.noContent().build();
    }
}
