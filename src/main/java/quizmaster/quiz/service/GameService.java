package quizmaster.quiz.service;

import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import quizmaster.quiz.dto.AnswerResponse;
import quizmaster.quiz.dto.GameEventMessage;
import quizmaster.quiz.dto.GameResponse;
import quizmaster.quiz.dto.GameResultResponse;
import quizmaster.quiz.dto.GameStatsResponse;
import quizmaster.quiz.dto.PlayerAnswerResponse;
import quizmaster.quiz.dto.PlayerResultResponse;
import quizmaster.quiz.dto.QuestionResponse;
import quizmaster.quiz.dto.SubmitAnswerRequest;
import quizmaster.quiz.dto.TeamResultResponse;
import quizmaster.quiz.enums.GameMode;
import quizmaster.quiz.enums.GameStatus;
import quizmaster.quiz.enums.Team;
import quizmaster.quiz.models.Answer;
import quizmaster.quiz.models.Game;
import quizmaster.quiz.models.GameResult;
import quizmaster.quiz.models.GameQuestion;
import quizmaster.quiz.models.Question;
import quizmaster.quiz.models.Room;
import quizmaster.quiz.models.User;
import quizmaster.quiz.repository.AnswerRepository;
import quizmaster.quiz.repository.GameRepository;
import quizmaster.quiz.repository.GameResultRepository;
import quizmaster.quiz.repository.QuestionRepository;
import quizmaster.quiz.repository.RoomRepository;
import quizmaster.quiz.repository.UserRepository;
import quizmaster.quiz.repository.GameQuestionRepository;
import quizmaster.quiz.repository.GameCategoryQuestionRepository;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.HashSet;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import quizmaster.quiz.models.RoomPlayer;
import quizmaster.quiz.models.Category;


@Service
public class GameService {

    private final GameRepository gameRepository;
    private final QuestionRepository questionRepository;
    private final AnswerRepository answerRepository;
    private final GameResultRepository gameResultRepository;
    private final UserRepository userRepository;
    private final RoomRepository roomRepository;
    private final GameQuestionRepository gameQuestionRepository;
    private final GameCategoryQuestionRepository gameCategoryQuestionRepository;
    private final quizmaster.quiz.repository.UserQuestionHistoryRepository userQuestionHistoryRepository;
    private final quizmaster.quiz.repository.UserCategoryStatsRepository userCategoryStatsRepository;
    private final quizmaster.quiz.repository.UserItemRepository userItemRepository;
    private final SimpMessagingTemplate messagingTemplate;
    private final TransactionTemplate transactionTemplate;
    private final quizmaster.quiz.services.GamificationService gamificationService;
    private final ActivityService activityService;
    private final TitleService titleService;
    private final quizmaster.quiz.repository.UserSeasonProgressRepository userSeasonProgressRepository;

