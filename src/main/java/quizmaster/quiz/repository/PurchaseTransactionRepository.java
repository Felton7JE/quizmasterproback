package quizmaster.quiz.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import quizmaster.quiz.models.PurchaseTransaction;

import java.util.List;
import java.util.Optional;

public interface PurchaseTransactionRepository extends JpaRepository<PurchaseTransaction, Long> {
    boolean existsByPurchaseToken(String purchaseToken);
    Optional<PurchaseTransaction> findByPurchaseToken(String purchaseToken);
    List<PurchaseTransaction> findByUserIdOrderByCreatedAtDesc(Long userId);
}
