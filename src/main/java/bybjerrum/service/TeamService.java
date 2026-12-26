package bybjerrum.service;

import bybjerrum.dto.TeamSetupDTO;
import bybjerrum.entity.ContestantQuizSession;
import bybjerrum.entity.QuizSession;
import bybjerrum.service.QuizService.Standing;
import io.javalin.http.BadRequestResponse;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

public final class TeamService {
    private TeamService() {}

    public record Member(String name, int score, String avatarId, boolean leftGame) {}

    public static void initialize(QuizSession room, Integer teamCount) {
        if (teamCount == null) return;
        if (teamCount < 2 || teamCount > 8) {
            throw new BadRequestResponse("Der skal være mellem 2 og 8 hold.");
        }
        room.setTeamCount(teamCount);
        for (int number = 1; number <= teamCount; number++) {
            room.getTeamNames().add("Hold " + number);
        }
    }

    public static void assign(QuizSession room, List<ContestantQuizSession> players, TeamSetupDTO setup) {
        Integer count = room.getTeamCount();
        if (count == null) {
            if (setup != null) throw new BadRequestResponse("Der kan kun fordeles hold i holdspil.");
            return;
        }
        if (setup == null || setup.teams() == null || setup.teams().size() != count) {
            throw new BadRequestResponse("Fordel spillerne på alle " + count + " hold.");
        }

        var names = new TreeMap<Integer, String>();
        var assignments = new HashMap<Integer, Integer>();
        for (var team : setup.teams()) {
            if (team == null || team.number() < 1 || team.number() > count || names.containsKey(team.number())) {
                throw new BadRequestResponse("Hvert holdnummer skal bruges præcis én gang.");
            }
            String name = validateName(team.name());
            if (names.values().stream().anyMatch(name::equalsIgnoreCase)) {
                throw new BadRequestResponse("Holdnavnene skal være forskellige.");
            }
            names.put(team.number(), name);
            if (team.participantIds() == null || team.participantIds().isEmpty()) {
                throw new BadRequestResponse("Hvert hold skal have mindst én spiller.");
            }
            for (Integer id : team.participantIds()) {
                if (id == null || assignments.put(id, team.number()) != null) {
                    throw new BadRequestResponse("Hver spiller skal være på præcis ét hold.");
                }
            }
        }

        // Check the entire roster under the room lock before changing any membership.
        if (assignments.size() != players.size() || players.stream().anyMatch(p -> !assignments.containsKey(p.getId()))) {
            throw new BadRequestResponse("Deltagerlisten er ændret. Tjek holdfordelingen, og prøv igen.");
        }
        room.getTeamNames().clear();
        room.getTeamNames().addAll(names.values());
        players.forEach(player -> player.setTeamNumber(assignments.get(player.getId())));
    }

    private static String validateName(String value) {
        String name = value == null ? "" : value.replaceAll("(?U)^\\s+|\\s+$", "");
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 15 || name.codePoints().anyMatch(Character::isISOControl)) {
            throw new BadRequestResponse("Holdnavnet skal være mellem 1 og 15 tegn uden kontroltegn.");
        }
        return name;
    }

    public static List<Standing> standings(QuizSession room, List<ContestantQuizSession> players, Set<String> formerHosts) {
        var teams = new ArrayList<Standing>();
        var order = Comparator.comparingInt(Member::score).reversed()
                .thenComparing(Member::name, Collator.getInstance(Locale.forLanguageTag("da")));
        for (int number = 1; number <= room.getTeamCount(); number++) {
            var members = new ArrayList<Member>();
            int total = 0;
            for (var player : players) {
                if (!Objects.equals(player.getTeamNumber(), number)) continue;
                var contestant = player.getContestant();
                // A former host can still resume as a player, so only mark them absent in this snapshot.
                boolean left = player.isLeftGame() || formerHosts.contains(player.getParticipantToken());
                members.add(new Member(contestant.getUsername(), player.getScore(), contestant.getAvatarId(), left));
                total += player.getScore();
            }
            members.sort(order);
            // With fixed teams, averaging the totals sums the question averages without rounding each round.
            int average = members.isEmpty() ? 0 : (int) Math.round((double) total / members.size());
            teams.add(new Standing(room.getTeamNames().get(number - 1), average, 0, null, number, members));
        }
        return rank(teams);
    }

    static List<Standing> rank(List<Standing> rows) {
        var sorted = rows.stream().sorted(Comparator.comparingInt(Standing::score).reversed()
                .thenComparing(Standing::name)).toList();
        var standings = new ArrayList<Standing>();
        int rank = 0;
        int previousScore = -1;
        for (Standing row : sorted) {
            if (row.score() != previousScore) rank++;
            standings.add(new Standing(row.name(), row.score(), rank, row.avatarId(), row.teamNumber(), row.members()));
            previousScore = row.score();
        }
        return standings;
    }
}
