package quizmaster.quiz.dto;

import lombok.Data;

@Data
public class GooglePurchaseVerifyRequest {
    private Long userId;
    private String productId;
    private String purchaseToken;
    private String orderId;
    private String packageName;
}
