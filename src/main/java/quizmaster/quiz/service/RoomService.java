package quizmaster.quiz.service;

import lombok.RequiredArgsConstructor;
import quizmaster.quiz.dto.CategoryDistributionStatsResponse;
import quizmaster.quiz.dto.CategoryResponse;
import quizmaster.quiz.dto.AssignCategoryParams;
import quizmaster.quiz.dto.CreateRoomRequest;
import quizmaster.quiz.dto.GameEventMessage;
import quizmaster.quiz.dto.GameResponse;
import quizmaster.quiz.dto.PlayerResponse;
import quizmaster.quiz.dto.RoomResponse;
import quizmaster.quiz.dto.UpdateRoomRequest;
import quizmaster.quiz.models.Category;
import quizmaster.quiz.enums.GameMode;
import quizmaster.quiz.enums.GameStatus;
import quizmaster.quiz.enums.RoomStatus;
import quizmaster.quiz.enums.Team;
import quizmaster.quiz.models.Game;
import quizmaster.quiz.models.Room;
import quizmaster.quiz.models.RoomPlayer;
import quizmaster.quiz.models.User;
import quizmaster.quiz.repository.GameRepository;
import quizmaster.quiz.repository.RoomPlayerRepository;
import quizmaster.quiz.repository.RoomRepository;
import quizmaster.quiz.repository.UserRepository;
import quizmaster.quiz.repository.UserSeasonProgressRepository;

import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.scheduling.annotation.Scheduled;


import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional
public class RoomService {
    
    private final RoomRepository roomRepository;
    private final RoomPlayerRepository roomPlayerRepository;
    private final UserRepository userRepository;
    private final UserSeasonProgressRepository progressRepository;
    private final GameRepository gameRepository;
    private final CategoryService categoryService;
    private final RoomEventsPublisher roomEventsPublisher;
    private final GameService gameService;
    // WebSocket: broadcast de eventos em tempo real para todos os clientes
    private final SimpMessagingTemplate messagingTemplate;

    public RoomResponse createRoom(CreateRoomRequest request, Long hostId) {
        // Verificar se o usuário existe
        User host = userRepository.findById(hostId)
            .orElseThrow(() -> new RuntimeException("Host não encontrado"));
            
        int entryFee = (request.getEntryFee() != null) ? request.getEntryFee() : 0;
        if (entryFee > 0 && entryFee < 50) {
            throw new RuntimeException("A aposta mínima é 50 moedas");
        }
        if (host.getCoins() < entryFee) {
            throw new RuntimeException("Saldo de moedas insuficiente para criar a sala com esta aposta");
        }
        
        if (host.getEnergy() == null || host.getEnergy() < 10) {
            throw new RuntimeException("Energia insuficiente para criar a sala. (Custo: 10)");
        }
        
        if (entryFee > 0) {
            host.setCoins(host.getCoins() - entryFee);
        }
        
        host.setEnergy(host.getEnergy() - 10);
        userRepository.save(host);
        
        // Criar a sala
        Room room = new Room();
        room.setRoomName(request.getRoomName());
        room.setRoomCode(generateRoomCode());
        room.setHost(host);
        room.setPassword(request.getPassword());
        room.setGameMode(request.getGameMode());
        room.setDifficulty(request.getDifficulty());
        room.setMaxPlayers(request.getMaxPlayers());
        int teamCount = (request.getTeamCount() != null) ? Math.max(2, Math.min(6, request.getTeamCount())) : 2;
        room.setTeamCount(teamCount);
        room.setQuestionTime(request.getQuestionTime());
        room.setQuestionCount(request.getQuestionCount());
        room.setEntryFee((request.getEntryFee() != null) ? request.getEntryFee() : 0);
        
        // Processar categoryIds e buscar as categorias
        if (request.getCategoryIds() != null && !request.getCategoryIds().isEmpty()) {
            List<Category> categories = new ArrayList<>();
            for (Long categoryId : request.getCategoryIds()) {
                Category category = categoryService.getCategoryById(categoryId)
                        .orElseThrow(() -> new RuntimeException("Categoria não encontrada: " + categoryId));
                categories.add(category);
            }
            room.setCategories(categories);
        }
        
        room.setAssignmentType(request.getAssignmentType());
        room.setCategoryAssignmentMode(request.getCategoryAssignmentMode());
        room.setAllowSpectators(request.getAllowSpectators());
        room.setEnableChat(request.getEnableChat());
        room.setShowRealTimeRanking(request.getShowRealTimeRanking());
        room.setAllowReconnection(request.getAllowReconnection());
        room.setStatus(RoomStatus.WAITING);
        room.setCreatedAt(LocalDateTime.now());
        
        // ✅ CORREÇÃO: Inicializar lista antes de salvar
        room.setPlayers(new ArrayList<>());
        
        // Salvar a sala primeiro
        Room savedRoom = roomRepository.save(room);
        
        // ✅ NOVO: Adicionar o host como jogador da sala
        RoomPlayer hostPlayer = new RoomPlayer();
        hostPlayer.setRoom(savedRoom);
        hostPlayer.setUser(host);
        hostPlayer.setIsReady(false);  // ✅ CORREÇÃO: Host já está pronto
        hostPlayer.setIsHost(true);
        hostPlayer.setJoinedAt(LocalDateTime.now());

        roomPlayerRepository.save(hostPlayer);
        
        // ✅ IMPORTANTE: Recarregar a sala para ter a lista atualizada
        savedRoom = roomRepository.findById(savedRoom.getId()).orElse(savedRoom);
        
        return convertToRoomResponse(savedRoom);
    }

