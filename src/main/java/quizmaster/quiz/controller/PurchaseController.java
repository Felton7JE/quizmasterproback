package quizmaster.quiz.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import quizmaster.quiz.dto.GooglePurchaseVerifyRequest;
import quizmaster.quiz.service.BillingService;

import java.util.Map;

@RestController
@RequestMapping("/api/purchases")
@RequiredArgsConstructor
public class PurchaseController {

    private final BillingService billingService;

    @GetMapping("/products")
    public ResponseEntity<?> getProducts() {
        return ResponseEntity.ok(billingService.getCatalog());
    }

    @PostMapping("/google/verify")
    public ResponseEntity<?> verifyGooglePurchase(@RequestBody GooglePurchaseVerifyRequest request) {
        try {
            Map<String, Object> result = billingService.verifyAndGrantGooglePurchase(request);
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage()
            ));
        } catch (Exception e) {
            e.printStackTrace();
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage() != null ? e.getMessage() : "Erro ao processar compra."
            ));
        }
    }

    @GetMapping("/history/{userId}")
    public ResponseEntity<?> getHistory(@PathVariable Long userId) {
        return ResponseEntity.ok(billingService.getUserPurchaseHistory(userId));
    }
}
