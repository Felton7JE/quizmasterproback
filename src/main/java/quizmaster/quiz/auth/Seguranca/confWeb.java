package quizmaster.quiz.auth.Seguranca;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class confWeb implements WebMvcConfigurer {
    // CORS global configurado em quizmaster.quiz.config.CorsConfig (allowedOriginPatterns("*"))
}
