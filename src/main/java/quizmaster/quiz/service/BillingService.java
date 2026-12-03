package quizmaster.quiz.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import quizmaster.quiz.dto.GooglePurchaseVerifyRequest;
import quizmaster.quiz.dto.UserResponse;
import quizmaster.quiz.models.PurchaseTransaction;
import quizmaster.quiz.models.User;
import quizmaster.quiz.repository.PurchaseTransactionRepository;
import quizmaster.quiz.repository.UserRepository;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;

@Service
@RequiredArgsConstructor
public class BillingService {

    public record ProductDefinition(
            String productId,
            String title,
            String type, // CONSUMABLE or NON_CONSUMABLE
            int crystals,
            boolean grantsVip,
            String referencePrice
    ) {}

    public static final Map<String, ProductDefinition> CATALOG = Map.of(
            "crystals_20", new ProductDefinition("crystals_20", "Bolsa de Cristais", "CONSUMABLE", 20, false, "50 MT"),
            "crystals_70", new ProductDefinition("crystals_70", "Baú de Estudante", "CONSUMABLE", 70, false, "150 MT"),
            "crystals_185", new ProductDefinition("crystals_185", "Tesouro Mágico", "CONSUMABLE", 185, false, "300 MT"),
            "crystals_520", new ProductDefinition("crystals_520", "Cofre do Grão-Mestre", "CONSUMABLE", 520, false, "600 MT"),
            "vip_pass", new ProductDefinition("vip_pass", "Passe VIP Meu Quiz +", "NON_CONSUMABLE", 0, true, "250 MT")
    );

    private final PurchaseTransactionRepository purchaseRepository;
    private final UserRepository userRepository;
    private final UserService userService;
    private final SeasonService seasonService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${google.play.package.name:com.minequizz.app}")
    private String expectedPackageName;

    @Value("${google.play.service.account.json:}")
    private String serviceAccountJson;

    public List<ProductDefinition> getCatalog() {
        return List.of(
                CATALOG.get("crystals_20"),
                CATALOG.get("crystals_70"),
                CATALOG.get("crystals_185"),
                CATALOG.get("crystals_520"),
                CATALOG.get("vip_pass")
        );
    }

    @Transactional
    public Map<String, Object> verifyAndGrantGooglePurchase(GooglePurchaseVerifyRequest request) {
        if (request.getUserId() == null) {
            throw new IllegalArgumentException("userId é obrigatório.");
        }
        if (request.getProductId() == null || request.getProductId().isBlank()) {
            throw new IllegalArgumentException("productId é obrigatório.");
        }
        if (request.getPurchaseToken() == null || request.getPurchaseToken().isBlank()) {
            throw new IllegalArgumentException("purchaseToken é obrigatório.");
        }

        String productId = request.getProductId().trim();
        String purchaseToken = request.getPurchaseToken().trim();
        String packageName = (request.getPackageName() == null || request.getPackageName().isBlank())
                ? expectedPackageName
                : request.getPackageName().trim();

        if (!expectedPackageName.equals(packageName)) {
            throw new IllegalArgumentException("Package name inválido: " + packageName);
        }

        ProductDefinition product = CATALOG.get(productId);
        if (product == null) {
            throw new IllegalArgumentException("Produto desconhecido: " + productId);
        }

        User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new RuntimeException("Usuário não encontrado."));

        // Idempotência: evita creditar duas vezes o mesmo purchaseToken (ex.: retry ou restorePurchases)
        Optional<PurchaseTransaction> existingOpt = purchaseRepository.findByPurchaseToken(purchaseToken);
        if (existingOpt.isPresent()) {
            PurchaseTransaction existing = existingOpt.get();
            if (!existing.getUser().getId().equals(user.getId())) {
                throw new RuntimeException("Esta compra já foi vinculada a outra conta.");
            }
            if (product.grantsVip()) {
                seasonService.grantVipPassFromPurchase(user.getId());
            }
            UserResponse userResponse = userService.getUser(user.getId());
            Map<String, Object> res = new HashMap<>();
            res.put("success", true);
            res.put("alreadyProcessed", true);
            res.put("productId", product.productId());
            res.put("crystalsAwarded", existing.getCrystalsAwarded());
            res.put("vipGranted", existing.getVipGranted());
            res.put("message", product.grantsVip()
                    ? "Passe VIP restaurado com sucesso!"
                    : "Compra já processada anteriormente.");
            res.put("user", userResponse);
            return res;
        }

        boolean verifiedWithGoogle = false;
        String resolvedOrderId = request.getOrderId();

        if (serviceAccountJson != null && !serviceAccountJson.isBlank()) {
            JsonNode googleData = verifyWithGooglePlayApi(packageName, productId, purchaseToken);
            int purchaseState = googleData.path("purchaseState").asInt(-1);
            if (purchaseState != 0) { // 0 = Purchased, 1 = Canceled, 2 = Pending
                throw new RuntimeException("Compra não confirmada pela Google Play (purchaseState=" + purchaseState + ").");
            }
            if (googleData.has("orderId") && !googleData.get("orderId").asText().isBlank()) {
                resolvedOrderId = googleData.get("orderId").asText();
            }
            verifiedWithGoogle = true;
        } else {
            System.out.println("[BillingService] AVISO: GOOGLE_PLAY_SERVICE_ACCOUNT_JSON não configurado. " +
                    "Aceitando purchaseToken único para " + productId + " (configure a Service Account para validação criptográfica na Play API).");
        }

        // Conceder a recompensa autoritativa definida no servidor
        int crystalsAwarded = 0;
        boolean vipGranted = false;

