package bybjerrum.dto;

import java.util.List;

public record TeamSetupDTO(List<Team> teams) {
    public record Team(int number, String name, List<Integer> participantIds) {}
}
