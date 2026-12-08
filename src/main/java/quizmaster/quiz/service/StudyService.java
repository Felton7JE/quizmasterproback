package quizmaster.quiz.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;
import quizmaster.quiz.dto.*;

import quizmaster.quiz.models.UserSavedQuestion;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.Predicate;

@Slf4j
@Service
public class StudyService {

    private static final int GROQ_MAX_CONTENT_CHARS = 7500;
    private static final int GEMINI_MAX_CONTENT_CHARS = 16000;
    private static final int DEFAULT_AI_MAX_OUTPUT_TOKENS = 12288;
    private static final long BATCH_TOTAL_DEADLINE_MS = 22_000L;
    private static final long OPENROUTER_MAX_WAIT_MS = 10_000L;
    private static final String PRIMARY_GEMINI_MODEL = "gemini-3.1-flash-lite-preview";
    private static final String SAFE_GEMINI_FALLBACK_MODEL = "gemini-flash-latest";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final RestTemplate restTemplate;
    private final quizmaster.quiz.repository.UserRepository userRepository;
    private final quizmaster.quiz.repository.UserSeasonProgressRepository userSeasonProgressRepository;
    private final quizmaster.quiz.repository.UserSavedQuestionRepository userSavedQuestionRepository;
    private final quizmaster.quiz.repository.StudyPlanRepository studyPlanRepository;
    private final quizmaster.quiz.repository.StudyPlanDayRepository studyPlanDayRepository;
    private final ExecutorService aiExecutor = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "study-ai-worker");
        thread.setDaemon(true);
        return thread;
    });

    @Value("${ai.provider:groq}")
    private String aiProvider;

    @Value("${ai.groq.api-key:}")
    private String groqApiKey;

    @Value("${ai.groq.model:openai/gpt-oss-120b}")
    private String groqModel;

    @Value("${ai.openrouter.api-key:}")
    private String openRouterApiKey;

    @Value("${ai.openrouter.model:openrouter/free}")
    private String openRouterModel;

    @Value("${ai.gemini.api-key:}")
    private String geminiApiKey;

    @Value("${ai.gemini.model:gemini-3.1-flash-lite-preview}")
    private String geminiModel;

    @Value("${ai.openai.api-key:}")
    private String openAiApiKey;

    @Value("${ai.openai.model:gpt-4o-mini}")
    private String openAiModel;

    // Cache em memória para quizzes compartilhados por código
    private final Map<String, StudyQuizResponse> quizStorage = new ConcurrentHashMap<>();

    // Rate Limiter Token Bucket para Gemini (Máx. 14 RPM)
    private final java.util.concurrent.atomic.AtomicInteger geminiTokens = new java.util.concurrent.atomic.AtomicInteger(14);
    private volatile long lastGeminiRefillTime = System.currentTimeMillis();

    @Autowired
    public StudyService(
            quizmaster.quiz.repository.UserRepository userRepository,
            quizmaster.quiz.repository.UserSeasonProgressRepository userSeasonProgressRepository,
            quizmaster.quiz.repository.UserSavedQuestionRepository userSavedQuestionRepository,
            quizmaster.quiz.repository.StudyPlanRepository studyPlanRepository,
            quizmaster.quiz.repository.StudyPlanDayRepository studyPlanDayRepository) {
        this(userRepository, userSeasonProgressRepository, userSavedQuestionRepository,
                studyPlanRepository, studyPlanDayRepository, createDefaultRestTemplate());
    }

    StudyService(
            quizmaster.quiz.repository.UserRepository userRepository,
            quizmaster.quiz.repository.UserSeasonProgressRepository userSeasonProgressRepository,
            quizmaster.quiz.repository.UserSavedQuestionRepository userSavedQuestionRepository,
            quizmaster.quiz.repository.StudyPlanRepository studyPlanRepository,
            quizmaster.quiz.repository.StudyPlanDayRepository studyPlanDayRepository,
            RestTemplate restTemplate) {
        this.userRepository = userRepository;
        this.userSeasonProgressRepository = userSeasonProgressRepository;
        this.userSavedQuestionRepository = userSavedQuestionRepository;
        this.studyPlanRepository = studyPlanRepository;
        this.studyPlanDayRepository = studyPlanDayRepository;
        this.restTemplate = restTemplate;
    }

    private static RestTemplate createDefaultRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(5000);
        factory.setReadTimeout(20000);
        return new RestTemplate(factory);
    }

    void configureAiSettingsForTest(
            String groqApiKey, String groqModel,
            String geminiApiKey, String geminiModel,
            String openRouterApiKey, String openRouterModel) {
        this.groqApiKey = groqApiKey;
        this.groqModel = groqModel;
        this.geminiApiKey = geminiApiKey;
        this.geminiModel = geminiModel;
        this.openRouterApiKey = openRouterApiKey;
        this.openRouterModel = openRouterModel;
    }

    private enum AiProviderType {
        GROQ,
        GEMINI,
        OPENROUTER
    }

    private static class UserAiAllowance {
        final quizmaster.quiz.models.User user;
        final boolean isVip;
        final boolean useAdTicket;

        UserAiAllowance(quizmaster.quiz.models.User user, boolean isVip, boolean useAdTicket) {
            this.user = user;
            this.isVip = isVip;
            this.useAdTicket = useAdTicket;
        }
    }

    /**
     * Extrai texto limpo de um arquivo PDF usando Apache PDFBox
     */
    public String extractTextFromPdf(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("O arquivo PDF enviado está vazio.");
        }

        try (InputStream is = file.getInputStream();
             PDDocument document = PDDocument.load(is)) {

            if (document.isEncrypted()) {
                throw new IllegalStateException("O arquivo PDF está protegido por senha e não pode ser lido.");
            }

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            String rawText = stripper.getText(document);

            if (rawText == null || rawText.trim().isEmpty()) {
                throw new IllegalStateException("Nenhum texto legível foi encontrado no PDF (pode ser uma imagem escaneada).");
            }

            // Limpeza e normalização do texto
            String cleanedText = rawText
                    .replaceAll("[\\r\\n]+", "\n")
                    .replaceAll("[ \\t]+", " ")
                    .trim();

            log.info("PDF processado com sucesso. Páginas: {}, Caracteres extraídos: {}", 
                    document.getNumberOfPages(), cleanedText.length());

            return cleanedText;

        } catch (Exception e) {
            log.error("Erro ao extrair texto do PDF: {}", e.getMessage(), e);
            throw new RuntimeException("Falha ao processar arquivo PDF: " + e.getMessage());
        }
    }

    /**
     * Adquire token do bucket para garantir no máximo 14 chamadas por minuto ao Gemini
     */
    private synchronized void acquireGeminiToken() {
        long now = System.currentTimeMillis();
        if (now - lastGeminiRefillTime > 60000) {
            geminiTokens.set(14);
            lastGeminiRefillTime = now;
        }
        while (geminiTokens.get() <= 0) {
            long waitMs = 60000 - (System.currentTimeMillis() - lastGeminiRefillTime);
            if (waitMs > 0) {
                try {
                    log.info("Rate limiter ativo para Gemini. Aguardando {} ms...", Math.min(waitMs + 100, 5000));
                    Thread.sleep(Math.min(waitMs + 100, 5000));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (System.currentTimeMillis() - lastGeminiRefillTime > 60000) {
                geminiTokens.set(14);
                lastGeminiRefillTime = System.currentTimeMillis();
            }
        }
        geminiTokens.decrementAndGet();
    }

    /**
     * Gera um Quiz de Estudo completo via IA real (Groq / Gemini / OpenRouter), sem cobrança em caso de falha.
     */
    public StudyQuizResponse generateQuiz(GenerateStudyQuizRequest request) {
        String rawContent = request.getContent() != null ? request.getContent().trim() : "";
        String topic = request.getTopic() != null && !request.getTopic().trim().isEmpty() ? request.getTopic().trim() : "Geral";
        String content = normalizeStudyContent(rawContent, topic);
        String title = request.getTitle() != null && !request.getTitle().trim().isEmpty() ? request.getTitle().trim() : "Quiz de Estudo: " + topic;
        int requestedQuestions = request.getQuestionCount() != null && request.getQuestionCount() > 0 ? request.getQuestionCount() : 10;
        int targetQuestions = Math.min(30, Math.max(1, requestedQuestions));
        String difficulty = request.getDifficulty() != null && !request.getDifficulty().trim().isEmpty()
                ? request.getDifficulty().trim().toUpperCase()
                : "MEDIO";

        // 1. Apenas valida elegibilidade ANTES de chamar a IA (não deduz cristais nem cota se a IA falhar)
        UserAiAllowance allowance = validateUserAiEligibility(request.getUserId());

        // 2. Geração real com cascata inteligente e divisão em lotes quando > 15 questões
        StudyQuizResponse finalResponse = generateQuizWithProviders(
                title, topic, content, targetQuestions, difficulty,
                request.getSourceFileName(), request.getSourceType());

        if (finalResponse == null || finalResponse.getQuestions() == null || finalResponse.getQuestions().isEmpty()) {
            throw new IllegalStateException(
                    "Não foi possível gerar o quiz com IA no momento. Tenta novamente em instantes. (Nenhum cristal foi cobrado.)");
        }

        // 3. Só após sucesso garantido da IA aplicamos consumo de cristais/ticket, cota diária e cooldown
        applyUserAiChargeAndUsage(allowance);

        if (allowance.isVip || allowance.useAdTicket) {
            finalResponse.setCrystalsCost(0);
        }

        saveQuizToStorage(finalResponse);
        return finalResponse;
    }

    /**
     * Evita que o texto placeholder enviado pelo app ("Estudo focado no tema: X") seja tratado como documento.
     */
    String normalizeStudyContent(String rawContent, String topic) {
        if (rawContent == null || rawContent.isEmpty()) {
            return "";
        }
        String lower = rawContent.toLowerCase(Locale.ROOT);
        if (lower.startsWith("estudo focado no tema:") && rawContent.length() <= topic.length() + 40) {
            return "";
        }
        return rawContent;
    }

    private UserAiAllowance validateUserAiEligibility(Long userId) {
        if (userId == null) {
            return new UserAiAllowance(null, false, false);
        }
        quizmaster.quiz.models.User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            return new UserAiAllowance(null, false, false);
        }

        boolean isVip = userSeasonProgressRepository.existsByUserIdAndSeason_ActiveTrueAndIsPremiumPassTrue(user.getId());
        java.time.LocalDate today = java.time.LocalDate.now();
        boolean isSameDay = user.getLastAiQuizDate() != null && user.getLastAiQuizDate().isEqual(today);
        int currentDailyCount = (isSameDay && user.getDailyAiQuizCount() != null) ? user.getDailyAiQuizCount() : 0;
        int maxDailyAllowed = isVip ? 10 : 5;

        if (currentDailyCount >= maxDailyAllowed) {
            throw new IllegalStateException("Limite diário de " + maxDailyAllowed + " quizzes atingido"
                    + (isVip ? " (Plano VIP)" : "") + ". Volte amanhã para novos quizzes!");
        }

        if (user.getLastAiQuizTimestamp() != null) {
            long secondsSinceLast = java.time.temporal.ChronoUnit.SECONDS.between(user.getLastAiQuizTimestamp(), LocalDateTime.now());
            long requiredCooldownSeconds = isVip ? (3 * 60) : (6 * 60);
            if (secondsSinceLast < requiredCooldownSeconds) {
                long remaining = requiredCooldownSeconds - secondsSinceLast;
                long min = remaining / 60;
                long sec = remaining % 60;
                String timeMsg = (min > 0 ? min + " min " : "") + sec + " seg";
                throw new IllegalStateException("Aguarde " + timeMsg + " para gerar outro quiz ("
                        + (isVip ? "Cooldown VIP de 3 min" : "Cooldown de 6 min") + ").");
            }
        }

        boolean useAdTicket = false;
        if (!isVip) {
            int tickets = user.getFreeAiQuizTickets() != null ? user.getFreeAiQuizTickets() : 0;
            int aiAdUsedToday = (user.getLastAiAdQuizDate() != null && user.getLastAiAdQuizDate().isEqual(today))
                    ? (user.getDailyAiAdQuizzesUsed() != null ? user.getDailyAiAdQuizzesUsed() : 0)
                    : 0;

            if (tickets > 0 && aiAdUsedToday < 2) {
                useAdTicket = true;
            } else {
                int currentCrystals = user.getCrystals() != null ? user.getCrystals() : 0;
                if (currentCrystals < 5) {
                    throw new IllegalStateException("Precisas de pelo menos 5 Cristais 🔮 (ou 2 anúncios premiados) para gerar este quiz com IA.");
                }
            }
        }

        return new UserAiAllowance(user, isVip, useAdTicket);
    }

    private void applyUserAiChargeAndUsage(UserAiAllowance allowance) {
        quizmaster.quiz.models.User user = allowance.user;
        if (user == null) {
            return;
        }

        java.time.LocalDate today = java.time.LocalDate.now();
        boolean isSameDay = user.getLastAiQuizDate() != null && user.getLastAiQuizDate().isEqual(today);
        int currentDailyCount = (isSameDay && user.getDailyAiQuizCount() != null) ? user.getDailyAiQuizCount() : 0;

        if (!allowance.isVip) {
            if (allowance.useAdTicket) {
                int tickets = user.getFreeAiQuizTickets() != null ? user.getFreeAiQuizTickets() : 0;
                int aiAdUsedToday = (user.getLastAiAdQuizDate() != null && user.getLastAiAdQuizDate().isEqual(today))
                        ? (user.getDailyAiAdQuizzesUsed() != null ? user.getDailyAiAdQuizzesUsed() : 0)
                        : 0;
                user.setFreeAiQuizTickets(Math.max(0, tickets - 1));
                user.setDailyAiAdQuizzesUsed(aiAdUsedToday + 1);
                user.setLastAiAdQuizDate(today);
            } else {
                int currentCrystals = user.getCrystals() != null ? user.getCrystals() : 0;
                user.setCrystals(Math.max(0, currentCrystals - 5));
            }
        }

        user.setDailyAiQuizCount(currentDailyCount + 1);
        user.setLastAiQuizDate(today);
        user.setLastAiQuizTimestamp(LocalDateTime.now());
        userRepository.save(user);
        log.info("Uso de IA confirmado e salvo para usuário ID {}. Quizzes hoje: {}", user.getId(), user.getDailyAiQuizCount());
    }

    private StudyQuizResponse generateQuizWithProviders(
            String title, String topic, String content, int targetQuestions,
            String difficulty, String sourceFileName, String sourceType) {
        int flashcardCount = targetQuestions <= 5 ? 5 : Math.min(12, targetQuestions);

        if (targetQuestions <= 15) {
            List<AiProviderType> order = resolveProviderOrder(content, false);
            return executeBatchWithCascade(order, title, topic, content, targetQuestions, flashcardCount,
                    true, null, difficulty, sourceFileName, sourceType);
        }

        int firstHalf = (targetQuestions + 1) / 2;
        int secondHalf = targetQuestions - firstHalf;
        int firstRequestCount = Math.min(16, firstHalf + 1);
        int secondRequestCount = Math.min(16, secondHalf + 1);
        List<AiProviderType> primaryOrder = resolveProviderOrder(content, false);
        List<AiProviderType> secondaryOrder = resolveProviderOrder(content, true);

        CompletableFuture<StudyQuizResponse> batch1Future = CompletableFuture.supplyAsync(
                () -> executeBatchWithCascade(primaryOrder, title, topic, content, firstRequestCount, flashcardCount,
                        true, "Foque nos conceitos fundamentais, definições principais e primeira metade do material.",
                        difficulty, sourceFileName, sourceType),
                aiExecutor);

        CompletableFuture<StudyQuizResponse> batch2Future = CompletableFuture.supplyAsync(
                () -> executeBatchWithCascade(secondaryOrder, title, topic, content, secondRequestCount, 0,
                        false, "Foque em aplicações práticas, comparações, detalhes avançados e segunda metade do material, evitando perguntas óbvias.",
                        difficulty, sourceFileName, sourceType),
                aiExecutor);

        StudyQuizResponse batch1 = null;
        StudyQuizResponse batch2 = null;
        try {
            batch1 = batch1Future.get(24, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Falha no lote 1 de geração paralela: {}", e.getMessage());
        }
        try {
            batch2 = batch2Future.get(24, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Falha no lote 2 de geração paralela: {}", e.getMessage());
        }

        return mergeQuizBatches(batch1, batch2, title, topic, targetQuestions, sourceFileName, sourceType);
    }

    private List<AiProviderType> resolveProviderOrder(String content, boolean preferAlternate) {
        boolean preferGeminiFirst = (content != null && content.length() > GROQ_MAX_CONTENT_CHARS && isValidKey(geminiApiKey));
        if (preferAlternate && isValidKey(geminiApiKey) && isValidKey(groqApiKey)) {
            preferGeminiFirst = !preferGeminiFirst;
        }
        List<AiProviderType> order = new ArrayList<>();
        if (preferGeminiFirst) {
            if (isValidKey(geminiApiKey)) order.add(AiProviderType.GEMINI);
            if (isValidKey(groqApiKey)) order.add(AiProviderType.GROQ);
        } else {
            if (isValidKey(groqApiKey)) order.add(AiProviderType.GROQ);
            if (isValidKey(geminiApiKey)) order.add(AiProviderType.GEMINI);
        }
        if (isValidKey(openRouterApiKey)) {
            order.add(AiProviderType.OPENROUTER);
        }
        return order;
    }

    private StudyQuizResponse executeBatchWithCascade(
            List<AiProviderType> order,
            String title, String topic, String content,
            int questionCount, int flashcardCount, boolean includeSummary, String focusNote,
            String difficulty, String sourceFileName, String sourceType) {
        long deadlineMs = System.currentTimeMillis() + BATCH_TOTAL_DEADLINE_MS;
        for (AiProviderType provider : order) {
            long remainingMs = deadlineMs - System.currentTimeMillis();
            if (remainingMs < 1500) {
                break;
            }
            long providerBudgetMs = provider == AiProviderType.OPENROUTER
                    ? Math.min(OPENROUTER_MAX_WAIT_MS, remainingMs)
                    : Math.min(18_000L, remainingMs);

            CompletableFuture<StudyQuizResponse> attempt = null;
            try {
                log.info("Gerando lote ({} questões, {} flashcards) via {} (orçamento {} ms)...",
                        questionCount, flashcardCount, provider, providerBudgetMs);
                attempt = CompletableFuture.supplyAsync(() -> invokeSingleProvider(
                        provider, title, topic, content, questionCount, flashcardCount,
                        includeSummary, focusNote, difficulty, sourceFileName, sourceType), aiExecutor);
                StudyQuizResponse response = attempt.get(providerBudgetMs, TimeUnit.MILLISECONDS);
                if (response != null && response.getQuestions() != null && !response.getQuestions().isEmpty()) {
                    return response;
                }
            } catch (TimeoutException te) {
                if (attempt != null) {
                    attempt.cancel(true);
                }
                log.warn("Timeout ({} ms) no provedor {} para lote de {} questões.", providerBudgetMs, provider, questionCount);
            } catch (ExecutionException ee) {
                log.warn("Falha no provedor {} para lote de {} questões: {}",
                        provider, questionCount, ee.getCause() != null ? ee.getCause().getMessage() : ee.getMessage());
            } catch (Exception e) {
                log.warn("Falha no provedor {} para lote de {} questões: {}", provider, questionCount, e.getMessage());
            }
        }
        return null;
    }

    private StudyQuizResponse invokeSingleProvider(
            AiProviderType provider,
            String title, String topic, String content,
            int questionCount, int flashcardCount, boolean includeSummary, String focusNote,
            String difficulty, String sourceFileName, String sourceType) {
        return switch (provider) {
            case GROQ -> {
                String excerpt = prepareContextExcerpt(content, GROQ_MAX_CONTENT_CHARS);
                String prompt = buildPrompt(title, topic, excerpt, questionCount, flashcardCount, includeSummary, focusNote, difficulty);
                String aiText = callOpenAiCompatibleText(
                        "https://api.groq.com/openai/v1/chat/completions",
                        groqApiKey, groqModel, prompt, DEFAULT_AI_MAX_OUTPUT_TOKENS, true);
                yield parseQuizJsonText(aiText, title, topic, sourceFileName, sourceType, difficulty, questionCount);
            }
            case GEMINI -> {
                String excerpt = prepareContextExcerpt(content, GEMINI_MAX_CONTENT_CHARS);
                String prompt = buildPrompt(title, topic, excerpt, questionCount, flashcardCount, includeSummary, focusNote, difficulty);
                yield callGeminiForQuiz(resolveGeminiModel(), prompt, title, topic, sourceFileName, sourceType, difficulty, questionCount);
            }
            case OPENROUTER -> {
                String excerpt = prepareContextExcerpt(content, GROQ_MAX_CONTENT_CHARS);
                String prompt = buildPrompt(title, topic, excerpt, questionCount, flashcardCount, includeSummary, focusNote, difficulty);
                String aiText = callOpenAiCompatibleText(
                        "https://openrouter.ai/api/v1/chat/completions",
                        openRouterApiKey, openRouterModel, prompt, DEFAULT_AI_MAX_OUTPUT_TOKENS, false);
                yield parseQuizJsonText(aiText, title, topic, sourceFileName, sourceType, difficulty, questionCount);
            }
        };
    }

    private StudyQuizResponse mergeQuizBatches(
            StudyQuizResponse primary,
            StudyQuizResponse secondary,
            String title,
            String topic,
            int targetQuestions,
            String sourceFileName,
            String sourceType) {
        if (primary == null && secondary == null) {
            return null;
        }
        if (secondary == null) {
            return primary;
        }
        if (primary == null) {
            return secondary;
        }

        List<StudyQuestionDto> mergedQuestions = new ArrayList<>();
        Set<String> seenQuestions = new HashSet<>();
        addUniqueQuestions(primary.getQuestions(), mergedQuestions, seenQuestions, targetQuestions);
        addUniqueQuestions(secondary.getQuestions(), mergedQuestions, seenQuestions, targetQuestions);

        for (int i = 0; i < mergedQuestions.size(); i++) {
            mergedQuestions.get(i).setId("sq_" + (i + 1));
        }

        List<FlashcardDto> flashcards = (primary.getFlashcards() != null && !primary.getFlashcards().isEmpty())
                ? primary.getFlashcards()
                : secondary.getFlashcards();
        List<String> summaryBullets = (primary.getSummaryBullets() != null && !primary.getSummaryBullets().isEmpty())
                ? primary.getSummaryBullets()
                : secondary.getSummaryBullets();

        return StudyQuizResponse.builder()
                .id(primary.getId())
                .title(primary.getTitle() != null && !primary.getTitle().isBlank() ? primary.getTitle() : title)
                .description(primary.getDescription())
                .sourceType(sourceType != null ? sourceType : (sourceFileName != null ? "PDF" : "TEXT"))
                .sourceFileName(sourceFileName)
                .createdAt(LocalDateTime.now())
                .questionCount(mergedQuestions.size())
                .crystalsCost(5)
                .questions(mergedQuestions)
                .flashcards(flashcards != null ? flashcards : new ArrayList<>())
                .summaryBullets(summaryBullets != null ? summaryBullets : new ArrayList<>())
                .isShared(true)
                .shareCode(primary.getShareCode())
                .build();
    }

    private void addUniqueQuestions(
            List<StudyQuestionDto> source,
            List<StudyQuestionDto> target,
            Set<String> seen,
            int limit) {
        if (source == null) {
            return;
        }
        for (StudyQuestionDto q : source) {
            if (target.size() >= limit) {
                break;
            }
            if (q == null || q.getQuestionText() == null) {
                continue;
            }
            String normalized = q.getQuestionText().trim().toLowerCase(Locale.ROOT);
            if (seen.add(normalized)) {
                target.add(q);
            }
        }
    }

    /**
     * Extrai trechos balanceados (início, meio e fim) quando o documento excede o orçamento de tokens do provedor.
     */
    String prepareContextExcerpt(String content, int maxChars) {
        if (content == null || content.isEmpty() || content.length() <= maxChars) {
            return content != null ? content : "";
        }
        int separatorOverhead = 64;
        int usable = Math.max(300, maxChars - separatorOverhead);
        int startLen = (int) (usable * 0.40);
        int midLen = (int) (usable * 0.30);
        int endLen = usable - startLen - midLen;

        String startPart = content.substring(0, Math.min(startLen, content.length())).trim();
        int midStart = Math.max(0, (content.length() / 2) - (midLen / 2));
        int midEnd = Math.min(content.length(), midStart + midLen);
        String midPart = content.substring(midStart, midEnd).trim();
        String endPart = content.substring(Math.max(0, content.length() - endLen)).trim();

        return startPart + "\n\n[... trecho intermediário ...]\n\n" + midPart + "\n\n[... trecho final ...]\n\n" + endPart;
    }

    String resolveGeminiModel() {
        if (geminiModel == null || geminiModel.isBlank()) {
            return PRIMARY_GEMINI_MODEL;
        }
        String trimmed = geminiModel.trim();
        if ("gemini-2.5-flash".equalsIgnoreCase(trimmed) || "gemini-2.5-flash-lite".equalsIgnoreCase(trimmed)) {
            return PRIMARY_GEMINI_MODEL;
        }
        return trimmed;
    }

    /**
     * Busca quiz compartilhado por código (ex: STUDY-12345)
     */
    public StudyQuizResponse getSharedQuiz(String shareCode) {
        if (shareCode == null || shareCode.trim().isEmpty()) {
            return null;
        }
        String cleanCode = shareCode.trim().toUpperCase();
        return quizStorage.get(cleanCode);
    }

    /**
     * Salva um quiz no repositório / cache
     */
    public void saveQuizToStorage(StudyQuizResponse quiz) {
        if (quiz == null) return;
        if (quiz.getShareCode() != null) {
            quizStorage.put(quiz.getShareCode().toUpperCase(), quiz);
        }
        if (quiz.getId() != null) {
            quizStorage.put(quiz.getId(), quiz);
        }
    }

    private boolean isValidKey(String key) {
        return key != null && !key.trim().isEmpty() && !key.equalsIgnoreCase("SUA_CHAVE_AQUI");
    }

    // ─────────────────────────────────────────────────────────────────────────
    // INTEGRAÇÃO OPENAI-COMPATIBLE (GROQ / OPENROUTER)
    // ─────────────────────────────────────────────────────────────────────────

    private String callOpenAiCompatibleText(String url, String apiKey, String model, String prompt) {
        return callOpenAiCompatibleText(url, apiKey, model, prompt, 4096, false);
    }

    private String callOpenAiCompatibleText(
            String url, String apiKey, String model, String prompt, int maxTokens, boolean jsonObjectMode) {
        Map<String, Object> requestBody = new LinkedHashMap<>();
        requestBody.put("model", model);
        requestBody.put("temperature", 0.3);
        if (url != null && url.contains("api.groq.com")) {
            requestBody.put("max_completion_tokens", maxTokens);
        } else {
            requestBody.put("max_tokens", maxTokens);
        }
        if (jsonObjectMode && (url == null || !url.contains("openrouter.ai"))) {
            requestBody.put("response_format", Map.of("type", "json_object"));
        }
        requestBody.put("messages", List.of(
                Map.of("role", "user", "content", prompt)
        ));

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey.trim());

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);

        if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
            try {
                JsonNode root = objectMapper.readTree(response.getBody());
                JsonNode firstChoice = root.path("choices").path(0);
                String finishReason = firstChoice.path("finish_reason").asText("");
                String text = firstChoice.path("message").path("content").asText("");
                if ("length".equalsIgnoreCase(finishReason)) {
                    throw new RuntimeException("Resposta truncada por limite de tokens (finish_reason=length) em " + model);
                }
                if (text != null && !text.isBlank()) {
                    return text;
                }
            } catch (RuntimeException re) {
                throw re;
            } catch (Exception e) {
                throw new RuntimeException("Erro ao ler resposta JSON da IA: " + e.getMessage(), e);
            }
        }
        throw new RuntimeException("Resposta inválida da IA (" + model + "): " + response.getStatusCode());
    }

    // ─────────────────────────────────────────────────────────────────────────
    // INTEGRAÇÃO COM GOOGLE GEMINI API
    // ─────────────────────────────────────────────────────────────────────────

    private StudyQuizResponse callGeminiForQuiz(
            String modelToUse, String prompt, String title, String topic,
            String sourceFileName, String sourceType, String difficulty, int questionCount) {
        try {
            return invokeGeminiModel(modelToUse, prompt, title, topic, sourceFileName, sourceType, difficulty, questionCount);
        } catch (HttpClientErrorException.NotFound notFoundEx) {
            if (!SAFE_GEMINI_FALLBACK_MODEL.equalsIgnoreCase(modelToUse)) {
                log.warn("Modelo Gemini '{}' retornou 404. Tentando automaticamente '{}'...", modelToUse, SAFE_GEMINI_FALLBACK_MODEL);
                return invokeGeminiModel(SAFE_GEMINI_FALLBACK_MODEL, prompt, title, topic, sourceFileName, sourceType, difficulty, questionCount);
            }
            throw notFoundEx;
        }
    }

    private StudyQuizResponse invokeGeminiModel(
            String modelToUse, String prompt, String title, String topic,
            String sourceFileName, String sourceType, String difficulty, int questionCount) {
        acquireGeminiToken();
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + modelToUse + ":generateContent?key=" + geminiApiKey.trim();

        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("temperature", 0.3);
        generationConfig.put("maxOutputTokens", 8192);
        generationConfig.put("responseMimeType", "application/json");
        if (modelToUse.contains("flash-latest") || modelToUse.contains("2.5")) {
            generationConfig.put("thinkingConfig", Map.of("thinkingBudget", 0));
        }

        Map<String, Object> requestBody = Map.of(
                "contents", List.of(
                        Map.of("parts", List.of(
                                Map.of("text", prompt)
                        ))
                ),
                "generationConfig", generationConfig
        );

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(requestBody, headers);
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);

        if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
            return parseGeminiResponse(response.getBody(), title, topic, sourceFileName, sourceType, difficulty, questionCount);
        }

        throw new RuntimeException("Resposta inválida do Gemini: " + response.getStatusCode());
    }

    private String buildPrompt(
            String title, String topic, String content, int questionCount, int flashcardCount,
            boolean includeSummary, String focusNote, String difficulty) {
        boolean hasDocument = content != null && !content.isBlank();
        String baseContext = hasDocument
                ? "DOCUMENTO / TEXTO BASE PARA ESTUDO (baseie-se estritamente neste conteúdo sem inventar fatos contraditórios):\n\"\"\"\n" + content + "\n\"\"\""
                : "TÓPICO / MATÉRIA DE ESTUDO: " + topic;

        String focusInstruction = (focusNote != null && !focusNote.isBlank())
                ? "FOCO ESPECÍFICO DESTE LOTE: " + focusNote + "\n"
                : "";

        String summarySection = includeSummary
                ? "  \"summaryBullets\": [\"ponto chave 1\", \"ponto chave 2\", \"ponto chave 3\", \"ponto chave 4\", \"ponto chave 5\"],\n"
                : "  \"summaryBullets\": [],\n";

        String flashcardsInstruction = flashcardCount > 0
                ? "e exatamente " + flashcardCount + " flashcards didáticos e objetivos "
                : "e um array \"flashcards\" vazio ([]) ";

        String flashcardsSchema = flashcardCount > 0
                ? "  \"flashcards\": [{\"front\": \"Pergunta direta ou conceito?\", \"back\": \"Explicação clara e um exemplo prático.\"}],\n"
                : "  \"flashcards\": [],\n";

        return "Você é um Professor Universitário Especialista e Tutor Pedagógico em Língua Portuguesa. "
                + "Crie exatamente " + questionCount + " perguntas de múltipla escolha "
                + flashcardsInstruction
                + "no nível " + difficulty + ".\n"
                + focusInstruction
                + "REGRAS DE QUALIDADE PEDAGÓGICA:\n"
                + "1. Responda SEMPRE em Português claro e rigoroso.\n"
                + "2. Gere alta diversidade de temas, sem repetir perguntas nem usar 'Todas/Nenhuma das anteriores'.\n"
                + "3. Cada pergunta deve ter exatamente 4 alternativas plausíveis, distintas e com tamanho equilibrado.\n"
                + "4. Varie a posição da resposta certa equilibradamente entre os índices 0, 1, 2 e 3.\n"
                + "5. No campo explanation, explique por que a correta está certa e por que as alternativas erradas falham.\n\n"
                + baseContext + "\n\n"
                + "REGRAS ESTRITAS DE FORMATAÇÃO JSON (responda APENAS com este JSON válido):\n"
                + "{\n"
                + "  \"title\": \"" + title.replace("\"", "'") + "\",\n"
                + summarySection
                + flashcardsSchema
                + "  \"questions\": [\n"
                + "    {\n"
                + "      \"questionText\": \"Enunciado claro e contextualizado?\",\n"
                + "      \"options\": [\"Opção 1\", \"Opção 2\", \"Opção 3\", \"Opção 4\"],\n"
                + "      \"correctAnswer\": 2,\n"
                + "      \"explanation\": \"Explicação pedagógica: o porquê da resposta correta e o erro das outras opções.\",\n"
                + "      \"hint\": \"Dica socrática de raciocínio sem entregar diretamente a letra.\",\n"
                + "      \"topic\": \"" + topic.replace("\"", "'") + "\",\n"
                + "      \"difficulty\": \"" + difficulty + "\"\n"
                + "    }\n"
                + "  ]\n"
                + "}\n"
                + "Importante: 'questions' deve ter exatamente " + questionCount + " itens válidos"
                + (flashcardCount > 0 ? " e 'flashcards' deve ter exatamente " + flashcardCount + " cartões." : ".")
                + " O campo correctAnswer deve ser um inteiro de 0 a 3.";
    }

    private StudyQuizResponse parseGeminiResponse(
            String rawJson, String defaultTitle, String topic, String sourceFileName, String sourceType, String difficulty, int targetCount) {
        try {
            JsonNode rootNode = objectMapper.readTree(rawJson);
            JsonNode candidates = rootNode.path("candidates");
            if (!candidates.isArray() || candidates.isEmpty()) {
                throw new RuntimeException("Nenhum candidato retornado pelo Gemini");
            }

            String finishReason = candidates.get(0).path("finishReason").asText("");
            if ("MAX_TOKENS".equalsIgnoreCase(finishReason)) {
                throw new RuntimeException("Resposta do Gemini truncada (MAX_TOKENS)");
            }

            JsonNode textNode = candidates.get(0).path("content").path("parts").get(0).path("text");
            return parseQuizJsonText(textNode.asText(), defaultTitle, topic, sourceFileName, sourceType, difficulty, targetCount);
        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            throw new RuntimeException("Erro ao fazer parse da resposta do Gemini: " + e.getMessage(), e);
        }
    }

    StudyQuizResponse parseQuizJsonText(
            String jsonText, String defaultTitle, String topic, String sourceFileName, String sourceType, int targetCount) {
        return parseQuizJsonText(jsonText, defaultTitle, topic, sourceFileName, sourceType, "MEDIO", targetCount);
    }

    StudyQuizResponse parseQuizJsonText(
            String jsonText, String defaultTitle, String topic, String sourceFileName, String sourceType, String defaultDifficulty, int targetCount) {
        try {
            String cleaned = extractJsonObjectPayload(jsonText);
            JsonNode parsedData = objectMapper.readTree(cleaned);

            String title = parsedData.path("title").asText("");
            if (title.isBlank()) {
                title = defaultTitle;
            }

            List<String> summaryBullets = new ArrayList<>();
            JsonNode bulletsNode = parsedData.path("summaryBullets");
            if (bulletsNode.isArray()) {
                for (JsonNode b : bulletsNode) {
                    String text = b.asText("").trim();
                    if (!text.isBlank()) {
                        summaryBullets.add(text);
                    }
                }
            }

            List<FlashcardDto> flashcards = new ArrayList<>();
            JsonNode flashcardsNode = parsedData.path("flashcards");
            if (flashcardsNode.isArray()) {
                int fId = 1;
                for (JsonNode fNode : flashcardsNode) {
                    String front = fNode.path("front").asText("").trim();
                    String back = fNode.path("back").asText("").trim();
                    if (!front.isBlank() && !back.isBlank()) {
                        flashcards.add(FlashcardDto.builder()
                                .id("fc_" + fId++)
                                .front(front)
                                .back(back)
                                .topic(topic)
                                .build());
                    }
                }
            }

            List<StudyQuestionDto> questions = new ArrayList<>();
            Set<String> seenQuestions = new HashSet<>();
            JsonNode questionsNode = parsedData.path("questions");
            Random shuffleRandom = new Random();

            if (questionsNode.isArray()) {
                int qId = 1;
                for (JsonNode qNode : questionsNode) {
                    if (targetCount > 0 && questions.size() >= targetCount) {
                        break;
                    }
                    String qText = qNode.path("questionText").asText("").trim();
                    if (qText.isBlank()) {
                        qText = qNode.path("question").asText("").trim();
                    }
                    if (qText.isBlank() || !seenQuestions.add(qText.toLowerCase(Locale.ROOT))) {
                        continue;
                    }

                    List<String> rawOptions = new ArrayList<>();
                    Set<String> seenOptions = new HashSet<>();
                    JsonNode optionsNode = qNode.path("options");
                    if (optionsNode.isArray()) {
                        for (JsonNode opt : optionsNode) {
                            String optText = opt.asText("").trim();
                            if (!optText.isBlank() && seenOptions.add(optText.toLowerCase(Locale.ROOT))) {
                                rawOptions.add(optText);
                            }
                        }
                    }

                    if (rawOptions.size() != 4) {
                        continue;
                    }

                    int rawCorrect = resolveCorrectAnswerIndex(qNode, rawOptions);
                    if (rawCorrect < 0 || rawCorrect >= rawOptions.size()) {
                        continue;
                    }

                    String correctText = rawOptions.get(rawCorrect);
                    List<String> shuffledOptions = new ArrayList<>(rawOptions);
                    Collections.shuffle(shuffledOptions, shuffleRandom);
                    int finalCorrect = shuffledOptions.indexOf(correctText);

                    String explanation = qNode.path("explanation").asText("").trim();
                    if (explanation.isBlank()) {
                        explanation = "A alternativa correta é \"" + correctText + "\" de acordo com o conteúdo estudado.";
                    }
                    String hint = qNode.path("hint").asText("").trim();
                    if (hint.isBlank()) {
                        hint = "Analisa os conceitos principais relacionados com " + topic + ".";
                    }

                    questions.add(StudyQuestionDto.builder()
                            .id("sq_" + qId++)
                            .questionText(qText)
                            .options(shuffledOptions)
                            .correctAnswer(finalCorrect)
                            .explanation(explanation)
                            .hint(hint)
                            .topic(qNode.path("topic").asText("").isBlank() ? topic : qNode.path("topic").asText())
                            .difficulty(qNode.path("difficulty").asText("").isBlank() ? defaultDifficulty : qNode.path("difficulty").asText())
                            .build());
                }
            }

            if (questions.isEmpty()) {
                throw new RuntimeException("IA não retornou questões válidas após validação.");
            }

            String quizId = "quiz_" + System.currentTimeMillis() + "_" + (new Random().nextInt(8999) + 1000);
            String shareCode = "STUDY-" + (new Random().nextInt(89999) + 10000);

            return StudyQuizResponse.builder()
                    .id(quizId)
                    .title(title)
                    .description("Gerado por Inteligência Artificial a partir de " + (sourceFileName != null ? sourceFileName : "material de estudo") + ".")
                    .sourceType(sourceType != null ? sourceType : (sourceFileName != null ? "PDF" : "TEXT"))
                    .sourceFileName(sourceFileName)
                    .createdAt(LocalDateTime.now())
                    .questionCount(questions.size())
                    .crystalsCost(5)
                    .questions(questions)
                    .flashcards(flashcards)
                    .summaryBullets(summaryBullets)
                    .isShared(true)
                    .shareCode(shareCode)
                    .build();

        } catch (RuntimeException re) {
            throw re;
        } catch (Exception e) {
            log.error("Erro ao analisar JSON retornado pela IA: {}", e.getMessage(), e);
            throw new RuntimeException("Falha na interpretação da resposta da IA: " + e.getMessage(), e);
        }
    }

    private String extractJsonObjectPayload(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return "";
        }
        String text = rawText.trim();
        if (text.contains("```json")) {
            text = text.substring(text.indexOf("```json") + 7);
            if (text.contains("```")) {
                text = text.substring(0, text.lastIndexOf("```"));
            }
        } else if (text.contains("```")) {
            text = text.substring(text.indexOf("```") + 3);
            if (text.contains("```")) {
                text = text.substring(0, text.lastIndexOf("```"));
            }
        }
        text = text.trim();
        int firstBrace = text.indexOf('{');
        int lastBrace = text.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return text.substring(firstBrace, lastBrace + 1);
        }
        return text;
    }

    private int resolveCorrectAnswerIndex(JsonNode qNode, List<String> options) {
        JsonNode ansNode = qNode.path("correctAnswer");
        if (ansNode.isMissingNode() || ansNode.isNull()) {
            return -1;
        }
        if (ansNode.isNumber()) {
            return ansNode.asInt(-1);
        }
        String text = ansNode.asText("").trim();
        if (text.isEmpty()) {
            return -1;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException ignored) {
            // tenta letra (A..D) ou correspondência com o texto da opção
        }

        String letter = text.replace(")", "").replace(".", "").trim().toUpperCase(Locale.ROOT);
        switch (letter) {
            case "A": return 0;
            case "B": return 1;
            case "C": return 2;
            case "D": return 3;
            default: break;
        }

        for (int i = 0; i < options.size(); i++) {
            if (options.get(i).equalsIgnoreCase(text)) {
                return i;
            }
        }
        return -1;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // GESTÃO DE DÚVIDAS / CADERNO DE ERROS
    // ─────────────────────────────────────────────────────────────────────────

    public SavedQuestionResponse saveDoubt(SavedQuestionRequest request) {
        if (request.getUserId() == null || request.getQuestionText() == null) {
            throw new IllegalArgumentException("Dados inválidos para guardar dúvida.");
        }

        quizmaster.quiz.models.User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado."));

        if (userSavedQuestionRepository.existsByUserIdAndQuestionText(user.getId(), request.getQuestionText())) {
            throw new IllegalStateException("Esta pergunta já está guardada no seu Caderno de Dúvidas.");
        }

        String optionsJson = "[]";
        try {
            if (request.getOptions() != null) {
                optionsJson = objectMapper.writeValueAsString(request.getOptions());
            }
        } catch (Exception e) {
            log.warn("Erro ao converter opções para JSON", e);
        }

        UserSavedQuestion saved = UserSavedQuestion.builder()
                .user(user)
                .questionText(request.getQuestionText())
                .optionsJson(optionsJson)
                .correctAnswer(request.getCorrectAnswer() != null ? request.getCorrectAnswer() : 0)
                .explanation(request.getExplanation())
                .topic(request.getTopic() != null ? request.getTopic() : "Geral")
                .difficulty(request.getDifficulty() != null ? request.getDifficulty() : "MEDIO")
                .build();

        saved = userSavedQuestionRepository.save(saved);
        return mapToSavedQuestionResponse(saved);
    }

    public List<SavedQuestionResponse> getDoubts(Long userId) {
        return userSavedQuestionRepository.findByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(this::mapToSavedQuestionResponse)
                .toList();
    }

    public void deleteDoubt(Long userId, Long doubtId) {
        UserSavedQuestion doubt = userSavedQuestionRepository.findByIdAndUserId(doubtId, userId)
                .orElseThrow(() -> new IllegalArgumentException("Dúvida não encontrada ou não pertence ao usuário."));
        userSavedQuestionRepository.delete(doubt);
    }

    private SavedQuestionResponse mapToSavedQuestionResponse(UserSavedQuestion entity) {
        List<String> options = new ArrayList<>();
        try {
            if (entity.getOptionsJson() != null && !entity.getOptionsJson().equals("[]")) {
                options = objectMapper.readValue(entity.getOptionsJson(), objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
            }
        } catch (Exception e) {
            log.warn("Erro ao ler JSON de opções: {}", e.getMessage());
        }

        return SavedQuestionResponse.builder()
                .id(entity.getId())
                .questionText(entity.getQuestionText())
                .options(options)
                .correctAnswer(entity.getCorrectAnswer())
                .explanation(entity.getExplanation())
                .topic(entity.getTopic())
                .difficulty(entity.getDifficulty())
                .createdAt(entity.getCreatedAt())
                .build();
    }

    public StudyPlanDto generateStudyPlan(CreateStudyPlanRequest request) {
        if (request == null || request.getUserId() == null) {
            throw new IllegalArgumentException("Utilizador obrigatório para criar plano de estudo.");
        }
        String topic = request.getTopic() != null ? request.getTopic().trim() : "";
        if (topic.isEmpty()) {
            throw new IllegalArgumentException("O tópico do plano de estudo é obrigatório.");
        }

        quizmaster.quiz.models.User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new IllegalArgumentException("Usuário não encontrado."));

        int days = request.getDurationDays() > 0 ? request.getDurationDays() : 5;
        if (days > 30) days = 30;

        String objective = request.getObjective() != null ? request.getObjective().trim() : "";
        String prompt = buildStudyPlanPrompt(topic, days, objective);

        List<StudyPlanDayDto> planDays = executeStudyPlanWithCascade(prompt, days);
        if (planDays.isEmpty()) {
            throw new IllegalStateException(
                    "Não foi possível gerar o plano de estudo com IA no momento. Tenta novamente em instantes.");
        }

        quizmaster.quiz.models.StudyPlan plan = quizmaster.quiz.models.StudyPlan.builder()
                .user(user)
                .topic(topic)
                .durationDays(days)
                .objective(objective)
                .progressPercentage(0)
                .createdAt(LocalDateTime.now())
                .build();

        quizmaster.quiz.models.StudyPlan savedPlan = studyPlanRepository.save(plan);

        for (StudyPlanDayDto dto : planDays) {
            quizmaster.quiz.models.StudyPlanDay day = quizmaster.quiz.models.StudyPlanDay.builder()
                    .studyPlan(savedPlan)
                    .dayNumber(dto.getDayNumber())
                    .title(dto.getTitle())
                    .description(dto.getDescription())
                    .isCompleted(false)
                    .build();
            studyPlanDayRepository.save(day);
            dto.setId(day.getId());
            dto.setIsCompleted(false);
        }

        StudyPlanDto result = new StudyPlanDto();
        result.setId(savedPlan.getId());
        result.setTopic(savedPlan.getTopic());
        result.setDurationDays(savedPlan.getDurationDays());
        result.setObjective(savedPlan.getObjective());
        result.setProgressPercentage(savedPlan.getProgressPercentage());
        result.setCreatedAt(savedPlan.getCreatedAt());
        result.setDays(planDays);

        return result;
    }

    String buildStudyPlanPrompt(String topic, int days, String objective) {
        String objectiveClause = (objective != null && !objective.isBlank())
                ? "Objetivo principal do estudante: \"" + objective + "\".\n"
                : "";
        return "Você é um Mentor Pedagógico Especialista. Crie um roteiro progressivo de estudo em Língua Portuguesa para o tema: \"" + topic + "\".\n"
                + objectiveClause
                + "O plano deve ter exatamente " + days + " dias, evoluindo dos fundamentos até revisão e prática avançada.\n"
                + "Responda APENAS em Português e EXCLUSIVAMENTE com um JSON válido no formato:\n"
                + "{\n"
                + "  \"days\": [\n"
                + "    {\"dayNumber\": 1, \"title\": \"Título curto e prático do dia\", \"description\": \"O que estudar, conceitos-chave e exercício recomendado.\"}\n"
                + "  ]\n"
                + "}";
    }

    private List<StudyPlanDayDto> executeStudyPlanWithCascade(String prompt, int expectedDays) {
        List<StudyPlanDayDto> parsed = executeJsonTaskWithCascade(
                "StudyPlan",
                prompt,
                4096,
                rawText -> parseStudyPlanDaysJson(rawText, expectedDays),
                list -> list != null && !list.isEmpty());
        return parsed != null ? parsed : List.of();
    }

    private <T> T executeJsonTaskWithCascade(
            String taskLabel,
            String prompt,
            int maxTokens,
            Function<String, T> parser,
            Predicate<T> validator) {
        List<AiProviderType> order = resolveProviderOrder("", false);
        long deadlineMs = System.currentTimeMillis() + BATCH_TOTAL_DEADLINE_MS;

        for (AiProviderType provider : order) {
            long remainingMs = deadlineMs - System.currentTimeMillis();
            if (remainingMs < 1500) {
                break;
            }
            long budgetMs = provider == AiProviderType.OPENROUTER
                    ? Math.min(OPENROUTER_MAX_WAIT_MS, remainingMs)
                    : Math.min(18_000L, remainingMs);

            CompletableFuture<T> attempt = null;
            try {
                attempt = CompletableFuture.supplyAsync(() -> {
                    String rawText = switch (provider) {
                        case GROQ -> callOpenAiCompatibleText(
                                "https://api.groq.com/openai/v1/chat/completions",
                                groqApiKey, groqModel, prompt, maxTokens, true);
                        case GEMINI -> invokeGeminiRawText(resolveGeminiModel(), prompt);
                        case OPENROUTER -> callOpenAiCompatibleText(
                                "https://openrouter.ai/api/v1/chat/completions",
                                openRouterApiKey, openRouterModel, prompt, maxTokens, false);
                    };
                    return parser.apply(rawText);
                }, aiExecutor);
                T result = attempt.get(budgetMs, TimeUnit.MILLISECONDS);
                if (result != null && validator.test(result)) {
                    return result;
                }
            } catch (TimeoutException te) {
                if (attempt != null) {
                    attempt.cancel(true);
                }
                log.warn("Timeout ao executar {} via {} ({} ms)", taskLabel, provider, budgetMs);
            } catch (Exception e) {
                log.warn("Falha ao executar {} via {}: {}", taskLabel, provider, e.getMessage());
            }
        }
        return null;
    }

    private String invokeGeminiRawText(String modelToUse, String prompt) {
        try {
            return requestGeminiText(modelToUse, prompt);
        } catch (HttpClientErrorException.NotFound notFoundEx) {
            if (!SAFE_GEMINI_FALLBACK_MODEL.equalsIgnoreCase(modelToUse)) {
                return requestGeminiText(SAFE_GEMINI_FALLBACK_MODEL, prompt);
            }
            throw notFoundEx;
        }
    }

    private String requestGeminiText(String modelToUse, String prompt) {
        acquireGeminiToken();
        String url = "https://generativelanguage.googleapis.com/v1beta/models/" + modelToUse + ":generateContent?key=" + geminiApiKey.trim();
        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("temperature", 0.3);
        generationConfig.put("maxOutputTokens", 4096);
        generationConfig.put("responseMimeType", "application/json");
        if (modelToUse.contains("flash-latest") || modelToUse.contains("2.5")) {
            generationConfig.put("thinkingConfig", Map.of("thinkingBudget", 0));
        }
        Map<String, Object> body = Map.of(
                "contents", List.of(Map.of("parts", List.of(Map.of("text", prompt)))),
                "generationConfig", generationConfig
        );
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
        if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
            try {
                JsonNode root = objectMapper.readTree(response.getBody());
                return root.path("candidates").path(0).path("content").path("parts").path(0).path("text").asText("");
            } catch (Exception e) {
                throw new RuntimeException("Erro ao ler resposta JSON do Gemini: " + e.getMessage(), e);
            }
        }
        throw new RuntimeException("Resposta inválida do Gemini: " + response.getStatusCode());
    }

    List<StudyPlanDayDto> parseStudyPlanDaysJson(String rawText, int expectedDays) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }
        try {
            String trimmed = rawText.trim();
            if (trimmed.contains("```json")) {
                trimmed = trimmed.substring(trimmed.indexOf("```json") + 7);
                if (trimmed.contains("```")) {
                    trimmed = trimmed.substring(0, trimmed.lastIndexOf("```"));
                }
            } else if (trimmed.contains("```")) {
                trimmed = trimmed.substring(trimmed.indexOf("```") + 3);
                if (trimmed.contains("```")) {
                    trimmed = trimmed.substring(0, trimmed.lastIndexOf("```"));
                }
            }
            trimmed = trimmed.trim();

            JsonNode root = objectMapper.readTree(trimmed);
            JsonNode daysNode = root.isArray() ? root : root.path("days");
            if (!daysNode.isArray()) {
                return List.of();
            }

            List<StudyPlanDayDto> days = new ArrayList<>();
            int nextDay = 1;
            for (JsonNode node : daysNode) {
                if (days.size() >= expectedDays) {
                    break;
                }
                String title = node.path("title").asText("").trim();
                String desc = node.path("description").asText("").trim();
                if (title.isBlank() || desc.isBlank()) {
                    continue;
                }
                int dayNum = node.path("dayNumber").asInt(nextDay);
                if (dayNum <= 0) {
                    dayNum = nextDay;
                }
                StudyPlanDayDto dto = new StudyPlanDayDto();
                dto.setDayNumber(dayNum);
                dto.setTitle(title);
                dto.setDescription(desc);
                days.add(dto);
                nextDay++;
            }
            return days;
        } catch (Exception e) {
            log.warn("Erro ao interpretar JSON do StudyPlan: {}", e.getMessage());
            return List.of();
        }
    }

    public List<StudyPlanDto> getUserStudyPlans(Long userId) {
        List<quizmaster.quiz.models.StudyPlan> plans = studyPlanRepository.findByUserIdOrderByCreatedAtDesc(userId);
        List<StudyPlanDto> result = new ArrayList<>();
        for (quizmaster.quiz.models.StudyPlan plan : plans) {
            StudyPlanDto dto = new StudyPlanDto();
            dto.setId(plan.getId());
            dto.setTopic(plan.getTopic());
            dto.setDurationDays(plan.getDurationDays());
            dto.setObjective(plan.getObjective());
            dto.setProgressPercentage(plan.getProgressPercentage());
            dto.setCreatedAt(plan.getCreatedAt());
            result.add(dto);
        }
        return result;
    }

    public StudyPlanDto getStudyPlanDetails(Long planId) {
        quizmaster.quiz.models.StudyPlan plan = studyPlanRepository.findById(planId)
                .orElseThrow(() -> new IllegalArgumentException("Study plan not found"));
        
        List<quizmaster.quiz.models.StudyPlanDay> days = studyPlanDayRepository.findByStudyPlanIdOrderByDayNumberAsc(planId);
        List<StudyPlanDayDto> daysDto = new ArrayList<>();
        
        int completedCount = 0;
        for (quizmaster.quiz.models.StudyPlanDay day : days) {
            StudyPlanDayDto dto = new StudyPlanDayDto();
            dto.setId(day.getId());
            dto.setDayNumber(day.getDayNumber());
            dto.setTitle(day.getTitle());
            dto.setDescription(day.getDescription());
            dto.setIsCompleted(day.getIsCompleted());
            if (Boolean.TRUE.equals(day.getIsCompleted())) {
                completedCount++;
            }
            daysDto.add(dto);
        }
        
        int progress = days.isEmpty() ? 0 : (int) Math.round((double) completedCount / days.size() * 100);
        if (progress != (plan.getProgressPercentage() != null ? plan.getProgressPercentage() : 0)) {
            plan.setProgressPercentage(progress);
            studyPlanRepository.save(plan);
        }

        StudyPlanDto result = new StudyPlanDto();
        result.setId(plan.getId());
        result.setTopic(plan.getTopic());
        result.setDurationDays(plan.getDurationDays());
        result.setObjective(plan.getObjective());
        result.setProgressPercentage(progress);
        result.setCreatedAt(plan.getCreatedAt());
        result.setDays(daysDto);
        
        return result;
    }

    public StudyPlanDayDto markDayAsCompleted(Long dayId) {
        quizmaster.quiz.models.StudyPlanDay day = studyPlanDayRepository.findById(dayId)
                .orElseThrow(() -> new IllegalArgumentException("Study plan day not found"));
        day.setIsCompleted(true);
        studyPlanDayRepository.save(day);
        
        StudyPlanDayDto dto = new StudyPlanDayDto();
        dto.setId(day.getId());
        dto.setDayNumber(day.getDayNumber());
        dto.setTitle(day.getTitle());
        dto.setDescription(day.getDescription());
        dto.setIsCompleted(day.getIsCompleted());
        return dto;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // TUTOR IA SOCRÁTICO (APRENDIZADO GUIADO ESTILO GOOGLE LEARNLM)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Responde a dúvidas do aluno em modo pedagógico guiado (Socrático, Simples, Exemplo ou Desafio).
     */
    public StudyTutorChatResponse askTutor(StudyTutorChatRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Pedido ao Tutor IA inválido.");
        }
        String userMessage = request.getUserMessage() != null ? request.getUserMessage().trim() : "";
        String contextText = request.getContextText() != null ? request.getContextText().trim() : "";
        if (userMessage.isEmpty() && contextText.isEmpty()) {
            throw new IllegalArgumentException("Escreve uma pergunta ou seleciona um conteúdo para estudar com o Tutor.");
        }

        String prompt = buildSocraticTutorPrompt(request);
        StudyTutorChatResponse response = executeJsonTaskWithCascade(
                "TutorChat",
                prompt,
                2048,
                this::parseTutorResponse,
                res -> res != null && res.getReply() != null && !res.getReply().isBlank());

        if (response == null || response.getReply() == null || response.getReply().isBlank()) {
            throw new IllegalStateException("O Tutor IA está temporariamente indisponível. Tenta novamente em instantes.");
        }
        return response;
    }

    String buildSocraticTutorPrompt(StudyTutorChatRequest request) {
        String topic = request.getTopic() != null && !request.getTopic().isBlank() ? request.getTopic().trim() : "Estudo Geral";
        String mode = request.getMode() != null ? request.getMode().trim().toUpperCase(Locale.ROOT) : "SOCRATIC";
        String contextExcerpt = prepareContextExcerpt(request.getContextText(), 4000);
        String userMessage = request.getUserMessage() != null && !request.getUserMessage().isBlank()
                ? request.getUserMessage().trim()
                : "Explica este conceito passo a passo e ajuda-me a compreender.";

        String modeDirective = switch (mode) {
            case "EXPLAIN_SIMPLE" -> "MODO SIMPLES: Explica como se fosse para um iniciante, usando linguagem direta, frases curtas e 1 analogia do dia a dia.";
            case "EXAMPLE" -> "MODO EXEMPLOS: Mostra 1 ou 2 exemplos práticos concretos aplicados à realidade, conectando-os ao conceito estudado.";
            case "QUIZ_ME" -> "MODO DESAFIO GUIADO: Propõe 1 mini-pergunta ou raciocínio prático sobre este tema para o aluno responder, dando apenas uma pista inicial sem entregar a solução.";
            default -> "MODO APRENDIZADO GUIADO (SOCRÁTICO): Atua como o Tutor LearnLM. Não despejes apenas definições longas: valida o raciocínio do aluno, esclarece o ponto principal com clareza em blocos curtos e termina com 1 pergunta-guia convidativa para consolidar o entendimento.";
        };

        StringBuilder historyBuilder = new StringBuilder();
        List<Map<String, String>> history = request.getHistory();
        if (history != null && !history.isEmpty()) {
            int start = Math.max(0, history.size() - 6);
            historyBuilder.append("HISTÓRICO RECENTE DA CONVERSA:\n");
            for (int i = start; i < history.size(); i++) {
                Map<String, String> msg = history.get(i);
                if (msg == null) continue;
                String role = "assistant".equalsIgnoreCase(msg.get("role")) ? "Tutor" : "Aluno";
                String content = msg.get("content") != null ? msg.get("content").trim() : "";
                if (!content.isEmpty()) {
                    historyBuilder.append(role).append(": ").append(content).append("\n");
                }
            }
            historyBuilder.append("\n");
        }

        String contextSection = !contextExcerpt.isBlank()
                ? "MATERIAL / QUESTÃO DE REFERÊNCIA:\n\"\"\"\n" + contextExcerpt + "\n\"\"\"\n\n"
                : "";

        return "Você é um Tutor Pedagógico Paciente em Língua Portuguesa (inspirado em Aprendizado Guiado / LearnLM).\n"
                + "TÓPICO: " + topic + "\n"
                + modeDirective + "\n\n"
                + contextSection
                + historyBuilder
                + "MENSAGEM ATUAL DO ALUNO: \"" + userMessage + "\"\n\n"
                + "Responda SEMPRE em Português com um JSON válido no formato exato:\n"
                + "{\n"
                + "  \"reply\": \"Resposta didática, clara e concisa (máx. ~160 palavras) guiando o raciocínio do aluno.\",\n"
                + "  \"followUpPrompts\": [\"Sugestão rápida 1 (ex: Dá um exemplo prático)\", \"Sugestão rápida 2 (ex: Explica mais simples)\", \"Sugestão rápida 3 (ex: Testa-me sobre isto)\"]\n"
                + "}";
    }

    StudyTutorChatResponse parseTutorResponse(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return null;
        }
        List<String> defaultFollowUps = List.of(
                "Explica de forma mais simples",
                "Dá um exemplo prático",
                "Faz-me uma pergunta-teste");
        try {
            String cleaned = extractJsonObjectPayload(rawText);
            JsonNode root = objectMapper.readTree(cleaned);
            String reply = root.path("reply").asText("").trim();
            if (reply.isBlank()) {
                return null;
            }
            List<String> followUps = new ArrayList<>();
            JsonNode promptsNode = root.path("followUpPrompts");
            if (promptsNode.isArray()) {
                for (JsonNode p : promptsNode) {
                    String s = p.asText("").trim();
                    if (!s.isBlank() && followUps.size() < 3) {
                        followUps.add(s);
                    }
                }
            }
            if (followUps.isEmpty()) {
                followUps = new ArrayList<>(defaultFollowUps);
            }
            return StudyTutorChatResponse.builder()
                    .reply(reply)
                    .followUpPrompts(followUps)
                    .build();
        } catch (Exception e) {
            return StudyTutorChatResponse.builder()
                    .reply(rawText.trim())
                    .followUpPrompts(new ArrayList<>(defaultFollowUps))
                    .build();
        }
    }
}
