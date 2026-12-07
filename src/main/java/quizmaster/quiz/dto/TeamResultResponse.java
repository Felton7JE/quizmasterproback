package quizmaster.quiz.dto;

import lombok.Data;
import java.util.Map;

@Data
public class TeamResultResponse {
    private Integer teamAPoints;
    private Integer teamBPoints;
    private String winnerTeam;
    private Integer teamACorrectAnswers;
    private Integer teamBCorrectAnswers;
    private Map<String, Integer> teamPoints;
    private Map<String, Integer> teamCorrectAnswers;
}