package com.craftpilot.memory;

import static com.craftpilot.runtime.RuntimeDtos.MemoryEntryView;
import static com.craftpilot.runtime.RuntimeDtos.MemoryPublishRequest;

import java.security.Principal;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant-facing memory publish / revoke / search. Paths stay under {@code /api/v1/.../runtime/memory} for
 * compatibility; the handler lives with the business service, not the Agent runtime.
 */
@RestController
@RequestMapping("/api/v1")
public class MemoryController {
    private final MemoryService memory;

    public MemoryController(MemoryService memory) {
        this.memory = memory;
    }

    @PostMapping("/merchants/{merchantId}/runtime/memory/proposals/{proposalId}/publish")
    MemoryEntryView publishMemory(Principal principal, @PathVariable UUID merchantId,
                                  @PathVariable UUID proposalId,
                                  @RequestBody(required = false) MemoryPublishRequest request) {
        UUID approvalId = request == null ? null : request.approvalId();
        var view = memory.publish(actor(principal), merchantId, proposalId, approvalId);
        return new MemoryEntryView(view.id(), view.status(), view.version(), view.summary());
    }

    @PostMapping("/merchants/{merchantId}/runtime/memory/entries/{entryId}/revoke")
    MemoryEntryView revokeMemory(Principal principal, @PathVariable UUID merchantId,
                                 @PathVariable UUID entryId,
                                 @RequestParam long expectedVersion) {
        var view = memory.revoke(actor(principal), merchantId, entryId, expectedVersion);
        return new MemoryEntryView(view.id(), view.status(), view.version(), view.summary());
    }

    @GetMapping("/merchants/{merchantId}/runtime/memory")
    List<MemoryEntryView> searchMemory(Principal principal, @PathVariable UUID merchantId,
                                       @RequestParam String scopeType, @RequestParam String scopeKey) {
        return memory.searchActive(actor(principal), merchantId, scopeType, scopeKey).stream()
                .map(v -> new MemoryEntryView(v.id(), v.status(), v.version(), v.summary()))
                .toList();
    }

    private UUID actor(Principal principal) {
        return UUID.fromString(principal.getName());
    }
}