    public RoomResponse getRoomByCode(String roomCode) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        return convertToRoomResponse(room);
    }

    public List<RoomResponse> getAllRooms(String status) {
        return roomRepository.findByStatus(RoomStatus.valueOf(status.toUpperCase())).stream()
                .map(this::convertToRoomResponse)
                .collect(Collectors.toList());
    }

    public RoomResponse joinRoom(String roomCode, Long userId, String password) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        if (room.getStatus() != RoomStatus.WAITING) {
            throw new RuntimeException("Sala não está disponível para novos jogadores");
        }

        if (room.getPlayers().size() >= room.getMaxPlayers()) {
            throw new RuntimeException("Sala está cheia");
        }

        if (room.getPassword() != null && !room.getPassword().equals(password)) {
            throw new RuntimeException("Senha incorreta");
        }

        // Verificar se o usuário já está na sala
        boolean alreadyInRoom = room.getPlayers().stream()
                .anyMatch(p -> p.getUser().getId().equals(userId));
        
        if (alreadyInRoom) {
            throw new RuntimeException("Usuário já está na sala");
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("Usuário não encontrado"));

        // Verificar e deduzir energia (custo: 10 por partida online)
        if (user.getEnergy() == null || user.getEnergy() < 10) {
            throw new RuntimeException("Energia insuficiente para entrar na sala. (Custo: 10)");
        }
        user.setEnergy(user.getEnergy() - 10);
        userRepository.save(user);

        int entryFee = room.getEntryFee() != null ? room.getEntryFee() : 0;
        if (entryFee > 0) {
            if (user.getCoins() < entryFee) {
                // Reembolsar energia se não tiver moedas para a aposta
                user.setEnergy(user.getEnergy() + 10);
                userRepository.save(user);
                throw new RuntimeException("Saldo insuficiente para pagar a aposta desta sala");
            }
            user.setCoins(user.getCoins() - entryFee);
            userRepository.save(user);
        }

        RoomPlayer roomPlayer = new RoomPlayer();
        roomPlayer.setRoom(room);
        roomPlayer.setUser(user);
        roomPlayer.setIsReady(false); // Mudança aqui
        roomPlayer.setIsHost(false);  // Adicione esta linha
        roomPlayer.setJoinedAt(LocalDateTime.now());

        roomPlayerRepository.save(roomPlayer);

        return convertToRoomResponse(room);
    }

    public void leaveRoom(String roomCode, Long userId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        RoomPlayer roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(userId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não encontrado na sala"));

        // Se a sala estiver em WAITING, reembolsar a aposta e a energia
        if (room.getStatus() == RoomStatus.WAITING) {
            User user = roomPlayer.getUser();
            // Reembolsar moedas da aposta
            if (room.getEntryFee() != null && room.getEntryFee() > 0) {
                user.setCoins(user.getCoins() + room.getEntryFee());
            }
            // Reembolsar energia consumida ao entrar
            if (user.getEnergy() != null) {
                user.setEnergy(Math.min(100, user.getEnergy() + 10));
            }
            userRepository.save(user);
        }

        // Remove o jogador da lista em memória para evitar erro de cascade do Hibernate
        room.getPlayers().remove(roomPlayer);
        roomPlayerRepository.delete(roomPlayer);

        // Se o host saiu, transferir para próximo jogador
        if (room.getHost().getId().equals(userId)) {
            transferHostToNextPlayer(room, userId);
        }

        // Se a sala ficou vazia, deletar
        if (room.getPlayers().isEmpty()) {
            roomRepository.delete(room);
        }
    }

    public void assignTeam(String roomCode, Long userId, String team) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        
        RoomPlayer roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(userId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não encontrado na sala"));
        
        try {
            roomPlayer.setTeam(Team.valueOf(team.toUpperCase()));
            roomPlayerRepository.save(roomPlayer);
        } catch (IllegalArgumentException e) {
            throw new RuntimeException("Time inválido: " + team);
        }
    }

    public void toggleReady(String roomCode, Long userId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        
        RoomPlayer roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(userId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não encontrado na sala"));
        
        roomPlayer.setIsReady(!roomPlayer.getIsReady()); // Mudança aqui
        roomPlayerRepository.save(roomPlayer);
    }

    public void kickPlayer(String roomCode, Long targetUserId, Long hostId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        if (!room.getHost().getId().equals(hostId)) {
            throw new RuntimeException("Apenas o host pode expulsar jogadores");
        }

        RoomPlayer roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(targetUserId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não encontrado na sala"));

        // Reembolsar aposta se ainda estiver em WAITING
        if (room.getStatus() == RoomStatus.WAITING && room.getEntryFee() != null && room.getEntryFee() > 0) {
            User user = roomPlayer.getUser();
            user.setCoins(user.getCoins() + room.getEntryFee());
            userRepository.save(user);
        }

        roomPlayerRepository.delete(roomPlayer);
    }

    public RoomResponse updateRoomSettings(String roomCode, UpdateRoomRequest request, Long hostId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        if (!room.getHost().getId().equals(hostId)) {
            throw new RuntimeException("Apenas o host pode alterar configurações da sala");
        }

        if (request.getName() != null) room.setRoomName(request.getName());
        if (request.getMaxPlayers() != null) room.setMaxPlayers(request.getMaxPlayers());
        if (request.getGameMode() != null) room.setGameMode(GameMode.valueOf(request.getGameMode().toUpperCase()));
        if (request.getPassword() != null) room.setPassword(request.getPassword());

        room = roomRepository.save(room);
        return convertToRoomResponse(room);
    }

    public GameResponse startGame(String roomCode, Long hostId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        if (!room.getHost().getId().equals(hostId)) {
            throw new RuntimeException("Apenas o host pode iniciar o jogo");
        }

        boolean isSolo = room.getGameMode() == GameMode.CLASSIC;
        if (room.getPlayers() == null || (!isSolo && room.getPlayers().size() < 2)) {
            throw new RuntimeException("É necessário pelo menos 2 jogadores para iniciar o jogo");
        }

        boolean allReady = room.getPlayers().stream()
                .allMatch(player -> player.getIsReady());
        
        if (!allReady) {
            throw new RuntimeException("Nem todos os jogadores estão prontos");
        }

        // NEW: alinhar com o app - STARTING + startsAt para sincronizar countdown
        LocalDateTime startsAt = LocalDateTime.now().plusSeconds(3);
        room.setStatus(RoomStatus.STARTING);
        room.setStartsAt(startsAt);
        roomRepository.save(room);

        // Criar o jogo e gerar perguntas usando o GameService
        Game game = gameService.startGame(room);

        // --- Notificar via SSE (legado, mantido para compatibilidade) ---
        roomEventsPublisher.publishRoomStarted(room.getRoomCode(), startsAt, game.getId());

        // --- Notificar via WebSocket STOMP (principal) ---
        // Construir lista de categorias por jogador para que cada cliente descubra a sua
        List<Map<String, Object>> playerCategories = room.getPlayers().stream()
                .map(rp -> {
                    Map<String, Object> entry = new HashMap<>();
                    entry.put("userId", rp.getUser().getId());
                    // Prioridade: assignedCategory > preferredCategory > null
                    Category cat = rp.getAssignedCategory() != null
                            ? rp.getAssignedCategory()
                            : rp.getPreferredCategory();
                    entry.put("categoryId", cat != null ? cat.getId() : null);
                    entry.put("categoryName", cat != null ? cat.getName() : null);
                    return entry;
                })
                .collect(Collectors.toList());

        long startsAtMs = startsAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();

        GameEventMessage wsEvent = new GameEventMessage();
        wsEvent.setType("GAME_STARTED");
        wsEvent.setRoomCode(room.getRoomCode());
        wsEvent.setGameId(game.getId());
        wsEvent.setStartsAt(startsAtMs);
        wsEvent.setPlayerCategories(playerCategories);
        // Broadcast para todos os jogadores subscritos na sala
        messagingTemplate.convertAndSend("/topic/room/" + room.getRoomCode(), wsEvent);

        // Resposta REST (para o host)
        GameResponse response = new GameResponse();
        response.setGameId(game.getId());
        response.setRoomCode(room.getRoomCode());
        response.setStatus(game.getStatus().toString());
        response.setCurrentQuestionIndex(0);
        response.setTotalQuestions(room.getQuestionCount());
        response.setGameMode(room.getGameMode().toString());
        response.setDifficulty(room.getDifficulty().toString());
        response.setStartTime(game.getStartedAt().atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli());
        return response;
    }

    public void playAgain(String roomCode, Long userId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        room.setStatus(RoomStatus.WAITING);
        room.setStartsAt(null);
        
        for (RoomPlayer player : room.getPlayers()) {
            player.setIsReady(false);
            if (player.getUser().getId().equals(userId)) {
                player.setIsReady(true);
            }
            player.setAssignedCategory(null);
            roomPlayerRepository.save(player);
        }
        
        roomRepository.save(room);
        
        GameEventMessage wsEvent = new GameEventMessage();
        wsEvent.setType("RETURN_TO_LOBBY");
        wsEvent.setRoomCode(room.getRoomCode());
        wsEvent.setPlayerCategories(new ArrayList<>());
        messagingTemplate.convertAndSend("/topic/room/" + room.getRoomCode(), wsEvent);
    }

    public void requestRematch(String roomCode, Long userId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        RoomPlayer requester = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(userId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não encontrado na sala"));

        GameEventMessage wsEvent = new GameEventMessage();
        wsEvent.setType("REMATCH_REQUEST");
        wsEvent.setRoomCode(roomCode);
        wsEvent.setRequesterName(requester.getUser().getUsername());
        messagingTemplate.convertAndSend("/topic/room/" + roomCode, wsEvent);
    }

    private void transferHostToNextPlayer(Room room, Long currentHostId) {
        List<RoomPlayer> otherPlayers = room.getPlayers().stream()
                .filter(p -> !p.getUser().getId().equals(currentHostId))
                .collect(Collectors.toList());

        if (!otherPlayers.isEmpty()) {
            User newHost = otherPlayers.get(0).getUser();
            room.setHost(newHost);
            roomRepository.save(room);
        }
    }

    private String generateRoomCode() {
        String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        Random random = new Random();
        StringBuilder code = new StringBuilder();
        
        do {
            code.setLength(0);
            for (int i = 0; i < 6; i++) {
                code.append(chars.charAt(random.nextInt(chars.length())));
            }
        } while (roomRepository.findByRoomCode(code.toString()).isPresent());
        
        return code.toString();
    }

    private RoomResponse convertToRoomResponse(Room room) {
        RoomResponse response = new RoomResponse();
        response.setId(room.getId());
        response.setRoomName(room.getRoomName());
        response.setRoomCode(room.getRoomCode());
        
        // ✅ CORREÇÃO: Use setHostName()
        response.setHostName(room.getHost() != null ? room.getHost().getUsername() : null);
        
        // map enums to objects
        response.setGameMode(room.getGameMode());
        response.setDifficulty(room.getDifficulty());
        response.setMaxPlayers(room.getMaxPlayers());
        response.setTeamCount(room.getTeamCount() != null ? room.getTeamCount() : 2);
        response.setQuestionTime(room.getQuestionTime());
        response.setQuestionCount(room.getQuestionCount());
        
        // Converter categorias para CategoryResponse
        if (room.getCategories() != null) {
            List<CategoryResponse> categoryResponses = room.getCategories().stream()
                    .map(CategoryResponse::fromEntity)
                    .collect(Collectors.toList());
            response.setCategories(categoryResponses);
        }
        
        response.setAssignmentType(room.getAssignmentType());
        response.setCategoryAssignmentMode(room.getCategoryAssignmentMode());
        // status como string
        response.setStatus(room.getStatus());
        response.setCreatedAt(room.getCreatedAt());
        response.setAllowSpectators(room.getAllowSpectators());
        response.setEnableChat(room.getEnableChat());
        response.setAssignmentType(room.getAssignmentType());
        response.setShowRealTimeRanking(room.getShowRealTimeRanking());
        response.setAllowReconnection(room.getAllowReconnection());
        response.setIsPrivate(room.getPassword() != null);
        response.setEntryFee(room.getEntryFee());
        
        // players -> PlayerResponse
        if (room.getPlayers() != null) {
            response.setCurrentPlayers(room.getPlayers().size());
            List<PlayerResponse> players = room.getPlayers().stream()
                .map(this::convertToPlayerResponse)
                .collect(Collectors.toList());
            response.setPlayers(players);
        } else {
            response.setCurrentPlayers(0);
            response.setPlayers(new ArrayList<>());
        }

        // NEW: startsAt como LocalDateTime
        response.setStartsAt(room.getStartsAt());
        
        return response;
    }
    
    private PlayerResponse convertToPlayerResponse(RoomPlayer roomPlayer) {
        if (roomPlayer == null) return null;
        
        PlayerResponse response = new PlayerResponse();
        response.setUserId(roomPlayer.getUser().getId());
        response.setUsername(roomPlayer.getUser().getUsername());
        response.setAvatar(roomPlayer.getUser().getAvatar());
        response.setIsReady(roomPlayer.getIsReady()); // Mudança aqui
        response.setTeam(roomPlayer.getTeam());
        response.setPreferredCategory(roomPlayer.getPreferredCategory());
        response.setAssignedCategory(roomPlayer.getAssignedCategory());
        response.setIsHost(roomPlayer.getIsHost()); // Mudança aqui
        // isLeader removed — use isHost only
        
        // Cosmetics and Progression
        response.setActiveTitleId(roomPlayer.getUser().getActiveTitleId());
        response.setActiveBannerId(roomPlayer.getUser().getActiveBannerId());
        response.setActivePhraseId(roomPlayer.getUser().getActivePhraseId());
        response.setActiveAvatarId(roomPlayer.getUser().getActiveAvatarId());
        response.setActiveFrameId(roomPlayer.getUser().getActiveFrameId());
        response.setActiveEmoteId(roomPlayer.getUser().getActiveEmoteId());
        response.setLevel(roomPlayer.getUser().getLevel());
        response.setEloPoints(roomPlayer.getUser().getEloPoints());
        response.setIsVip(progressRepository.existsByUserIdAndSeason_ActiveTrueAndIsPremiumPassTrue(roomPlayer.getUser().getId()));

        return response;
    }
    
    public void deleteRoom(String roomCode, Long hostId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        if (!room.getHost().getId().equals(hostId)) {
            throw new RuntimeException("Apenas o host pode deletar a sala");
        }

        roomRepository.delete(room);
    }
    
    public List<PlayerResponse> getRoomPlayers(String roomCode) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        
        return room.getPlayers().stream()
                .map(this::convertToPlayerResponse)
                .collect(Collectors.toList());
    }
    
    // Novos métodos para atribuição de disciplinas
    
    public void assignCategoryToPlayer(String roomCode, Long playerId, Long categoryId) {
        AssignCategoryParams params = new AssignCategoryParams();
        params.setRoomCode(roomCode);
        params.setPlayerId(playerId);
        params.setCategoryId(categoryId);
        assignCategoryToPlayer(params);
    }
    
    // Novo método: usa DTO de parâmetro para padronização
    public void assignCategoryToPlayer(AssignCategoryParams params) {
        String roomCode = params.getRoomCode();
        Long playerId = params.getPlayerId();
        Long categoryId = params.getCategoryId();

        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        RoomPlayer roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(playerId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não encontrado na sala"));

        // Só exige equipe no modo TEAM
        if (room.getGameMode() == GameMode.TEAM && roomPlayer.getTeam() == null) {
            throw new RuntimeException("Jogador deve estar em uma equipe antes de selecionar disciplina");
        }

        Category category = categoryService.getCategoryById(categoryId)
                .orElseThrow(() -> new RuntimeException("Categoria não encontrada"));

        if (!isCategoryAvailableForTeam(room, category, roomPlayer.getTeam())) {
            throw new RuntimeException("Esta disciplina já está ocupada por outro jogador da sua equipe");
        }

        if (!room.getCategories().contains(category)) {
            throw new RuntimeException("Disciplina não disponível nesta sala");
        }

        roomPlayer.setAssignedCategory(category);
        roomPlayerRepository.save(roomPlayer);
    }
    
  
  
    public void distributeCategoriesAutomatically(String roomCode, Long hostId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        
        if (!room.getHost().getId().equals(hostId)) {
            throw new RuntimeException("Apenas o host pode distribuir disciplinas automaticamente");
        }
        
        // Limpar atribuições anteriores
        room.getPlayers().forEach(player -> {
            player.setAssignedCategory(null);
            roomPlayerRepository.save(player);
        });
        
        // Distribuir disciplinas de forma balanceada
        Random random = new Random();
        List<Category> availableCategories = new ArrayList<>(room.getCategories());
        
        if (room.getGameMode() != null && room.getGameMode() == GameMode.TEAM) {
            // Distribuir disciplinas de forma independente para cada equipa ativa (A..F)
            for (Team team : Team.values()) {
                List<RoomPlayer> teamPlayers = room.getPlayers().stream()
                        .filter(p -> p.getTeam() == team)
                        .collect(Collectors.toList());
                if (!teamPlayers.isEmpty()) {
                    distributeCategoriesToTeam(teamPlayers, new ArrayList<>(availableCategories), random);
                }
            }
            
            // Para acautelar jogadores que por ventura ainda não tenham equipa (apesar de ser modo Team)
            List<RoomPlayer> noTeamPlayers = room.getPlayers().stream()
                    .filter(p -> p.getTeam() == null)
                    .collect(Collectors.toList());
            if (!noTeamPlayers.isEmpty()) {
                distributeCategoriesToTeam(noTeamPlayers, new ArrayList<>(availableCategories), random);
            }
        } else {
            // Em modos sem equipa (DUEL, FFA, etc), distribuir para todos os jogadores
            distributeCategoriesToTeam(new ArrayList<>(room.getPlayers()), availableCategories, random);
        }
    }
    
    private void distributeCategoriesToTeam(List<RoomPlayer> teamPlayers, List<Category> availableCategories, Random random) {
        for (RoomPlayer player : teamPlayers) {
            if (!availableCategories.isEmpty()) {
                int categoryIndex = random.nextInt(availableCategories.size());
                Category selectedCategory = availableCategories.get(categoryIndex);

                player.setAssignedCategory(selectedCategory);
                roomPlayerRepository.save(player);

                // Remover categoria da lista para que não seja atribuída novamente para a mesma equipe
                // mas mantê-la disponível para a outra equipe
                // availableCategories.remove(categoryIndex); // Comentado para permitir que ambas as equipes usem a mesma disciplina
            }
        }
    }
    
    private boolean isCategoryAvailableForTeam(Room room, Category category, Team team) {
        return room.getPlayers().stream()
                .filter(p -> p.getTeam() == team)
                .noneMatch(p -> category.equals(p.getAssignedCategory()));
    }
    
    public CategoryDistributionStatsResponse getCategoryDistributionStats(String roomCode) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        
        CategoryDistributionStatsResponse response = new CategoryDistributionStatsResponse();
        Map<Category, CategoryDistributionStatsResponse.CategoryTeamStats> distribution = new HashMap<>();
        
        for (Category category : room.getCategories()) {
            int teamAPlayers = (int) room.getPlayers().stream()
                    .filter(p -> p.getTeam() == Team.A && category.equals(p.getAssignedCategory()))
                    .count();
            
            int teamBPlayers = (int) room.getPlayers().stream()
                    .filter(p -> p.getTeam() == Team.B && category.equals(p.getAssignedCategory()))
                    .count();
            
            CategoryDistributionStatsResponse.CategoryTeamStats stats = 
                    new CategoryDistributionStatsResponse.CategoryTeamStats(teamAPlayers, teamBPlayers, teamAPlayers + teamBPlayers);
            
            distribution.put(category, stats);
        }
        
        response.setDistribution(distribution);
        return response;
    }
    
    public List<Category> getAvailableCategoriesForPlayer(String roomCode, Long playerId) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        
        RoomPlayer roomPlayer = room.getPlayers().stream()
                .filter(p -> p.getUser().getId().equals(playerId))
                .findFirst()
                .orElseThrow(() -> new RuntimeException("Jogador não encontrado na sala"));
        
        if (roomPlayer.getTeam() == null) {
            return new ArrayList<>();
        }
        
        // Obter disciplinas já ocupadas pela equipe do jogador
        List<Category> occupiedCategories = room.getPlayers().stream()
                .filter(p -> p.getTeam() == roomPlayer.getTeam())
                .map(RoomPlayer::getAssignedCategory)
                .filter(category -> category != null)
                .collect(Collectors.toList());
        
        // Retornar disciplinas disponíveis (não ocupadas pela equipe)
        return room.getCategories().stream()
                .filter(category -> !occupiedCategories.contains(category))
                .collect(Collectors.toList());
    }
    
    public boolean areAllCategoriesAssigned(String roomCode) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));
        
        List<RoomPlayer> playersWithTeams = room.getPlayers().stream()
                .filter(p -> p.getTeam() != null)
                .collect(Collectors.toList());
        
        if (playersWithTeams.isEmpty()) {
            return false;
        }
        
        return playersWithTeams.stream()
                .allMatch(p -> p.getAssignedCategory() != null);
    }

    public void addBotsToRoom(String roomCode, Long hostId, int count) {
        Room room = roomRepository.findByRoomCode(roomCode)
                .orElseThrow(() -> new RuntimeException("Sala não encontrada"));

        if (!room.getHost().getId().equals(hostId)) {
            throw new RuntimeException("Apenas o host pode adicionar bots");
        }

        if (room.getStatus() != RoomStatus.WAITING) {
            throw new RuntimeException("Sala não está em espera");
        }

        for (int i = 1; i <= count; i++) {
            User bot = new User();
            long t = System.currentTimeMillis() % 10000;
            bot.setUsername("Bot_" + i + "_" + t);
            bot.setEmail("bot_" + i + "_" + t + "@test.com");
            bot = userRepository.save(bot);

            RoomPlayer roomPlayer = new RoomPlayer();
            roomPlayer.setRoom(room);
            roomPlayer.setUser(bot);
            roomPlayer.setIsReady(true);
            roomPlayer.setIsHost(false);
            roomPlayer.setJoinedAt(LocalDateTime.now());
            
            if (room.getGameMode() == GameMode.TEAM) {
                int activeTeams = (room.getTeamCount() != null && room.getTeamCount() >= 2)
                        ? Math.min(room.getTeamCount(), Team.values().length)
                        : 2;
                Team chosenTeam = Team.A;
                long minCount = Long.MAX_VALUE;
                for (int tIdx = 0; tIdx < activeTeams; tIdx++) {
                    Team candidate = Team.values()[tIdx];
                    long c = room.getPlayers().stream().filter(p -> p.getTeam() == candidate).count();
                    if (c < minCount) {
                        minCount = c;
                        chosenTeam = candidate;
                    }
                }
                roomPlayer.setTeam(chosenTeam);
            }
            
            roomPlayerRepository.save(roomPlayer);
            room.getPlayers().add(roomPlayer);
        }

        // Notify room updated
        List<Map<String, Object>> emptyList = new ArrayList<>();
        GameEventMessage wsEvent = new GameEventMessage();
        wsEvent.setType("ROOM_UPDATED");
        wsEvent.setRoomCode(room.getRoomCode());
        wsEvent.setPlayerCategories(emptyList);
        messagingTemplate.convertAndSend("/topic/room/" + room.getRoomCode(), wsEvent);
    }

    // Lixeiro Supremo: Roda a cada 30 minutos para apagar salas inativas (com mais de 1 hora sem finalizar jogo)
    @Scheduled(fixedRate = 1800000)
    public void cleanupAbandonedRooms() {
        LocalDateTime timeLimit = LocalDateTime.now().minusHours(1);
        List<Room> abandonedRooms = roomRepository.findAbandonedRooms(timeLimit);
        
        if (!abandonedRooms.isEmpty()) {
            System.out.println("Lixeiro Automático encontrou " + abandonedRooms.size() + " sala(s) abandonada(s) (Ghosts). Realizando faxina...");
            roomRepository.deleteAll(abandonedRooms);
        }
    }
}