package com.craftpilot.decision;

import static com.craftpilot.runtime.RuntimeDtos.MerchantDecisionRequest;
import static com.craftpilot.runtime.RuntimeDtos.MerchantDecisionView;

import jakarta.validation.Valid;
import java.security.Principal;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Merchant-facing decision confirmation (U1). Paths stay under {@code /api/v1/.../runtime/decisions} for
 * compatibility; the handler lives with the business service, not the Agent runtime.
 */
@RestController
@RequestMapping("/api/v1")
public class DecisionController {
    private final MerchantDecisionService decisions;

    public DecisionController(MerchantDecisionService decisions) {
        this.decisions = decisions;
    }

    @PostMapping("/merchants/{merchantId}/runtime/decisions/{decisionId}/decide")
    MerchantDecisionView decideMerchant(Principal principal, @PathVariable UUID merchantId,
                                        @PathVariable UUID decisionId,
                                        @Valid @RequestBody MerchantDecisionRequest request) {
        var view = decisions.decide(actor(principal), merchantId, decisionId, request.choice(),
                request.note(), request.expectedVersion());
        return new MerchantDecisionView(view.id(), view.status(), view.recommendation(), view.reportHash(),
                view.version());
    }

    private UUID actor(Principal principal) {
        return UUID.fromString(principal.getName());
    }
}
