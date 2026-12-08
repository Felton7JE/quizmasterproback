package quizmaster.quiz.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class StudyTutorChatRequest {
    private Long userId;
    private String topic;
    private String contextText;
    private String userMessage;
    private String mode; // SOCRATIC, EXPLAIN_SIMPLE, EXAMPLE, QUIZ_ME

    @Builder.Default
    private List<Map<String, String>> history = new ArrayList<>();
}