        if (product.crystals() > 0) {
            int currentCrystals = user.getCrystals() != null ? user.getCrystals() : 0;
            user.setCrystals(currentCrystals + product.crystals());
            userRepository.save(user);
            crystalsAwarded = product.crystals();
        }

        if (product.grantsVip()) {
            seasonService.grantVipPassFromPurchase(user.getId());
            vipGranted = true;
        }

        PurchaseTransaction tx = new PurchaseTransaction();
        tx.setUser(user);
        tx.setProductId(product.productId());
        tx.setPurchaseToken(purchaseToken);
        tx.setOrderId(resolvedOrderId);
        tx.setPlatform("GOOGLE_PLAY");
        tx.setCrystalsAwarded(crystalsAwarded);
        tx.setVipGranted(vipGranted);
        tx.setVerifiedWithGoogle(verifiedWithGoogle);
        tx.setCreatedAt(LocalDateTime.now());
        purchaseRepository.save(tx);

        UserResponse updatedUser = userService.getUser(user.getId());

        Map<String, Object> result = new HashMap<>();
        result.put("success", true);
        result.put("alreadyProcessed", false);
        result.put("productId", product.productId());
        result.put("crystalsAwarded", crystalsAwarded);
        result.put("vipGranted", vipGranted);
        result.put("verifiedWithGoogle", verifiedWithGoogle);
        result.put("message", vipGranted
                ? "👑 Passe VIP ativado com sucesso!"
                : "🎉 +" + crystalsAwarded + " Cristais adicionados com sucesso!");
        result.put("user", updatedUser);
        return result;
    }

    public List<Map<String, Object>> getUserPurchaseHistory(Long userId) {
        return purchaseRepository.findByUserIdOrderByCreatedAtDesc(userId).stream().map(tx -> {
            Map<String, Object> map = new HashMap<>();
            map.put("id", tx.getId());
            map.put("productId", tx.getProductId());
            map.put("orderId", tx.getOrderId());
            map.put("platform", tx.getPlatform());
            map.put("crystalsAwarded", tx.getCrystalsAwarded());
            map.put("vipGranted", tx.getVipGranted());
            map.put("verifiedWithGoogle", tx.getVerifiedWithGoogle());
            map.put("createdAt", tx.getCreatedAt());
            return map;
        }).toList();
    }

    private JsonNode verifyWithGooglePlayApi(String packageName, String productId, String purchaseToken) {
        try {
            String rawJson = serviceAccountJson.trim();
            if (!rawJson.startsWith("{")) {
                rawJson = new String(Base64.getDecoder().decode(rawJson), StandardCharsets.UTF_8);
            }
            JsonNode saNode = objectMapper.readTree(rawJson);
            String clientEmail = saNode.get("client_email").asText();
            String privateKeyPem = saNode.get("private_key").asText();

            String accessToken = fetchGoogleOAuthAccessToken(clientEmail, privateKeyPem);

            String url = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications/"
                    + URLEncoder.encode(packageName, StandardCharsets.UTF_8)
                    + "/purchases/products/"
                    + URLEncoder.encode(productId, StandardCharsets.UTF_8)
                    + "/tokens/"
                    + URLEncoder.encode(purchaseToken, StandardCharsets.UTF_8);

            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

            HttpRequest httpRequest = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();

            HttpResponse<String> response = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new RuntimeException("Google Play API rejeitou a compra (HTTP " + response.statusCode() + "): " + response.body());
            }
            return objectMapper.readTree(response.body());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Erro ao validar compra na Google Play API: " + e.getMessage(), e);
        }
    }

    private String fetchGoogleOAuthAccessToken(String clientEmail, String privateKeyPem) throws Exception {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> header = Map.of("alg", "RS256", "typ", "JWT");
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", clientEmail);
        claims.put("scope", "https://www.googleapis.com/auth/androidpublisher");
        claims.put("aud", "https://oauth2.googleapis.com/token");
        claims.put("iat", now);
        claims.put("exp", now + 3600);

        Base64.Encoder urlEncoder = Base64.getUrlEncoder().withoutPadding();
        String headerEncoded = urlEncoder.encodeToString(objectMapper.writeValueAsBytes(header));
        String claimsEncoded = urlEncoder.encodeToString(objectMapper.writeValueAsBytes(claims));
        String signingInput = headerEncoded + "." + claimsEncoded;

        String cleanedPem = privateKeyPem
                .replace("-----BEGIN PRIVATE KEY-----", "")
                .replace("-----END PRIVATE KEY-----", "")
                .replaceAll("\\s+", "");
        byte[] keyBytes = Base64.getDecoder().decode(cleanedPem);
        PrivateKey privateKey = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(keyBytes));

        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(privateKey);
        signature.update(signingInput.getBytes(StandardCharsets.UTF_8));
        String jwtAssertion = signingInput + "." + urlEncoder.encodeToString(signature.sign());

        String formBody = "grant_type=" + URLEncoder.encode("urn:ietf:params:oauth:grant-type:jwt-bearer", StandardCharsets.UTF_8)
                + "&assertion=" + URLEncoder.encode(jwtAssertion, StandardCharsets.UTF_8);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        HttpRequest tokenReq = HttpRequest.newBuilder()
                .uri(URI.create("https://oauth2.googleapis.com/token"))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(formBody))
                .build();

        HttpResponse<String> tokenRes = client.send(tokenReq, HttpResponse.BodyHandlers.ofString());
        if (tokenRes.statusCode() < 200 || tokenRes.statusCode() >= 300) {
            throw new RuntimeException("Falha ao obter token OAuth da Google Play API: " + tokenRes.body());
        }
        JsonNode json = objectMapper.readTree(tokenRes.body());
        return json.get("access_token").asText();
    }
}
