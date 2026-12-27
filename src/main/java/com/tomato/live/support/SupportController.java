package com.tomato.live.support;

import com.tomato.live.security.UserPrincipal;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/support")
@Tag(name = "AI Support", description = "Grounded order support assistant backed by real tool calls")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    public record SupportAskRequest(
            String orderId,
            @NotBlank String question
    ) {}

    @PostMapping("/ask")
    @Operation(summary = "Ask where an order is or why it is late (grounded in real order data via tool calls)")
    public ResponseEntity<Map<String, Object>> ask(
            @Valid @RequestBody SupportAskRequest request,
            @AuthenticationPrincipal UserPrincipal principal
    ) {
        return ResponseEntity.ok(supportService.ask(request.orderId(), request.question(), principal));
    }
}