    // Scheduler for Kahoot mode auto-advance
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4);
    private final ConcurrentHashMap<Long, ScheduledFuture<?>> kahootSchedulers = new ConcurrentHashMap<>();

    public GameService(
            GameRepository gameRepository,
            QuestionRepository questionRepository,
            AnswerRepository answerRepository,
            GameResultRepository gameResultRepository,
            UserRepository userRepository,
            RoomRepository roomRepository,
            GameQuestionRepository gameQuestionRepository,
            GameCategoryQuestionRepository gameCategoryQuestionRepository,
            quizmaster.quiz.repository.UserCategoryStatsRepository userCategoryStatsRepository,
            quizmaster.quiz.repository.UserItemRepository userItemRepository,
            quizmaster.quiz.repository.UserQuestionHistoryRepository userQuestionHistoryRepository,
            SimpMessagingTemplate messagingTemplate,
            PlatformTransactionManager transactionManager,
            quizmaster.quiz.services.GamificationService gamificationService,
            ActivityService activityService,
            TitleService titleService,
            quizmaster.quiz.repository.UserSeasonProgressRepository userSeasonProgressRepository) {
        this.gameRepository = gameRepository;
        this.questionRepository = questionRepository;
        this.answerRepository = answerRepository;
        this.gameResultRepository = gameResultRepository;
        this.userRepository = userRepository;
        this.roomRepository = roomRepository;
        this.gameQuestionRepository = gameQuestionRepository;
        this.gameCategoryQuestionRepository = gameCategoryQuestionRepository;
        this.userCategoryStatsRepository = userCategoryStatsRepository;
        this.userItemRepository = userItemRepository;
        this.userQuestionHistoryRepository = userQuestionHistoryRepository;
        this.messagingTemplate = messagingTemplate;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.gamificationService = gamificationService;
        this.activityService = activityService;
        this.titleService = titleService;
        this.userSeasonProgressRepository = userSeasonProgressRepository;
    }


    public Game createGame(Long roomId) {
        Room room = roomRepository.findById(roomId)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        Game game = new Game();
        game.setRoom(room);
        game.setStatus(GameStatus.IN_PROGRESS);
        game.setStartedAt(LocalDateTime.now());

        return gameRepository.save(game);
    }

    @Transactional
    public Game startGame(Room room) {
        Game game = new Game();
        game.setRoom(room);
        game.setStatus(GameStatus.IN_PROGRESS);
        game.setStartedAt(LocalDateTime.now());
        game.setCurrentQuestionIndex(0);

        final Game savedGame = gameRepository.save(game);

        // Inicializar resultados para cada jogador
        room.getPlayers().forEach(roomPlayer -> {
            GameResult result = new GameResult();
            result.setGame(savedGame);
            result.setUser(roomPlayer.getUser());
            result.setTeam(roomPlayer.getTeam());
            result.setCorrectAnswers(0);
            result.setTotalQuestions(0);
            result.setTotalPoints(0);
            result.setAccuracy(0.0);
            gameResultRepository.save(result);
        });

        // Gerar sequência de perguntas global inicial
        generateGameQuestions(savedGame, room);

        // Se for modo KAHOOT, iniciar o scheduler automático
        if (room.getGameMode() == GameMode.KAHOOT) {
            scheduleKahootGame(savedGame, room);
        }

        return savedGame;
    }

    /**
     * Agenda o avanço automático de perguntas para o modo Kahoot.
     * A cada (questionTime + 3) segundos, avança para a próxima pergunta
     * e emite um evento NEXT_QUESTION via WebSocket para todos os clientes.
     * Os 3 segundos extras são para o jogador ver o resultado antes de avançar.
     */
    private void scheduleKahootGame(Game game, Room room) {
        final Long gameId = game.getId();
        final String roomCode = room.getRoomCode();
        final int questionTimeSec = room.getQuestionTime() != null ? room.getQuestionTime() : 15;
        // intervalBetweenQuestions = questionTime + 4s (2s para ver resultado + 2s de ranking parcial)
        final long intervalSec = questionTimeSec + 4L;

        // Buscar a sequência de perguntas gerada
        List<GameQuestion> seq = gameQuestionRepository.findByGameOrdered(gameId);
        final int totalQuestions = seq.size();
        if (totalQuestions == 0) return;

        // Contador de avanço (começa em 1 pois a pergunta 0 já foi enviada no GAME_STARTED)
        final int[] questionIndex = {0};

        // Emite imediatamente a primeira pergunta (index 0)
        emitNextQuestion(roomCode, gameId, seq.get(0), 0, totalQuestions, false);

        // Agenda as próximas perguntas
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
            transactionTemplate.execute(status -> {
                questionIndex[0]++;
                try {
                    // Recarregar game do banco para evitar dados stale
                    Game freshGame = gameRepository.findById(gameId).orElse(null);
                    if (freshGame == null || freshGame.getStatus() == GameStatus.FINISHED) {
                        cancelKahootScheduler(gameId);
                        return null;
                    }

                    if (questionIndex[0] >= totalQuestions) {
                        // Fim do jogo
                        freshGame.setStatus(GameStatus.FINISHED);
                        freshGame.setEndedAt(LocalDateTime.now());
                        gameRepository.save(freshGame);
                        processGameFinishedMissions(freshGame);

                        GameEventMessage endEvent = new GameEventMessage();
                        endEvent.setType("GAME_ENDED");
                        endEvent.setRoomCode(roomCode);
                        endEvent.setGameId(gameId);
                        messagingTemplate.convertAndSend("/topic/room/" + roomCode, endEvent);
                        cancelKahootScheduler(gameId);
                        return null;
                    }

                    freshGame.setCurrentQuestionIndex(questionIndex[0]);
                    gameRepository.save(freshGame);

                    List<GameQuestion> freshSeq = gameQuestionRepository.findByGameOrdered(gameId);
                    if (questionIndex[0] < freshSeq.size()) {
                        boolean isLast = (questionIndex[0] == totalQuestions - 1);
                        emitNextQuestion(roomCode, gameId, freshSeq.get(questionIndex[0]), questionIndex[0], totalQuestions, isLast);
                    }
                } catch (Exception e) {
                    System.err.println("Kahoot scheduler error for game " + gameId + ": " + e.getMessage());
                }
                return null;
            });
        }, intervalSec, intervalSec, TimeUnit.SECONDS);

        kahootSchedulers.put(gameId, future);
    }

    private void emitNextQuestion(String roomCode, Long gameId, GameQuestion gq, int index, int total, boolean isLast) {
        Question q = gq.getQuestion();
        GameEventMessage event = new GameEventMessage();
        event.setType("NEXT_QUESTION");
        event.setRoomCode(roomCode);
        event.setGameId(gameId);
        event.setQuestionIndex(index);
        event.setTotalQuestions(total);
        event.setIsLastQuestion(isLast);

        // Opções baralhadas de forma determinística: igual para toda a sala, diferente entre jogos
        int[] perm = QuestionShuffler.permutation(q, QuestionShuffler.seedFor(gameId, q.getId()));

        // Dados da pergunta (sem revelar a resposta correta)
        java.util.Map<String, Object> questionData = new java.util.HashMap<>();
        questionData.put("id", q.getId());
        questionData.put("questionText", q.getQuestionText());
        questionData.put("options", QuestionShuffler.shuffledOptions(q, perm));
        questionData.put("category", q.getCategory() != null ? q.getCategory().getName() : null);
        questionData.put("difficulty", q.getDifficulty() != null ? q.getDifficulty().name() : null);
        questionData.put("points", q.getPoints());
        // Abordagem Híbrida (Anti-cheat Multiplayer): não enviar correctAnswer antes da jogada;
        // o gabarito embaralhado é devolvido apenas na resposta oficial de submitAnswer
        event.setQuestionData(questionData);

        messagingTemplate.convertAndSend("/topic/room/" + roomCode, event);
    }

    private void cancelKahootScheduler(Long gameId) {
        ScheduledFuture<?> f = kahootSchedulers.remove(gameId);
        if (f != null) f.cancel(false);
    }


    public AnswerResponse submitAnswer(Long gameId, SubmitAnswerRequest request) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Jogo não encontrado"));

        User user = userRepository.findById(request.getUserId())
                .orElseThrow(() -> new RuntimeException("Usuário não encontrado"));
        // Obter jogador na sala e categoria atribuída
        Room room = game.getRoom();
        var roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(user.getId()))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não pertence à sala"));
        var assignedCategory = resolvePlayerCategory(room, roomPlayer);

        Question question;
        // Se veio questionId, validar que pertence à categoria do jogador
        if (request.getQuestionId() != null) {
            question = questionRepository.findById(request.getQuestionId())
                    .orElseThrow(() -> new RuntimeException("Pergunta não encontrada"));
            if (room.getGameMode() != GameMode.DUEL && assignedCategory != null && !assignedCategory.equals(question.getCategory())) {
                throw new RuntimeException("Pergunta não pertence à categoria do jogador");
            }
        } else {
            // Selecionar próxima pergunta não respondida da categoria
            List<Answer> prevAnswers = answerRepository.findByGameAndUser(game, user);
            java.util.Set<Long> answeredIds = prevAnswers.stream().map(a -> a.getQuestion().getId())
                    .collect(java.util.stream.Collectors.toSet());
            
            List<Question> pool;
            if (assignedCategory != null) {
                pool = questionRepository.findRandomByCategory(assignedCategory.getId(), room.getDifficulty().name());
            } else {
                List<String> allCatNames = room.getCategories().stream().map(quizmaster.quiz.models.Category::getName).collect(java.util.stream.Collectors.toList());
                pool = questionRepository.findRandomQuestions(allCatNames, room.getDifficulty().name());
            }
            pool = stabilizePool(pool, gameId, assignedCategory);
            
            question = pool.stream().filter(q -> !answeredIds.contains(q.getId())).findFirst()
                    .orElseThrow(() -> new RuntimeException("Sem novas perguntas para esta categoria"));
        }

        // Verificar duplicidade de resposta
        if (answerRepository.existsByGameAndUserAndQuestion(game, user, question)) {
            throw new RuntimeException("Pergunta já foi respondida");
        }

        // O jogador viu as opções baralhadas: traduz o índice escolhido para o índice original
        int[] perm = QuestionShuffler.permutation(question, QuestionShuffler.seedFor(gameId, question.getId()));
        Integer originalSelected = QuestionShuffler.toOriginalIndex(perm, request.getSelectedAnswer());
        boolean isCorrect = originalSelected != null && question.getCorrectAnswer().equals(originalSelected);
        Integer points = calculatePoints(question, request.getTimeToAnswer(), isCorrect);

        Answer answer = new Answer();
        answer.setGame(game);
        answer.setUser(user);
        answer.setQuestion(question);
        answer.setSelectedAnswer(request.getSelectedAnswer());
        answer.setIsCorrect(isCorrect);
        answer.setPoints(points);
        answer.setTimeToAnswer(request.getTimeToAnswer());
        answer.setAnsweredAt(LocalDateTime.now());

        answerRepository.save(answer);

        // Atualizar resultado do jogo
        GameResult gameResult = gameResultRepository.findByGameAndUser(game, user)
                .orElseThrow(() -> new RuntimeException("Resultado do jogo não encontrado"));

        gameResult.setTotalQuestions(gameResult.getTotalQuestions() + 1);
        if (isCorrect) {
            gameResult.setCorrectAnswers(gameResult.getCorrectAnswers() + 1);
        }
        gameResult.setTotalPoints(gameResult.getTotalPoints() + points);
        
        if (question.getCategory() != null) {
            Category cat = question.getCategory();
            gameResult.getCategoryPoints().put(cat, gameResult.getCategoryPoints().getOrDefault(cat, 0) + points);
        }
        
        gameResult.setAccuracy((double) gameResult.getCorrectAnswers() / gameResult.getTotalQuestions() * 100);

        gameResultRepository.save(gameResult);

        // Progresso das missões
        try {
            gamificationService.progressMission(user, "ANSWER_ANY");
            if (isCorrect) {
                gamificationService.progressMission(user, "ANSWER_CORRECT");
            }
            if (room.getGameMode() == GameMode.CLASSIC) {
                gamificationService.progressMission(user, "ANSWER_SOLO");
            }
        } catch (Exception e) {
            System.err.println("Erro ao progredir missão: " + e.getMessage());
        }

        // Preparar resposta
        AnswerResponse response = new AnswerResponse();
        response.setIsCorrect(isCorrect);
        response.setCorrectAnswer(QuestionShuffler.shuffledCorrectIndex(question, perm));
        response.setExplanation(question.getExplanation());
        response.setPoints(points);
        response.setTotalPoints(gameResult.getTotalPoints());
        response.setQuestionId(question.getId());

        // Broadcast leaderboard update via WebSocket
        try {
            List<PlayerResultResponse> updatedLeaderboard = getLeaderboard(gameId);
            GameEventMessage lbEvent = new GameEventMessage();
            lbEvent.setType("LEADERBOARD_UPDATE");
            lbEvent.setRoomCode(room.getRoomCode());
            lbEvent.setPayload(updatedLeaderboard);
            messagingTemplate.convertAndSend("/topic/room/" + room.getRoomCode(), lbEvent);
        } catch (Exception e) {
            System.err.println("Failed to broadcast leaderboard update: " + e.getMessage());
        }

        try {
            int activePlayers = room.getPlayers().size();
            int questionsPerPlayer = room.getQuestionCount() != null ? room.getQuestionCount() : 10;
            long expectedAnswers = (long) activePlayers * questionsPerPlayer;
            long totalAnswers = answerRepository.countByGame(game);

            if (totalAnswers >= expectedAnswers && game.getStatus() != quizmaster.quiz.enums.GameStatus.FINISHED) {
                // Fechar automaticamente se atingir o limite
                finishGame(game.getId(), null);
                
                GameEventMessage finishEvent = new GameEventMessage();
                finishEvent.setType("GAME_FINISHED");
                finishEvent.setRoomCode(room.getRoomCode());
                messagingTemplate.convertAndSend("/topic/room/" + room.getRoomCode(), finishEvent);
            }
        } catch (Exception e) {
            System.err.println("Erro na finalização automática do jogo: " + e.getMessage());
        }

        return response;
    }

    public GameResultResponse getGameResults(Long gameId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Jogo não encontrado"));

        List<GameResult> results = gameResultRepository.findByGameOrderByTotalPointsDesc(game);

        GameResultResponse response = new GameResultResponse();
        response.setGameId(gameId);
        response.setGameMode(game.getRoom().getGameMode().name());
        response.setStartedAt(game.getStartedAt());
        response.setEndedAt(game.getEndedAt());

        List<PlayerResultResponse> playerResults = results.stream()
                .map(this::convertToPlayerResultResponse)
                .collect(Collectors.toList());

        response.setResults(playerResults);

        if (!playerResults.isEmpty()) {
            response.setWinner(playerResults.get(0));
        }

        // Calcular resultado das equipes se for modo team
        if (game.getRoom().getGameMode() == GameMode.TEAM) {
            TeamResultResponse teamResults = calculateTeamResults(results);
            response.setTeamResults(teamResults);
        }

        return response;
    }

    public List<PlayerResultResponse> getLeaderboard(Long gameId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Jogo não encontrado"));

        List<GameResult> results = gameResultRepository.findByGameOrderByTotalPointsDesc(game);

        return results.stream()
                .map(this::convertToPlayerResultResponse)
                .collect(Collectors.toList());
    }

    private Integer calculatePoints(Question question, Long timeToAnswer, boolean isCorrect) {
        if (!isCorrect)
            return 0;

        // Pontuação base da pergunta
        Integer basePoints = question.getPoints();

        // Bonus por velocidade (máximo 50% extra)
        double timeBonus = Math.max(0, 1 - (timeToAnswer / 30000.0)) * 0.5;

        return (int) (basePoints * (1 + timeBonus));
    }

    private QuestionResponse convertToQuestionResponse(Question question, Long gameId) {
        int[] perm = QuestionShuffler.permutation(question, QuestionShuffler.seedFor(gameId, question.getId()));
        QuestionResponse response = new QuestionResponse();
        response.setId(question.getId());
        response.setQuestionText(question.getQuestionText());
        response.setOptions(QuestionShuffler.shuffledOptions(question, perm));
        // Abordagem Híbrida (Anti-cheat Multiplayer): ocultar gabarito até o submitAnswer
        response.setCorrectAnswer(null);
        
        if (question.getCategory() != null) {
            Category cat = new Category();
            cat.setId(question.getCategory().getId());
            cat.setName(question.getCategory().getName());
            cat.setDisplayName(question.getCategory().getDisplayName());
            response.setCategory(cat);
        } else {
            response.setCategory(null);
        }
        
        response.setDifficulty(question.getDifficulty());
        response.setPoints(question.getPoints());
        return response;
    }

    private PlayerResultResponse convertToPlayerResultResponse(GameResult result) {
        PlayerResultResponse response = new PlayerResultResponse();
        response.setUserId(result.getUser().getId());
        response.setUsername(result.getUser().getUsername());
        response.setAvatar(result.getUser().getAvatar());
        response.setTeam(result.getTeam() != null ? result.getTeam().name() : null);
        response.setCorrectAnswers(result.getCorrectAnswers());
        response.setTotalQuestions(result.getTotalQuestions());
        response.setTotalPoints(result.getTotalPoints());
        response.setAccuracy(result.getAccuracy());
        response.setBestStreak(result.getBestStreak());
        response.setTotalTime(result.getTotalTime());
        response.setPosition(result.getPosition());
        response.setCoinsEarned(result.getCoinsEarned());
        response.setXpEarned(result.getXpEarned());
        response.setEloEarned(result.getEloEarned());
        if (result.getUser() != null) {
            response.setActiveBannerId(result.getUser().getActiveBannerId());
            response.setActiveAvatarId(result.getUser().getActiveAvatarId());
            response.setActiveFrameId(result.getUser().getActiveFrameId());
            response.setActivePhraseId(result.getUser().getActivePhraseId());
            response.setIsVip(userSeasonProgressRepository.existsByUserIdAndSeason_ActiveTrueAndIsPremiumPassTrue(result.getUser().getId()));
        }
        return response;
    }

    private TeamResultResponse calculateTeamResults(List<GameResult> results) {
        TeamResultResponse teamResults = new TeamResultResponse();

        Map<String, Integer> teamPointsMap = new LinkedHashMap<>();
        Map<String, Integer> teamCorrectMap = new LinkedHashMap<>();

        for (Team team : Team.values()) {
            List<GameResult> teamList = results.stream()
                    .filter(r -> r.getTeam() == team)
                    .collect(Collectors.toList());
            if (!teamList.isEmpty()) {
                int pts = teamList.stream().mapToInt(GameResult::getTotalPoints).sum();
                int cor = teamList.stream().mapToInt(GameResult::getCorrectAnswers).sum();
                teamPointsMap.put(team.name(), pts);
                teamCorrectMap.put(team.name(), cor);
            }
        }

        int teamAPoints = teamPointsMap.getOrDefault("A", 0);
        int teamBPoints = teamPointsMap.getOrDefault("B", 0);
        int teamACorrect = teamCorrectMap.getOrDefault("A", 0);
        int teamBCorrect = teamCorrectMap.getOrDefault("B", 0);

        String winnerTeam = "DRAW";
        int maxPoints = Integer.MIN_VALUE;
        boolean tied = false;
        for (Map.Entry<String, Integer> entry : teamPointsMap.entrySet()) {
            if (entry.getValue() > maxPoints) {
                maxPoints = entry.getValue();
                winnerTeam = entry.getKey();
                tied = false;
            } else if (entry.getValue() == maxPoints) {
                tied = true;
            }
        }
        if (tied) {
            winnerTeam = "DRAW";
        }

        teamResults.setTeamAPoints(teamAPoints);
        teamResults.setTeamBPoints(teamBPoints);
        teamResults.setTeamACorrectAnswers(teamACorrect);
        teamResults.setTeamBCorrectAnswers(teamBCorrect);
        teamResults.setTeamPoints(teamPointsMap);
        teamResults.setTeamCorrectAnswers(teamCorrectMap);
        teamResults.setWinnerTeam(winnerTeam);

        return teamResults;
    }

    public GameResponse getGame(Long gameId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));

        GameResponse response = new GameResponse();
        response.setGameId(game.getId());
        response.setRoomCode(game.getRoom().getRoomCode());
        response.setStatus(game.getStatus().toString());
        response.setCurrentQuestionIndex(0); // TODO: Implement current question tracking
        response.setTotalQuestions(game.getRoom().getQuestionCount());
        response.setGameMode(game.getRoom().getGameMode().toString());
        response.setDifficulty(game.getRoom().getDifficulty().toString());
        response.setStartTime(game.getStartedAt() != null
                ? game.getStartedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                : null);
        response.setEndTime(game.getEndedAt() != null
                ? game.getEndedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                : null);

        return response;
    }

    public List<QuestionResponse> getGameQuestions(Long gameId, Long userId) {
        if (gameId == null) {
            throw new IllegalArgumentException("Game ID cannot be null");
        }
        if (userId == null) {
            throw new IllegalArgumentException("User ID cannot be null");
        }

        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Jogo não encontrado com ID: " + gameId));
        Room room = game.getRoom();

        // Encontrar o jogador dentro da sala
        var roomPlayerOpt = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(userId))
                .findFirst();

        if (roomPlayerOpt.isEmpty()) {
            throw new RuntimeException("Jogador não pertence a esta sala");
        }

        var roomPlayer = roomPlayerOpt.get();

        // Categoria atribuída ao jogador (prioridade) senão preferida, senão todas da
        // sala
        quizmaster.quiz.models.Category playerCategory = resolvePlayerCategory(room, roomPlayer);

        List<Question> questions;
        if (playerCategory != null) {
            // Buscar perguntas aleatórias apenas da categoria do jogador
            questions = questionRepository.findRandomByCategory(playerCategory.getId(), room.getDifficulty().name());
        } else {
            // Fallback: usa categorias gerais da sala
            List<String> categoryNames = room.getCategories().stream()
                    .map(c -> c.getName())
                    .collect(java.util.stream.Collectors.toList());
            questions = questionRepository.findRandomQuestions(categoryNames, room.getDifficulty().name());
        }

        // Ordem estável: jogadores do mesmo grupo (duelo: todos; equipa: mesma categoria)
        // recebem exatamente as mesmas perguntas, mas diferentes entre jogos.
        questions = stabilizePool(questions, gameId, playerCategory);

        // Limitar ao questionCount definido na sala
        int limit = room.getQuestionCount() != null ? room.getQuestionCount() : questions.size();
        if (questions.size() > limit) {
            questions = questions.subList(0, limit);
        }

        return questions.stream().map(q -> convertToQuestionResponse(q, gameId)).collect(java.util.stream.Collectors.toList());
    }

    public QuestionResponse getCurrentQuestion(Long gameId, Integer questionIndex) {
        gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));
        List<GameQuestion> seq = gameQuestionRepository.findByGameOrdered(gameId);
        if (questionIndex < 0 || questionIndex >= seq.size()) {
            throw new RuntimeException("Invalid question index");
        }
        return convertToQuestionResponse(seq.get(questionIndex).getQuestion(), gameId);
    }

    public QuestionResponse getCurrentQuestion(Long gameId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));
        List<GameQuestion> seq = gameQuestionRepository.findByGameOrdered(gameId);
        int idx = game.getCurrentQuestionIndex() != null ? game.getCurrentQuestionIndex() : 0;
        if (seq.isEmpty()) {
            // Não gerar erro aqui para não quebrar fluxo quando usando modo por categoria
            return null;
        }
        if (idx < 0 || idx >= seq.size()) {
            idx = 0; // fallback
        }
        return convertToQuestionResponse(seq.get(idx).getQuestion(), gameId);
    }

    public QuestionResponse getCurrentQuestionForPlayer(Long gameId, Long userId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));
        Room room = game.getRoom();
        var roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(userId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Player not in room"));
        Category cat = resolvePlayerCategory(room, roomPlayer);
        
        List<Question> pool;
        List<String> diffsToUse = new ArrayList<>();
        if (room.getRoomName() != null && room.getRoomName().startsWith("Temporada")) {
            diffsToUse.addAll(java.util.List.of("EASY", "MEDIUM", "HARD"));
        } else {
            diffsToUse.add(room.getDifficulty().name());
        }

        if (cat != null) {
            if (diffsToUse.size() > 1) {
                pool = questionRepository.findRandomByCategoryAndDiff(cat.getId(), diffsToUse, org.springframework.data.domain.PageRequest.of(0, 100));
            } else {
                pool = questionRepository.findRandomByCategory(cat.getId(), diffsToUse.get(0));
            }
        } else {
            java.util.List<Category> roomCategories = room.getCategories();
            if (roomCategories == null || roomCategories.isEmpty()) {
                pool = questionRepository.findRandomQuestionsWithLimitAndDifficulty(
                        java.util.List.of(room.getDifficulty().name()),
                        org.springframework.data.domain.PageRequest.of(0, 100)
                );
            } else {
                List<String> allCatNames = roomCategories.stream().map(Category::getName).collect(Collectors.toList());
                pool = questionRepository.findRandomQuestions(allCatNames, room.getDifficulty().name());
            }
        }

        pool = stabilizePool(pool, gameId, cat);

        // Por ora, seleciona dinamicamente a próxima não respondida dessa categoria
        List<Answer> playerAnswers = answerRepository.findByGameAndUser(game, roomPlayer.getUser());
        Set<Long> answeredIds = playerAnswers.stream().map(a -> a.getQuestion().getId()).collect(Collectors.toSet());
        Question next = pool.stream().filter(q -> !answeredIds.contains(q.getId())).findFirst()
                .orElseThrow(() -> new RuntimeException("Sem novas perguntas para o jogador"));
        return convertToQuestionResponse(next, gameId);
    }

    /**
     * Categoria usada para escolher as perguntas de um jogador.
     * - DUELO: ambos os jogadores partilham as perguntas, por isso usa-se o conjunto de categorias
     *   da sala (null) ou, se a sala não tiver categorias, a categoria do anfitrião.
     * - Restantes modos: categoria atribuída ao jogador (senão a preferida).
     */
    private Category resolvePlayerCategory(Room room, RoomPlayer player) {
        if (room.getGameMode() == GameMode.DUEL) {
            if (room.getCategories() != null && !room.getCategories().isEmpty()) {
                return null;
            }
            Long hostId = room.getHost() != null ? room.getHost().getId() : null;
            RoomPlayer base = room.getPlayers().stream()
                    .filter(p -> hostId != null && p.getUser().getId().equals(hostId))
                    .findFirst().orElse(player);
            Category c = base.getAssignedCategory();
            return c != null ? c : base.getPreferredCategory();
        }
        Category cat = player.getAssignedCategory();
        return cat != null ? cat : player.getPreferredCategory();
    }

    /**
     * Torna a ordem do conjunto de perguntas determinística para (jogo, categoria): ordena por id e
     * baralha com uma semente fixa. Todos os jogadores do mesmo grupo obtêm a mesma sequência.
     */
    private List<Question> stabilizePool(List<Question> pool, Long gameId, Category category) {
        List<Question> sorted = new ArrayList<>(pool);
        sorted.sort(java.util.Comparator.comparing(Question::getId));
        long groupKey = category != null && category.getId() != null ? category.getId() : 0L;
        java.util.Collections.shuffle(sorted, new java.util.Random(gameId * 1_000_003L + groupKey));
        return sorted;
    }

    public List<PlayerResultResponse> getLiveLeaderboard(Long gameId) {
        return getLeaderboard(gameId);
    }

    public void pauseGame(Long gameId, Long hostId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));

        if (!game.getRoom().getHost().getId().equals(hostId)) {
            throw new RuntimeException("Only host can pause the game");
        }

        game.setStatus(GameStatus.PAUSED);
        gameRepository.save(game);
    }

    public void resumeGame(Long gameId, Long hostId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));

        if (!game.getRoom().getHost().getId().equals(hostId)) {
            throw new RuntimeException("Only host can resume the game");
        }

        game.setStatus(GameStatus.IN_PROGRESS);
        gameRepository.save(game);
    }

    public GameResultResponse finishGame(Long gameId, Long hostId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));

        if (hostId != null && !game.getRoom().getHost().getId().equals(hostId)) {
            throw new RuntimeException("Only host can finish the game");
        }

        // Simulate bot points
        int totalQs = game.getRoom().getQuestionCount() != null ? game.getRoom().getQuestionCount() : 5;
        for (quizmaster.quiz.models.GameResult res : gameResultRepository.findByGameOrderByTotalPointsDesc(game)) {
            if (res.getUser().getUsername().startsWith("Bot_")) {
                int simulatedCorrect = (int) (Math.random() * (totalQs + 1));
                res.setCorrectAnswers(simulatedCorrect);
                res.setTotalQuestions(totalQs);
                res.setTotalPoints(simulatedCorrect * (100 + (int)(Math.random() * 50)));
                res.setAccuracy((double) simulatedCorrect / totalQs * 100);
                res.setTotalTime((long) (Math.random() * 50000));
                gameResultRepository.save(res);
            }
        }

        game.setStatus(GameStatus.FINISHED);
        game.setEndedAt(java.time.LocalDateTime.now());
        gameRepository.save(game);
        
        distributeRewards(game);
        
        processGameFinishedMissions(game);

        return getGameResults(gameId);
    }
    
    private void distributeRewards(Game game) {
        List<GameResult> results = gameResultRepository.findByGameOrderByTotalPointsDesc(game);
        if (results.isEmpty()) return;
        
        long realPlayersCount = results.stream().filter(r -> !r.getUser().getUsername().startsWith("Bot_")).count();
        boolean isSoloMode = realPlayersCount <= 1;

        int entryFee = game.getRoom().getEntryFee() != null ? game.getRoom().getEntryFee() : 0;
        int totalPlayers = results.size(); // Inclui bots se houver
        int totalPot = entryFee * totalPlayers;
        
        // Descontar taxa da casa de 5% se houver pote
        int potAfterFee = totalPot > 0 ? (int)(totalPot * 0.95) : 0;
        
        // Recompensas base XP e Elo
        int baseXP = 50;
        int baseElo = 10;
        
        // Multiplicador de dificuldade
        double difficultyMultiplier = 1.0;
        if (game.getRoom().getDifficulty() != null) {
            switch (game.getRoom().getDifficulty()) {
                case HARD: difficultyMultiplier = 2.0; break;
                case MEDIUM: difficultyMultiplier = 1.5; break;
                case EASY: difficultyMultiplier = 1.0; break;
            }
        }
        
        // Em duelo, apenas o primeiro lugar ganha o pote. Se for outro modo, pode ser dividido (mas por simplificação, 1º lugar ganha tudo)
        // Se houver empate no 1º lugar, dividimos o pote.
        int topScore = results.get(0).getTotalPoints();
        List<GameResult> winners = new java.util.ArrayList<>();
        for (GameResult res : results) {
            if (res.getTotalPoints() == topScore && topScore > 0) {
                winners.add(res);
            }
        }
        
        int coinsPerWinner = winners.isEmpty() ? 0 : potAfterFee / winners.size();
        
        int position = 1;
        for (GameResult res : results) {
            boolean isWinner = winners.contains(res);
            
            int coinsEarned = isWinner ? coinsPerWinner : 0;
            // Posições mais altas ganham mais XP/Elo
            int xpEarned = (int)(baseXP * difficultyMultiplier * (isWinner ? 2.0 : 1.0));
            int eloEarned = isWinner ? (int)(baseElo * difficultyMultiplier) : (int)(-baseElo * 0.5); 
            
            // Restrições anti-farming para o Modo Solo/Treino
            if (isSoloMode) {
                coinsEarned = 0;
                xpEarned = (int) (xpEarned * 0.10); // Apenas 10% do XP original
                eloEarned = 0;
            }
            
            // Checar XP_BOOST equipado (para jogadores reais)
            if (!res.getUser().getUsername().startsWith("Bot_")) {
                java.util.List<quizmaster.quiz.models.UserItem> userItems = userItemRepository.findByUser(res.getUser());
                java.util.Optional<quizmaster.quiz.models.UserItem> xpBoostOpt = userItems.stream()
                        .filter(ui -> ui.getStoreItem().getType() == quizmaster.quiz.enums.ItemType.XP_BOOST && ui.getIsEquipped())
                        .findFirst();
                if (xpBoostOpt.isPresent()) {
                    xpEarned *= 2; // Dobra o XP
                    userItemRepository.delete(xpBoostOpt.get()); // Consome o boost
                }
            }
            
            res.setCoinsEarned(coinsEarned);
            res.setXpEarned(xpEarned);
            res.setEloEarned(eloEarned);
            res.setPosition(position++);
            
            gameResultRepository.save(res);
            
            // Atualizar o User no banco (apenas para não-bots)
            if (!res.getUser().getUsername().startsWith("Bot_")) {
                User user = res.getUser();
                user.setCoins((user.getCoins() != null ? user.getCoins() : 0) + coinsEarned);
                user.setXp((user.getXp() != null ? user.getXp() : 0) + xpEarned);
                
                // Atualizar estatísticas de Ranking e Vitórias (Apenas se NÃO for modo Solo)
                if (!isSoloMode) {
                    user.setTotalPoints((user.getTotalPoints() != null ? user.getTotalPoints() : 0) + res.getTotalPoints());
                    user.setWeeklyPoints((user.getWeeklyPoints() != null ? user.getWeeklyPoints() : 0) + res.getTotalPoints());
                    user.setMonthlyPoints((user.getMonthlyPoints() != null ? user.getMonthlyPoints() : 0) + res.getTotalPoints());
                    
                    if (isWinner) {
                        user.setGamesWon((user.getGamesWon() != null ? user.getGamesWon() : 0) + 1);
                    }
                    
                    gamificationService.updateStreakOnPlay(user);
                    // Atualizar estatísticas por categoria
                    if (res.getCategoryPoints() != null) {
                        for (java.util.Map.Entry<Category, Integer> entry : res.getCategoryPoints().entrySet()) {
                            Category cat = entry.getKey();
                            Integer pts = entry.getValue();
                            quizmaster.quiz.models.UserCategoryStats stats = userCategoryStatsRepository.findByUserAndCategory(user, cat)
                                    .orElseGet(() -> {
                                        quizmaster.quiz.models.UserCategoryStats newStats = new quizmaster.quiz.models.UserCategoryStats();
                                        newStats.setUser(user);
                                        newStats.setCategory(cat);
                                        newStats.setTotalPoints(0);
                                        newStats.setWeeklyPoints(0);
                                        newStats.setMonthlyPoints(0);
                                        return newStats;
                                    });
                            stats.setTotalPoints((stats.getTotalPoints() != null ? stats.getTotalPoints() : 0) + pts);
                            stats.setWeeklyPoints((stats.getWeeklyPoints() != null ? stats.getWeeklyPoints() : 0) + pts);
                            stats.setMonthlyPoints((stats.getMonthlyPoints() != null ? stats.getMonthlyPoints() : 0) + pts);
                            userCategoryStatsRepository.save(stats);
                        }
                    }
                }
                
                // Sempre contar a partida como jogada para missões e histórico
                int gamesPlayed = user.getGamesPlayed() != null ? user.getGamesPlayed() : 0;
                user.setGamesPlayed(gamesPlayed + 1);
                
                // Atualizar precisão global do jogador
                double currentAcc = user.getAccuracy() != null ? user.getAccuracy() : 0.0;
                double gameAcc = res.getAccuracy() != null ? res.getAccuracy() : 0.0;
                if (gamesPlayed == 0) {
                    user.setAccuracy(gameAcc);
                } else {
                    user.setAccuracy(((currentAcc * gamesPlayed) + gameAcc) / (gamesPlayed + 1));
                }
                
                // Atualizar o nível com base na curva exponencial centralizada
                int oldLevel = user.getLevel() != null ? user.getLevel() : 1;
                user.updateLevelBasedOnXp();
                int newLevel = user.getLevel();
                if (newLevel > oldLevel) {
                    activityService.logLevelUp(user, "Subida de Nível!", "Alcançou o nível " + newLevel + "!");
                }
                userRepository.save(user);

                // Log Activity
                String title = game.getRoom().getGameMode().name();
                String desc = isWinner ? "Vitória! " : "Partida concluída. ";
                desc += res.getCorrectAnswers() + " corretas.";
                String pointsStr = "+" + res.getTotalPoints() + " pts";
                activityService.logGame(user, title, desc, pointsStr);
            }
        }
    }

    public GameStatsResponse getGameStats(Long gameId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));

        List<GameResult> results = game.getResults();

        GameStatsResponse stats = new GameStatsResponse();
        stats.setGameId(gameId);
        stats.setTotalPlayers(results.size());
        stats.setTotalQuestions(game.getRoom().getQuestionCount());
        stats.setQuestionsAnswered(results.stream()
                .mapToInt(GameResult::getTotalQuestions)
                .max().orElse(0));
        stats.setAverageScore(results.stream()
                .mapToDouble(GameResult::getTotalPoints)
                .average().orElse(0.0));

        if (game.getStartedAt() != null && game.getEndedAt() != null) {
            stats.setDuration(java.time.Duration.between(game.getStartedAt(), game.getEndedAt()).toMinutes());
        }

        return stats;
    }

    public List<PlayerAnswerResponse> getPlayerAnswers(Long gameId, Long userId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("User not found"));

        List<Answer> answers = answerRepository.findByGameAndUser(game, user);

        return answers.stream()
                .map(answer -> {
                    PlayerAnswerResponse response = new PlayerAnswerResponse();
                    response.setQuestionId(answer.getQuestion().getId());
                    response.setQuestion(answer.getQuestion().getQuestionText());
                    response.setPlayerAnswer(String.valueOf(answer.getSelectedAnswer()));
                    int[] perm = QuestionShuffler.permutation(answer.getQuestion(), QuestionShuffler.seedFor(gameId, answer.getQuestion().getId()));
                    response.setCorrectAnswer(String.valueOf(QuestionShuffler.shuffledCorrectIndex(answer.getQuestion(), perm)));
                    response.setIsCorrect(answer.getIsCorrect());
                    response.setTimeToAnswer(answer.getTimeToAnswer().intValue());
                    response.setPointsEarned(answer.getPoints());
                    return response;
                })
                .collect(Collectors.toList());
    }

    public QuestionResponse advanceToNextQuestion(Long gameId, Long hostId) {
        Game game = gameRepository.findById(gameId)
                .orElseThrow(() -> new RuntimeException("Game not found"));
        if (!game.getRoom().getHost().getId().equals(hostId)) {
            throw new RuntimeException("Only host can advance question");
        }
        List<GameQuestion> seq = gameQuestionRepository.findByGameOrdered(gameId);
        int current = game.getCurrentQuestionIndex() != null ? game.getCurrentQuestionIndex() : 0;
        if (current + 1 >= seq.size()) {
            game.setStatus(GameStatus.FINISHED);
            game.setEndedAt(LocalDateTime.now());
            gameRepository.save(game);
            processGameFinishedMissions(game);
            return null;
        }
        game.setCurrentQuestionIndex(current + 1);
        gameRepository.save(game);
        return convertToQuestionResponse(seq.get(current + 1).getQuestion(), gameId);
    }

    private void generateGameQuestions(Game game, Room room) {
        int limit = room.getQuestionCount() != null ? room.getQuestionCount() : 10;

        List<String> diffs = new ArrayList<>();
        if (room.getGameMode() == GameMode.KAHOOT) {
            diffs.add("EASY"); // Forçar fácil para Kahoot / Timer
        } else if (room.getRoomName() != null && room.getRoomName().startsWith("Temporada")) {
            // Modo Temporada: Usar qualquer dificuldade para garantir que pega questões da categoria exclusiva
            diffs.add("EASY");
            diffs.add("MEDIUM");
            diffs.add("HARD");
        } else {
            diffs.add(room.getDifficulty().name());
        }

        List<Long> seenIds = userQuestionHistoryRepository.findAnsweredQuestionIdsByUserId(room.getHost().getId());

        List<RoomPlayer> playersWithCategory = room.getPlayers().stream()
                .filter(p -> p.getAssignedCategory() != null)
                .collect(Collectors.toList());

        if (playersWithCategory.isEmpty()) {
            List<Long> catIds = room.getCategories().stream().map(Category::getId).collect(Collectors.toList());
            List<Question> fallback = new ArrayList<>();
            
            if (seenIds.isEmpty()) {
                fallback = questionRepository.findRandomQuestionsByDiff(catIds, diffs, org.springframework.data.domain.PageRequest.of(0, limit));
            } else {
                fallback = questionRepository.findUnseenRandomQuestionsByDiff(catIds, diffs, seenIds, org.springframework.data.domain.PageRequest.of(0, limit));
                if (fallback.isEmpty()) {
                    fallback = questionRepository.findRandomQuestionsByDiff(catIds, diffs, org.springframework.data.domain.PageRequest.of(0, limit));
                }
            }

            int idx = 0;
            for (Question q : fallback) {
                GameQuestion gq = new GameQuestion();
                gq.setGame(game);
                gq.setQuestion(q);
                gq.setOrderIndex(idx++);
                gameQuestionRepository.save(gq);
            }
            return;
        }

        Set<Long> used = new HashSet<>();
        List<GameQuestion> sequence = new ArrayList<>();
        int order = 0;

        List<Long> allCatIds = room.getCategories().stream().map(Category::getId).collect(Collectors.toList());
        List<Question> fallbackPool = new ArrayList<>();
        if (seenIds.isEmpty()) {
            fallbackPool = questionRepository.findRandomQuestionsByDiff(allCatIds, diffs, org.springframework.data.domain.PageRequest.of(0, 50));
        } else {
            fallbackPool = questionRepository.findUnseenRandomQuestionsByDiff(allCatIds, diffs, seenIds, org.springframework.data.domain.PageRequest.of(0, 50));
            if (fallbackPool.isEmpty()) {
                fallbackPool = questionRepository.findRandomQuestionsByDiff(allCatIds, diffs, org.springframework.data.domain.PageRequest.of(0, 50));
            }
        }

        outer: while (sequence.size() < limit) {
            boolean added = false;
            for (RoomPlayer rp : playersWithCategory) {
                if (sequence.size() >= limit)
                    break outer;
                Category cat = rp.getAssignedCategory();
                if (cat == null)
                    continue;
                
                List<Question> candidates;
                if (seenIds.isEmpty()) {
                    candidates = questionRepository.findRandomByCategoryAndDiff(cat.getId(), diffs, org.springframework.data.domain.PageRequest.of(0, 50));
                } else {
                    candidates = questionRepository.findUnseenByCategoryAndDiff(cat.getId(), diffs, seenIds, org.springframework.data.domain.PageRequest.of(0, 50));
                    if (candidates.isEmpty()) {
                        candidates = questionRepository.findRandomByCategoryAndDiff(cat.getId(), diffs, org.springframework.data.domain.PageRequest.of(0, 50));
                    }
                }

                Question chosen = null;
                for (Question q : candidates) {
                    if (!used.contains(q.getId())) {
                        chosen = q;
                        break;
                    }
                }
                if (chosen == null) {
                    for (Question q : fallbackPool) {
                        if (!used.contains(q.getId())) {
                            chosen = q;
                            break;
                        }
                    }
                }
                if (chosen != null) {
                    used.add(chosen.getId());
                    GameQuestion gq = new GameQuestion();
                    gq.setGame(game);
                    gq.setQuestion(chosen);
                    gq.setOrderIndex(order++);
                    gameQuestionRepository.save(gq);
                    sequence.add(gq);
                    added = true;
                }
            }
                if (!added)
                break; // evita loop infinito
        }
    }

    private void processGameFinishedMissions(Game game) {
        if (game.getRoom() == null || game.getRoom().getPlayers() == null) return;
        
        GameResultResponse results = getGameResults(game.getId());
        PlayerResultResponse winnerPlayer = results.getWinner();
        TeamResultResponse teamResult = results.getTeamResults();
        String winningTeam = teamResult != null ? teamResult.getWinnerTeam() : null;

        int entryFee = game.getRoom().getEntryFee() != null ? game.getRoom().getEntryFee() : 0;
        int totalPlayers = game.getRoom().getPlayers().size();
        int totalPot = (int) ((entryFee * totalPlayers) * 0.95); // 5% house edge

        double diffMultiplier = 1.0;
        if (game.getRoom().getDifficulty() != null) {
            switch(game.getRoom().getDifficulty().name()) {
                case "HARD": diffMultiplier = 2.0; break;
                case "MEDIUM": diffMultiplier = 1.5; break;
            }
        }

        // Determine winners
        Set<Long> winnerIds = new HashSet<>();
        if (game.getRoom().getGameMode() == GameMode.TEAM && winningTeam != null && !winningTeam.equals("DRAW")) {
            for (RoomPlayer player : game.getRoom().getPlayers()) {
                if (player.getTeam() != null && player.getTeam().name().equals(winningTeam)) {
                    winnerIds.add(player.getUser().getId());
                }
            }
        } else if (winnerPlayer != null && winnerPlayer.getUserId() != null) {
            winnerIds.add(winnerPlayer.getUserId());
        }

        int potPerWinner = winnerIds.isEmpty() ? 0 : totalPot / winnerIds.size();

        for (RoomPlayer player : game.getRoom().getPlayers()) {
            User user = player.getUser();
            if (user != null) {
                boolean isWinner = winnerIds.contains(user.getId());
                
                // Distribuição de XP e Elo
                int xpGained = (int) ((isWinner ? 50 : 10) * diffMultiplier);
                int eloChange = (int) ((isWinner ? 20 : -10) * diffMultiplier);
                int coinsEarned = isWinner ? potPerWinner : 0;

                // Em caso de empate absoluto (sem vencedores), devolvemos a aposta original
                if (winnerIds.isEmpty() && entryFee > 0) {
                    coinsEarned = entryFee;
                }

                gamificationService.addMatchRewards(user, coinsEarned, eloChange);
                
                // Add XP (since it's not in addMatchRewards yet)
                user.setXp((user.getXp() != null ? user.getXp() : 0) + xpGained);
                user.updateLevelBasedOnXp();
                userRepository.save(user);

                titleService.evaluateTitles(user);

                // Progressão de Missões
                try {
                    gamificationService.progressMission(user, "PLAY_ANY");
                    if (isWinner) gamificationService.progressMission(user, "WIN_ANY");
                    
                    if (game.getRoom().getGameMode() == GameMode.DUEL) {
                        gamificationService.progressMission(user, "PLAY_DUEL");
                        if (isWinner) gamificationService.progressMission(user, "WIN_DUEL");
                    } else if (game.getRoom().getGameMode() == GameMode.TEAM) {
                        if (isWinner) gamificationService.progressMission(user, "WIN_TEAM");
                    }
                } catch (Exception e) {
                    System.err.println("Erro ao progredir missões ao final do jogo: " + e.getMessage());
                }
            }
        }
    }
}
