package bybjerrum.service;

import bybjerrum.dto.TeamSetupDTO;
import bybjerrum.dto.TeamSetupDTO.Team;
import bybjerrum.entity.Contestant;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.QuizSession;
import bybjerrum.service.QuizService.Standing;
import io.javalin.http.BadRequestResponse;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TeamServiceTest {
    private final QuizSession room = new QuizSession();

    private ContestantQuizSession player(int id, String name) {
        var player = new ContestantQuizSession(new Contestant(name), room);
        player.setId(id);
        return player;
    }

    private static Team team(int number, String name, Integer... ids) {
        return new Team(number, name, Arrays.asList(ids));
    }

    private static TeamSetupDTO setup(Team... teams) {
        return new TeamSetupDTO(Arrays.asList(teams));
    }

    @Test
    void ordinaryMultiplayerDoesNotAcceptAssignments() {
        var players = List.of(player(7, "Anna"), player(8, "Søren"));
        TeamService.initialize(room, null);
        TeamService.assign(room, players, null);
        assertNull(room.getTeamCount());
        assertTrue(room.getTeamNames().isEmpty());
        assertThrows(BadRequestResponse.class, () -> TeamService.assign(room, players,
                setup(team(1, "Rød", 7), team(2, "Blå", 8))));
    }

    @Test
    void rejectsInvalidCountsAtCreation() {
        for (int count : List.of(-1, 0, 1, 9, 16)) {
            assertThrows(BadRequestResponse.class, () -> TeamService.initialize(room, count));
        }
        assertNull(room.getTeamCount());
        assertTrue(room.getTeamNames().isEmpty());
    }

    @Test
    void eightTeamsAccommodateSixteenPlayersAndShareFirstPlaceAtZero() {
        TeamService.initialize(room, 8);
        var players = new ArrayList<ContestantQuizSession>();
        var teams = new ArrayList<Team>();
        for (int i = 1; i <= 8; i++) {
            players.add(player(i, "Spiller " + i));
            players.add(player(i + 8, "Spiller " + (i + 8)));
            assertEquals("Hold " + i, room.getTeamNames().get(i - 1));
            teams.add(team(i, "Hold " + i, i, i + 8));
        }
        TeamService.assign(room, players, new TeamSetupDTO(teams));
        var rows = TeamService.standings(room, players, Set.of());
        assertEquals(8, rows.size());
        for (var row : rows) {
            assertEquals(1, row.rank());
            assertEquals(0, row.score());
            assertEquals(2, row.members().size());
        }
    }

    @Test
    void acceptsUnevenTeamsInAnyOrderAndTrimsNamesBeforeCountingCodePoints() {
        TeamService.initialize(room, 2);
        var players = List.of(player(17, "Anna"), player(22, "Søren"), player(9, "Lise"));
        String name = "🏆".repeat(15);
        TeamService.assign(room, players, setup(team(2, "  A  ", 22), team(1, "\u00A0" + name + " ", 9, 17)));
        assertEquals(List.of(name, "A"), room.getTeamNames());
        assertEquals(List.of(1, 2, 1), players.stream().map(ContestantQuizSession::getTeamNumber).toList());
    }

    @Test
    void rejectsBlankLongDuplicateOrInvalidNames() {
        TeamService.initialize(room, 2);
        var players = List.of(player(1, "Anna"), player(2, "Søren"));
        for (String invalid : Arrays.asList(null, "", "   ", "\u00A0", "B".repeat(16), "A\nB", " blå ")) {
            assertThrows(BadRequestResponse.class, () -> TeamService.assign(room, players,
                    setup(team(1, "BLÅ", 1), team(2, invalid, 2))));
        }
    }

    @Test
    void invalidOrStaleDistributionLeavesTheRoomUnchanged() {
        TeamService.initialize(room, 2);
        var players = List.of(player(1, "Anna"), player(2, "Søren"), player(3, "Lise"));
        var first = team(1, "Rød", 1);
        var second = team(2, "Blå", 2, 3);
        for (var invalid : Arrays.asList(null, new TeamSetupDTO(null), setup(first), setup(first, second, team(3, "Grøn")),
                setup(first, null), setup(team(0, "Rød", 1), second), setup(first, team(3, "Blå", 2, 3)),
                setup(first, team(1, "Blå", 2, 3)), setup(first, new Team(2, "Blå", null)),
                setup(team(1, "Rød", 1, 2, 3), team(2, "Blå")), setup(first, team(2, "Blå", 2, null)),
                setup(first, team(2, "Blå", 2)), setup(first, team(2, "Blå", 2, 4)),
                setup(first, team(2, "Blå", 2, 3, 4)), setup(first, team(2, "Blå", 2, 3, 3)),
                setup(first, team(2, "Blå", 1, 2, 3)))) {
            assertThrows(BadRequestResponse.class, () -> TeamService.assign(room, players, invalid),
                    () -> String.valueOf(invalid));
        }
        assertEquals(List.of("Hold 1", "Hold 2"), room.getTeamNames());
        players.forEach(p -> assertNull(p.getTeamNumber()));
    }

    @Test
    void averagesAllMembersEvenWhenAnEntireTeamLeftAndUsesDenseRanks() {
        TeamService.initialize(room, 3);
        var players = List.of(player(1, "Karl"), player(2, "Eva"), player(3, "Ole"), player(4, "Ali"), player(5, "Max"));
        TeamService.assign(room, players, setup(team(1, "Rød", 1, 2, 3), team(2, "Blå", 4), team(3, "Grøn", 5)));
        players.get(0).setScore(200);
        players.get(1).setScore(200);
        players.get(2).setScore(450);
        players.get(2).setLeftGame(true);
        players.get(2).getContestant().setAvatarId("avatar-01");
        players.get(3).setScore(283);
        players.get(3).setLeftGame(true);
        players.get(4).setScore(200);

        var rows = TeamService.standings(room, players, Set.of(players.get(4).getParticipantToken()));
        assertTrue(rows.getLast().members().getFirst().leftGame());
        var afterReturn = TeamService.standings(room, players, Set.of());
        assertFalse(afterReturn.getLast().members().getFirst().leftGame());
        assertEquals(200, afterReturn.getLast().score());
        assertEquals(List.of("Blå", "Rød", "Grøn"), rows.stream().map(Standing::name).toList());
        assertEquals(List.of(2, 1, 3), rows.stream().map(Standing::teamNumber).toList());
        assertEquals(List.of(283, 283, 200), rows.stream().map(Standing::score).toList());
        assertEquals(List.of(1, 1, 2), rows.stream().map(Standing::rank).toList());
        assertEquals(List.of(new TeamService.Member("Ali", 283, null, true)), rows.get(0).members());
        assertEquals(List.of(new TeamService.Member("Ole", 450, "avatar-01", true),
                new TeamService.Member("Eva", 200, null, false),
                new TeamService.Member("Karl", 200, null, false)), rows.get(1).members());
    }

    @Test
    void zeroScoresCountAndRoundingDoesNotCarryOverToTheNextQuestion() {
        TeamService.initialize(room, 2);
        var players = List.of(player(1, "Ida"), player(2, "Bo"), player(3, "Liv"));
        TeamService.assign(room, players, setup(team(1, "Nord", 1, 2), team(2, "Syd", 3)));
        players.get(0).setScore(501);
        players.get(2).setScore(350);

        var first = TeamService.standings(room, players, Set.of());
        assertEquals(List.of("Syd", "Nord"), first.stream().map(Standing::name).toList());
        assertEquals(List.of(350, 251), first.stream().map(Standing::score).toList());

        players.get(1).setLeftGame(true);
        players.get(0).setScore(1002);
        var second = TeamService.standings(room, players, Set.of());
        assertEquals(501, second.getFirst().score());
        assertEquals(1002, second.getFirst().members().getFirst().score());
    }
}
