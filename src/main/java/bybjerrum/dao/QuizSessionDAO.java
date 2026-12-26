package bybjerrum.dao;

import bybjerrum.entity.Contestant;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.Question;
import bybjerrum.entity.QuizPhase;
import bybjerrum.entity.QuizSession;
import bybjerrum.entity.User;
import io.javalin.http.BadRequestResponse;
import io.javalin.http.ForbiddenResponse;
import io.javalin.http.HttpResponseException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.hibernate.SessionFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiFunction;

@RequiredArgsConstructor
public class QuizSessionDAO {

    private static final int ROOM_CODE_COUNT = 10_000;
    private static final int ROOM_CODE_LOCK = 0x42515A52;
    private final EntityManagerFactory emf;

    public QuizSession create(QuizSession quizSession) {
        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            em.persist(quizSession);
            em.getTransaction().commit();
            return quizSession;
        }
    }

    public QuizSession getById(int id) {

        try (EntityManager em = emf.createEntityManager()) {

            QuizSession session = em.createQuery(
                            "SELECT DISTINCT q FROM QuizSession q " +
                                    "LEFT JOIN FETCH q.questions " +
                                    "WHERE q.id = :id",
                            QuizSession.class
                    )
                    .setParameter("id", id)
                    .getResultStream()
                    .findFirst()
                    .orElse(null);

            // Loads the answers while the EntityManager is still open,
            // so they can also be accessed after it closes.
            if (session != null) {
                for (Question question : session.getQuestions()) {
                    question.getAnswers().size();
                }
            }

            return session;
        }
    }

    public Long getQuestionIdForRound(int sessionId, int round) {
        try (var em = emf.createEntityManager()) {
            return em.createQuery("""
                    SELECT item.id FROM QuizSession q JOIN q.questions item
                    WHERE q.id = :id AND INDEX(item) = :position
                    """, Long.class)
                    .setParameter("id", sessionId)
                    .setParameter("position", round - 1)
                    .getResultStream().findFirst().orElse(null);
        }
    }

    public QuizSession update(QuizSession quizSession) {
        try (EntityManager em = emf.createEntityManager()) {
            em.getTransaction().begin();
            QuizSession updated = em.merge(quizSession);
            em.getTransaction().commit();
            return updated;
        }
    }

    public ContestantQuizSession createSingleplayer(QuizSession session, Contestant contestant, Long userId) {
        return emf.unwrap(SessionFactory.class).fromTransaction(em -> {
            User user = ContestantQuizSessionDAO.lockAccountForParticipation(em, userId);
            em.persist(contestant);
            em.persist(session);
            var participation = new ContestantQuizSession(contestant, session);
            participation.setUser(user);
            em.persist(participation);
            return participation;
        });
    }

    public ContestantQuizSession createMultiplayerRoom(QuizSession session, Contestant host, Long userId) {
        try (EntityManager em = emf.createEntityManager()) {
            var transaction = em.getTransaction();
            transaction.begin();
            try {
                User user = ContestantQuizSessionDAO.lockAccountForParticipation(em, userId);
                // Serialize allocations across application instances using this database.
                em.createNativeQuery("SELECT 1 FROM pg_advisory_xact_lock(:lock)", Integer.class)
                        .setParameter("lock", ROOM_CODE_LOCK).getSingleResult();
                String code = availableRoomCode(em);
                em.createQuery("""
                        UPDATE QuizSession q SET q.roomCode = null
                        WHERE q.roomCode = :code AND q.phase = :finished
                          AND (q.replayAvailable IS NULL OR q.replayAvailable = false)
                        """)
                        .setParameter("code", code).setParameter("finished", QuizPhase.FINISHED).executeUpdate();

                em.persist(host);
                session.setHostContestantId(host.getId());
                session.setRoomCode(code);
                em.persist(session);
                var participation = new ContestantQuizSession(host, session);
                participation.setUser(user);
                em.persist(participation);
                transaction.commit();
                return participation;
            } catch (RuntimeException e) {
                if (transaction.isActive()) transaction.rollback();
                throw e;
            }
        }
    }

    @FunctionalInterface
    public interface RoomQuestionSelection {
        List<Question> select(EntityManager em, QuizSession room, List<ContestantQuizSession> connectedPlayers);
    }

    static QuizSession lockRoom(EntityManager em, int sessionId) {
        // Lock the row before reading the phase, including when another transaction just started the room.
        var ids = em.createNativeQuery("SELECT id FROM quizsession WHERE id = :id FOR UPDATE", Integer.class)
                .setParameter("id", sessionId).getResultList();
        return ids.isEmpty() ? null : em.find(QuizSession.class, sessionId);
    }

    public <T> T withLockedRoomParticipants(int sessionId,
            BiFunction<QuizSession, List<ContestantQuizSession>, T> action) {
        return withLockedRoomParticipants(sessionId, (em, room, players) -> action.apply(room, players));
    }

    @FunctionalInterface
    public interface RoomAction<T> {
        T apply(EntityManager em, QuizSession room, List<ContestantQuizSession> players);
    }

    public <T> T withLockedRoomParticipants(int sessionId, RoomAction<T> action) {
        return emf.unwrap(SessionFactory.class).fromTransaction(em -> {
            QuizSession room = lockRoom(em, sessionId);
            return action.apply(em, room, room == null ? List.of() : ContestantQuizSessionDAO.getAllBySessionId(em, sessionId));
        });
    }

    public void abortMultiplayerRoom(int sessionId) {
        emf.unwrap(SessionFactory.class).inTransaction(em -> {
            QuizSession room = lockRoom(em, sessionId);
            if (room != null && room.getHostContestantId() != null &&
                    (!room.isFinished() || Boolean.TRUE.equals(room.getReplayAvailable()))) {
                room.setPhase(QuizPhase.FINISHED);
                room.setFinished(true);
                room.setRoomCode(null);
                room.setReplayAvailable(false);
            }
        });
    }

    public void closeAbandonedMultiplayerRooms() {
        emf.unwrap(SessionFactory.class).inTransaction(em -> {
            em.createMutationQuery("""
                UPDATE QuizSession q SET q.phase = :finished, q.finished = true, q.roomCode = null
                WHERE q.hostContestantId IS NOT NULL AND q.finished = false
                  AND (q.phase IS NULL OR q.phase <> :finished)
                """).setParameter("finished", QuizPhase.FINISHED).executeUpdate();
            em.createMutationQuery("UPDATE QuizSession q SET q.replayAvailable = false WHERE q.replayAvailable = true")
                    .executeUpdate();
        });
    }

    public record ReplayPlayer(String participantToken, Long userId, int participantId, Integer previousTeam) {}
    public record ReplayRoom(int sessionId, String roomCode, Map<String, ReplayPlayer> players) {}

    public ReplayRoom replayRoom(int sessionId, String hostToken, Set<String> connectedTokens) {
        return emf.unwrap(SessionFactory.class).fromTransaction(em -> {
            // Account deletion and admission lock accounts before rooms.
            var userIds = em.createQuery("""
                    SELECT DISTINCT p.user.id FROM ContestantQuizSession p
                    WHERE p.quizSession.id = :id AND p.user IS NOT NULL ORDER BY p.user.id
                    """, Long.class).setParameter("id", sessionId).getResultList();
            userIds.forEach(id -> em.find(User.class, id, LockModeType.PESSIMISTIC_READ));
            QuizSession previous = lockRoom(em, sessionId);
            if (previous == null || !Boolean.TRUE.equals(previous.getReplayAvailable())
                    || previous.getPhase() != QuizPhase.FINISHED || previous.getRoomCode() == null) {
                throw new BadRequestResponse("Quizrummet kan ikke genbruges.");
            }
            var players = ContestantQuizSessionDAO.getAllBySessionId(em, sessionId).stream()
                    .filter(player -> !player.isLeftGame() && connectedTokens.contains(player.getParticipantToken())).toList();
            if (players.stream().noneMatch(player -> hostToken.equals(player.getParticipantToken())
                    && player.getContestant().getId() == previous.getHostContestantId())) {
                throw new ForbiddenResponse("Kun værten kan starte en ny quiz.");
            }

            var next = new QuizSession(0, null, null);
            next.setHostContestantId(previous.getHostContestantId());
            next.setTeamCount(previous.getTeamCount());
            next.getTeamNames().addAll(previous.getTeamNames());
            next.setRoomCode(previous.getRoomCode());
            next.setRoomSeriesId(previous.getRoomSeriesId() == null ? previous.getId() : previous.getRoomSeriesId());
            next.setQuestions(new ArrayList<>());
            previous.setRoomCode(null);
            previous.setReplayAvailable(false);
            em.flush();
            em.persist(next);

            Map<String, ReplayPlayer> tokens = new HashMap<>();
            for (var player : players) {
                var participation = new ContestantQuizSession(player.getContestant(), next);
                participation.setUser(player.getUser());
                em.persist(participation);
                tokens.put(player.getParticipantToken(), new ReplayPlayer(participation.getParticipantToken(),
                        player.getUser() == null ? null : player.getUser().getId(), participation.getId(), player.getTeamNumber()));
            }
            return new ReplayRoom(next.getId(), next.getRoomCode(), tokens);
        });
    }

    public List<Long> previouslyPresentedQuestionIds(EntityManager em, QuizSession room) {
        if (room.getRoomSeriesId() == null) return List.of();
        return em.createQuery("""
                SELECT coalesce(item.originalId, item.id) FROM QuizSession q JOIN q.questions item
                WHERE (q.id = :series OR q.roomSeriesId = :series) AND q.id < :current
                ORDER BY q.id, INDEX(item)
                """, Long.class)
                .setParameter("series", room.getRoomSeriesId())
                .setParameter("current", room.getId())
                .getResultList();
    }

    public QuizSession startMultiplayerRoom(int sessionId, Set<String> connectedTokens, RoomQuestionSelection selection) {
        return startMultiplayerRoom(sessionId, connectedTokens, connectedTokens, selection);
    }

    public QuizSession startMultiplayerRoom(int sessionId, Set<String> connectedTokens, Set<String> retainedTokens,
                                             RoomQuestionSelection selection) {
        return emf.unwrap(SessionFactory.class).fromTransaction(em -> {
            QuizSession room = lockRoom(em, sessionId);
            var players = ContestantQuizSessionDAO.getAllBySessionId(em, sessionId);
            var connected = players.stream().filter(player -> connectedTokens.contains(player.getParticipantToken())).toList();
            List<Question> questions = selection.select(em, room, connected);
            ContestantQuizSessionDAO.removeParticipants(em, players.stream()
                    .filter(player -> !retainedTokens.contains(player.getParticipantToken())).toList());
            room.setQuestions(questions);
            room.setPhase(QuizPhase.QUESTION);
            questions.getFirst().getAnswers().size();
            return room;
        });
    }

    private String availableRoomCode(EntityManager em) {
        var activeCodes = new HashSet<>(em.createQuery(
                        "SELECT q.roomCode FROM QuizSession q WHERE q.roomCode IS NOT NULL "
                                + "AND (q.phase IS NULL OR q.phase <> :finished OR q.replayAvailable = true)", String.class)
                .setParameter("finished", QuizPhase.FINISHED).getResultList());
        int start = ThreadLocalRandom.current().nextInt(ROOM_CODE_COUNT);
        for (int i = 0; i < ROOM_CODE_COUNT; i++) {
            String code = String.format(Locale.ROOT, "%04d", (start + i) % ROOM_CODE_COUNT);
            if (!activeCodes.contains(code)) return code;
        }
        throw new HttpResponseException(503, "No room code available", Map.of("code", "NO_ROOM_CODE_AVAILABLE"));
    }

    public QuizSession getByRoomCode(String roomCode) {
        try (EntityManager em = emf.createEntityManager()) {
            return em.createQuery(
                            "SELECT q FROM QuizSession q WHERE q.roomCode = :roomCode",
                            QuizSession.class
                    )
                    .setParameter("roomCode", roomCode)
                    .getResultStream()
                    .findFirst()
                    .orElse(null);
        }
    }

}
