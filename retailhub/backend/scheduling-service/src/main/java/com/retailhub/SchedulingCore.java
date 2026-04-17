// ─── Shift.java ──────────────────────────────────────────────────────────────
package com.retailhub.scheduling.model;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDate;
import java.time.LocalTime;

@Entity
@Table(name = "shifts")
@Data @NoArgsConstructor @AllArgsConstructor @Builder
public class Shift {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "employee_id", nullable = false)
    private String employeeId;

    @Column(name = "employee_name")
    private String employeeName;

    @Column(nullable = false)
    private LocalDate shiftDate;

    private LocalTime startTime;
    private LocalTime endTime;

    private String department;
    private String storeId;

    @Enumerated(EnumType.STRING)
    private ShiftType shiftType;

    @Enumerated(EnumType.STRING)
    private ShiftStatus status;

    public enum ShiftType   { AM, PM, OVERNIGHT, OFF }
    public enum ShiftStatus { SCHEDULED, CONFIRMED, COMPLETED, ABSENT, SWAPPED }
}


// ─── ShiftRepository.java ────────────────────────────────────────────────────
package com.retailhub.scheduling.repository;

import com.retailhub.scheduling.model.Shift;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import java.time.LocalDate;
import java.util.List;

@Repository
public interface ShiftRepository extends JpaRepository<Shift, Long> {
    List<Shift> findByStoreIdAndShiftDateBetween(String storeId, LocalDate start, LocalDate end);
    List<Shift> findByEmployeeId(String employeeId);

    @Query("SELECT s FROM Shift s WHERE s.storeId = :storeId AND s.shiftDate = :date")
    List<Shift> findByStoreAndDate(String storeId, LocalDate date);
}


// ─── ServiceBusNotificationService.java ──────────────────────────────────────
package com.retailhub.scheduling.messaging;

import com.azure.messaging.servicebus.ServiceBusSenderClient;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * Uses Azure Service Bus to send guaranteed notifications.
 *
 * WHY Service Bus over Kafka here?
 * - Shift notifications need guaranteed exactly-once delivery
 * - Built-in dead-letter queuing for failed sends
 * - Native Azure integration, simpler auth via Managed Identity
 * - Lower volume than POS events — doesn't need Kafka's throughput
 *
 * Pattern: Scheduling Service publishes to Service Bus queue.
 * Employee notification worker (or Azure Logic App) picks it up and sends
 * push notification / SMS / email.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ServiceBusNotificationService {

    private final ServiceBusSenderClient senderClient;
    private final ObjectMapper objectMapper;

    public void sendShiftNotification(String employeeId, String employeeName,
                                       String shiftDate, String shiftType) {
        try {
            Map<String, String> payload = Map.of(
                "type",         "SHIFT_NOTIFICATION",
                "employeeId",   employeeId,
                "employeeName", employeeName,
                "shiftDate",    shiftDate,
                "shiftType",    shiftType
            );
            String json = objectMapper.writeValueAsString(payload);
            ServiceBusMessage message = new ServiceBusMessage(json);
            message.setMessageId(employeeId + "-" + shiftDate);
            message.getApplicationProperties().put("notificationType", "SHIFT");

            senderClient.sendMessage(message);
            log.info("Shift notification queued for employee: {} on {}", employeeName, shiftDate);
        } catch (Exception e) {
            log.error("Failed to queue shift notification for: {}", employeeId, e);
        }
    }
}


// ─── SchedulingService.java ───────────────────────────────────────────────────
package com.retailhub.scheduling.service;

import com.retailhub.scheduling.messaging.ServiceBusNotificationService;
import com.retailhub.scheduling.model.Shift;
import com.retailhub.scheduling.repository.ShiftRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class SchedulingService {

    private final ShiftRepository shiftRepository;
    private final ServiceBusNotificationService notificationService;

    public List<Shift> getWeeklySchedule(String storeId, LocalDate weekStart) {
        return shiftRepository.findByStoreIdAndShiftDateBetween(
            storeId, weekStart, weekStart.plusDays(6)
        );
    }

    @Transactional
    public Shift createShift(Shift shift) {
        Shift saved = shiftRepository.save(shift);
        // Notify the employee via Azure Service Bus
        notificationService.sendShiftNotification(
            shift.getEmployeeId(),
            shift.getEmployeeName(),
            shift.getShiftDate().toString(),
            shift.getShiftType().name()
        );
        return saved;
    }

    @Transactional
    public Shift updateShift(Long shiftId, Shift updatedShift) {
        Shift existing = shiftRepository.findById(shiftId)
            .orElseThrow(() -> new RuntimeException("Shift not found: " + shiftId));

        existing.setShiftDate(updatedShift.getShiftDate());
        existing.setStartTime(updatedShift.getStartTime());
        existing.setEndTime(updatedShift.getEndTime());
        existing.setShiftType(updatedShift.getShiftType());
        existing.setStatus(Shift.ShiftStatus.SCHEDULED);

        Shift saved = shiftRepository.save(existing);

        // Re-notify employee of updated shift
        notificationService.sendShiftNotification(
            saved.getEmployeeId(), saved.getEmployeeName(),
            saved.getShiftDate().toString(), saved.getShiftType().name()
        );
        return saved;
    }

    public List<Shift> getEmployeeSchedule(String employeeId) {
        return shiftRepository.findByEmployeeId(employeeId);
    }
}


// ─── SchedulingController.java ────────────────────────────────────────────────
package com.retailhub.scheduling.controller;

import com.retailhub.scheduling.model.Shift;
import com.retailhub.scheduling.service.SchedulingService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

@RestController
@RequestMapping("/api/scheduling")
@RequiredArgsConstructor
public class SchedulingController {

    private final SchedulingService schedulingService;

    // Associates can see schedule; managers can edit
    @GetMapping("/store/{storeId}/week")
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<List<Shift>> getWeeklySchedule(
            @PathVariable String storeId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate weekStart) {
        return ResponseEntity.ok(schedulingService.getWeeklySchedule(storeId, weekStart));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Shift> createShift(@RequestBody Shift shift) {
        return ResponseEntity.ok(schedulingService.createShift(shift));
    }

    @PutMapping("/{shiftId}")
    @PreAuthorize("hasAnyRole('DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<Shift> updateShift(@PathVariable Long shiftId,
                                              @RequestBody Shift shift) {
        return ResponseEntity.ok(schedulingService.updateShift(shiftId, shift));
    }

    @GetMapping("/employee/{employeeId}")
    @PreAuthorize("hasAnyRole('STORE_ASSOCIATE','DEPT_MANAGER','STORE_MANAGER','ADMIN')")
    public ResponseEntity<List<Shift>> getMySchedule(@PathVariable String employeeId) {
        return ResponseEntity.ok(schedulingService.getEmployeeSchedule(employeeId));
    }
}
