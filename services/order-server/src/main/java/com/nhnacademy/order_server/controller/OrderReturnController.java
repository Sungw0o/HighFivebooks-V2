package com.nhnacademy.order_server.controller;

import com.nhnacademy.order_server.controller.swagger.OrderReturnControllerDocs;
import com.nhnacademy.order_server.dto.request.OrderReturnRequest;
import com.nhnacademy.order_server.dto.response.OrderReturnCheckResponse;
import com.nhnacademy.order_server.entity.enums.ReturnReason;
import com.nhnacademy.order_server.service.OrderReturnService;
import com.nhnacademy.order_server.service.OrderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
@RequiredArgsConstructor
public class OrderReturnController implements OrderReturnControllerDocs {

    private final OrderReturnService orderReturnService;
    private final OrderService orderService;

    @Override
    @GetMapping("/{orderId}/returns/eligibility")
    public ResponseEntity<OrderReturnCheckResponse> checkReturnEligibility(
            @PathVariable Long orderId,
            @RequestHeader("X-USER-ID") Long userId,
            @RequestParam(required = false) ReturnReason returnReason) {
        orderService.verifyOwner(orderId, userId);
        return ResponseEntity.ok(orderReturnService.checkReturnEligibility(orderId, returnReason));
    }

    @Override
    @PostMapping("/{orderId}/returns")
    public ResponseEntity<Void> requestReturn(
            @PathVariable Long orderId,
            @RequestHeader("X-USER-ID") Long userId,
            @Valid @RequestBody OrderReturnRequest request) {
        orderService.verifyOwner(orderId, userId);
        orderReturnService.requestReturn(orderId, request);
        return ResponseEntity.ok().build();
    }
}