package quizmaster.quiz.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.*;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import quizmaster.quiz.dto.CreateStudyPlanRequest;
import quizmaster.quiz.dto.GenerateStudyQuizRequest;
import quizmaster.quiz.dto.StudyPlanDto;
import quizmaster.quiz.dto.StudyQuestionDto;
import quizmaster.quiz.dto.StudyQuizResponse;
import quizmaster.quiz.dto.StudyTutorChatRequest;
import quizmaster.quiz.dto.StudyTutorChatResponse;
import quizmaster.quiz.models.StudyPlan;
import quizmaster.quiz.models.StudyPlanDay;
import quizmaster.quiz.models.User;
import quizmaster.quiz.repository.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StudyServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private UserSeasonProgressRepository userSeasonProgressRepository;
    @Mock private UserSavedQuestionRepository userSavedQuestionRepository;
    @Mock private StudyPlanRepository studyPlanRepository;
    @Mock private StudyPlanDayRepository studyPlanDayRepository;
    @Mock private RestTemplate restTemplate;

    private StudyService studyService;
    private User user;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        studyService = new StudyService(
                userRepository,
                userSeasonProgressRepository,
                userSavedQuestionRepository,
                studyPlanRepository,
                studyPlanDayRepository,
                restTemplate
        );
        studyService.configureAiSettingsForTest(
                "gsk_test_key", "openai/gpt-oss-120b",
                "AIza_test_key", "gemini-flash-latest",
                "sk_or_test_key", "openrouter/free"
        );

        user = new User();
        user.setId(42L);
        user.setUsername("estudante");
        user.setCrystals(100);
        user.setDailyAiQuizCount(0);
        user.setFreeAiQuizTickets(0);
    }

    @Test
    void testNormalizeContentAndBalancedExcerpt() {
        assertEquals("", studyService.normalizeStudyContent("Estudo focado no tema: Biologia Celular", "Biologia Celular"));

        String realContent = "Texto real de estudo sobre Biologia Celular com explicação longa.";
        assertEquals(realContent, studyService.normalizeStudyContent(realContent, "Biologia Celular"));

        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            huge.append("Paragrafo ").append(i).append(" sobre fotossintese e respiracao celular. ");
        }
        String excerpt = studyService.prepareContextExcerpt(huge.toString(), 7500);
        assertTrue(excerpt.length() <= 7500, "Excerpt should respect maxChars budget");
        assertTrue(excerpt.contains("Paragrafo 0"), "Should preserve beginning of document");
        assertTrue(excerpt.contains("[... trecho intermediário ...]"), "Should sample middle of document");
        assertTrue(excerpt.contains("[... trecho final ...]"), "Should preserve end of document");
    }

    @Test
    void testParseQuizJsonTextResolvesLettersAndTextAndDropsMalformed() {
        String rawAiPayload = """
                
                ```json
                {
                  "title": "Citologia Avançada",
                  "summaryBullets": ["Ponto A", "", "Ponto B"],
                  "flashcards": [
                    {"front": "O que é ATP?", "back": "Moeda energética celular."},
                    {"front": "", "back": "Inválido"}
                  ],
                  "questions": [
                    {
                      "questionText": "Onde ocorre a glicólise?",
                      "options": ["Citosol", "Núcleo", "Lisossomo", "Ribossomo"],
                      "correctAnswer": "A",
                      "explanation": "Ocorre no citosol antes de entrar na mitocôndria.",
                      "hint": "Fora das organelas."
                    },
                    {
                      "questionText": "Qual organela produz mais ATP?",
                      "options": ["Núcleo", "Mitocôndria", "Complexo de Golgi", "Peroxissomo"],
                      "correctAnswer": "Mitocôndria",
                      "explanation": "Responsável pela fosforilação oxidativa.",
                      "hint": "Usina de energia."
                    },
                    {
                      "questionText": "Questão quebrada sem 4 opções",
                      "options": ["Só A", "Só B"],
                      "correctAnswer": 0
                    }
                  ]
                }
                ```
                """;

        StudyQuizResponse parsed = studyService.parseQuizJsonText(
                rawAiPayload, "Fallback", "Biologia", null, "TEXT", "DIFICIL", 10);

        assertEquals("Citologia Avançada", parsed.getTitle());
        assertEquals(2, parsed.getSummaryBullets().size());
        assertEquals(1, parsed.getFlashcards().size());
        assertEquals(2, parsed.getQuestions().size());

        StudyQuestionDto q1 = parsed.getQuestions().get(0);
        assertEquals("Citosol", q1.getOptions().get(q1.getCorrectAnswer()));
        assertEquals("DIFICIL", q1.getDifficulty());

        StudyQuestionDto q2 = parsed.getQuestions().get(1);
        assertEquals("Mitocôndria", q2.getOptions().get(q2.getCorrectAnswer()));
    }

    @Test
    void testDeprecatedGeminiModelAutoUpgradesAndRetries404() throws Exception {
        studyService.configureAiSettingsForTest(
                "", "openai/gpt-oss-120b",
                "AIza_test_key", "gemini-2.5-flash",
                "", "openrouter/free"
        );
        assertEquals("gemini-3.1-flash-lite-preview", studyService.resolveGeminiModel());

        studyService.configureAiSettingsForTest(
                "", "openai/gpt-oss-120b",
                "AIza_test_key", "gemini-custom-deprecated",
                "", "openrouter/free"
        );

        String geminiSuccessJson = wrapGeminiResponse(buildAiQuizJson("Quiz Gemini", 3, 2, "q"));
        when(restTemplate.exchange(
                contains("gemini-custom-deprecated"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(
                        HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));
        when(restTemplate.exchange(
                contains("gemini-flash-latest"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(geminiSuccessJson));

        GenerateStudyQuizRequest req = GenerateStudyQuizRequest.builder()
                .title("Teste")
                .topic("Física")
                .questionCount(3)
                .difficulty("MEDIO")
                .build();

        StudyQuizResponse resp = studyService.generateQuiz(req);
        assertNotNull(resp);
        assertEquals(3, resp.getQuestions().size());
        verify(restTemplate, times(1)).exchange(contains("gemini-flash-latest"), eq(HttpMethod.POST), any(), eq(String.class));
    }

    @Test
    void testAllProvidersFailThrowsWithoutChargingCrystalsOrQuota() {
        when(userRepository.findById(42L)).thenReturn(Optional.of(user));
        when(userSeasonProgressRepository.existsByUserIdAndSeason_ActiveTrueAndIsPremiumPassTrue(42L)).thenReturn(false);
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new RestClientException("429 Too Many Requests"));

        GenerateStudyQuizRequest req = GenerateStudyQuizRequest.builder()
                .userId(42L)
                .title("História")
                .topic("História")
                .questionCount(10)
                .difficulty("MEDIO")
                .build();

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> studyService.generateQuiz(req));
        assertTrue(ex.getMessage().contains("Nenhum cristal foi cobrado"));
        assertEquals(100, user.getCrystals());
        assertEquals(0, user.getDailyAiQuizCount());
        verify(userRepository, never()).save(any());
    }

    @Test
    void testGroqLengthTruncationFallsBackToGeminiAndChargesOnce() throws Exception {
        when(userRepository.findById(42L)).thenReturn(Optional.of(user));
        when(userSeasonProgressRepository.existsByUserIdAndSeason_ActiveTrueAndIsPremiumPassTrue(42L)).thenReturn(false);

        String groqTruncated = """
                {"choices":[{"finish_reason":"length","message":{"content":"{\\"title\\":\\"Cortado\\""}}]}
                """;
        String geminiSuccess = wrapGeminiResponse(buildAiQuizJson("História Real", 5, 5, "gem"));

        when(restTemplate.exchange(
                contains("api.groq.com"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(groqTruncated));
        when(restTemplate.exchange(
                contains("generativelanguage.googleapis.com"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(geminiSuccess));

        GenerateStudyQuizRequest req = GenerateStudyQuizRequest.builder()
                .userId(42L)
                .title("História")
                .topic("História")
                .questionCount(5)
                .difficulty("MEDIO")
                .build();

        StudyQuizResponse resp = studyService.generateQuiz(req);
        assertEquals(5, resp.getQuestions().size());
        assertEquals(95, user.getCrystals());
        assertEquals(1, user.getDailyAiQuizCount());
        verify(userRepository, times(1)).save(user);

        ArgumentCaptor<HttpEntity> groqReqCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate).exchange(contains("api.groq.com"), eq(HttpMethod.POST), groqReqCaptor.capture(), eq(String.class));
        Map<?, ?> body = (Map<?, ?>) groqReqCaptor.getValue().getBody();
        assertNotNull(body.get("max_completion_tokens"));
        assertNotNull(body.get("response_format"));
    }

    @Test
    void testLargeQuiz30QuestionsSplitsIntoTwoBatchesAndMerges() throws Exception {
        String groqBatch = wrapOpenAiResponse(buildAiQuizJson("Biologia 30Q", 15, 12, "lote1"));
        String geminiBatch = wrapGeminiResponse(buildAiQuizJson("Biologia 30Q", 15, 0, "lote2"));

        when(restTemplate.exchange(
                contains("api.groq.com"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(groqBatch));
        when(restTemplate.exchange(
                contains("generativelanguage.googleapis.com"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(geminiBatch));

        GenerateStudyQuizRequest req = GenerateStudyQuizRequest.builder()
                .title("Biologia 30Q")
                .topic("Biologia")
                .questionCount(30)
                .difficulty("CONCURSO")
                .build();

        StudyQuizResponse resp = studyService.generateQuiz(req);
        assertEquals(30, resp.getQuestionCount());
        assertEquals(30, resp.getQuestions().size());
        assertEquals(12, resp.getFlashcards().size());
        assertEquals("sq_1", resp.getQuestions().get(0).getId());
        assertEquals("sq_30", resp.getQuestions().get(29).getId());
    }

    @Test
    void testStudyPlanIncludesObjectiveAndDoesNotSaveFakeDaysOnFailure() throws Exception {
        when(userRepository.findById(42L)).thenReturn(Optional.of(user));
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new RestClientException("IA offline"));

        CreateStudyPlanRequest failReq = new CreateStudyPlanRequest();
        failReq.setUserId(42L);
        failReq.setTopic("Direito Penal");
        failReq.setDurationDays(3);
        failReq.setObjective("Passar no concurso da polícia");

        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> studyService.generateStudyPlan(failReq));
        assertTrue(ex.getMessage().contains("plano de estudo com IA"));
        verify(studyPlanRepository, never()).save(any());
        verify(studyPlanDayRepository, never()).save(any());

        String planObjectJson = """
                {
                  "days": [
                    {"dayNumber": 1, "title": "Princípios Penais", "description": "Legalidade e anterioridade"},
                    {"dayNumber": 2, "title": "Teoria do Crime", "description": "Fato típico, ilicitude e culpabilidade"},
                    {"dayNumber": 3, "title": "Simulado Final", "description": "Questões de concurso comentadas"}
                  ]
                }
                """;
        when(restTemplate.exchange(contains("api.groq.com"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(wrapOpenAiResponse(planObjectJson)));
        when(studyPlanRepository.save(any(StudyPlan.class))).thenAnswer(inv -> {
            StudyPlan p = inv.getArgument(0);
            p.setId(99L);
            return p;
        });
        when(studyPlanDayRepository.save(any(StudyPlanDay.class))).thenAnswer(inv -> {
            StudyPlanDay d = inv.getArgument(0);
            d.setId(500L + d.getDayNumber());
            return d;
        });

        StudyPlanDto dto = studyService.generateStudyPlan(failReq);
        assertEquals(99L, dto.getId());
        assertEquals("Passar no concurso da polícia", dto.getObjective());
        assertEquals(3, dto.getDays().size());
        assertEquals("Princípios Penais", dto.getDays().get(0).getTitle());

        ArgumentCaptor<HttpEntity> captor = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate, atLeastOnce()).exchange(contains("api.groq.com"), eq(HttpMethod.POST), captor.capture(), eq(String.class));
        String promptSent = captor.getValue().getBody().toString();
        assertTrue(promptSent.contains("Passar no concurso da polícia"));
        assertTrue(promptSent.contains("Língua Portuguesa"));
    }

    @Test
    void testAskTutorBuildsSocraticPromptAndParsesJsonWithFallback() throws Exception {
        String tutorJson = """
                {
                  "reply": "A mitocôndria produz ATP pela respiração celular. Que etapa acontece antes no citosol?",
                  "followUpPrompts": ["Fala sobre a glicólise", "Dá um exemplo prático", "Testa-me"]
                }
                """;
        when(restTemplate.exchange(contains("api.groq.com"), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenReturn(ResponseEntity.ok(wrapOpenAiResponse(tutorJson)));

        StudyTutorChatRequest req = StudyTutorChatRequest.builder()
                .topic("Biologia Celular")
                .contextText("Pergunta: Qual a função da mitocôndria? Resposta: Produção de ATP.")
                .userMessage("Não entendi por que é chamada de usina de energia.")
                .mode("SOCRATIC")
                .history(List.of(Map.of("role", "user", "content", "Estou a estudar organelas.")))
                .build();

        StudyTutorChatResponse resp = studyService.askTutor(req);
        assertTrue(resp.getReply().contains("ATP"));
        assertEquals(3, resp.getFollowUpPrompts().size());

        ArgumentCaptor<HttpEntity> captor = ArgumentCaptor.forClass(HttpEntity.class);
        verify(restTemplate, atLeastOnce()).exchange(contains("api.groq.com"), eq(HttpMethod.POST), captor.capture(), eq(String.class));
        String promptBody = captor.getValue().getBody().toString();
        assertTrue(promptBody.contains("APRENDIZADO GUIADO (SOCRÁTICO)"));
        assertTrue(promptBody.contains("Estou a estudar organelas."));

        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class), eq(String.class)))
                .thenThrow(new RestClientException("Offline"));
        assertThrows(IllegalStateException.class, () -> studyService.askTutor(req));
    }

    private String wrapOpenAiResponse(String contentJson) throws Exception {
        Map<String, Object> root = Map.of(
                "choices", List.of(
                        Map.of("finish_reason", "stop", "message", Map.of("content", contentJson))
                )
        );
        return mapper.writeValueAsString(root);
    }

    private String wrapGeminiResponse(String contentJson) throws Exception {
        Map<String, Object> root = Map.of(
                "candidates", List.of(
                        Map.of(
                                "finishReason", "STOP",
                                "content", Map.of("parts", List.of(Map.of("text", contentJson)))
                        )
                )
        );
        return mapper.writeValueAsString(root);
    }

    private String buildAiQuizJson(String title, int qCount, int fcCount, String prefix) throws Exception {
        List<Map<String, Object>> fcs = new ArrayList<>();
        for (int i = 1; i <= fcCount; i++) {
            fcs.add(Map.of(
                    "front", "Conceito " + prefix + " #" + i + "?",
                    "back", "Explicação detalhada " + prefix + " #" + i
            ));
        }

        List<Map<String, Object>> qs = new ArrayList<>();
        for (int i = 1; i <= qCount; i++) {
            qs.add(Map.of(
                    "questionText", "Pergunta única " + prefix + " #" + i + "?",
                    "options", List.of(
                            "Correta " + prefix + " " + i,
                            "Distrator B " + i,
                            "Distrator C " + i,
                            "Distrator D " + i
                    ),
                    "correctAnswer", 0,
                    "explanation", "Justificativa pedagógica " + i,
                    "hint", "Dica " + i
            ));
        }

        Map<String, Object> payload = Map.of(
                "title", title,
                "summaryBullets", List.of("Resumo 1", "Resumo 2", "Resumo 3"),
                "flashcards", fcs,
                "questions", qs
        );
        return mapper.writeValueAsString(payload);
    }
}
