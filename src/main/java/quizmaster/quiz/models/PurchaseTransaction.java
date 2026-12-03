package quizmaster.quiz.models;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
@Table(name = "purchase_transactions")
@Getter
@Setter
@NoArgsConstructor
public class PurchaseTransaction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(nullable = false, length = 100)
    private String productId;

    @Column(nullable = false, unique = true, length = 512)
    private String purchaseToken;

    @Column(length = 128)
    private String orderId;

    @Column(nullable = false, length = 32)
    private String platform = "GOOGLE_PLAY";

    @Column(nullable = false)
    private Integer crystalsAwarded = 0;

    @Column(nullable = false)
    private Boolean vipGranted = false;

    @Column(nullable = false)
    private Boolean verifiedWithGoogle = false;

    @Column(nullable = false)
    private LocalDateTime createdAt = LocalDateTime.now();
}
