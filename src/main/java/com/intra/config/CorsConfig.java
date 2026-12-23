package com.intra.config;

import java.util.Arrays;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

// CORS fechado por padrão. Só as rotas de resposta (envio de arquivos, "sem logs" e "erro de leitura") são chamadas pelo navegador do usuário (direto,
// com o ticket), então só elas aceitam as origens de CORS_ALLOWED_ORIGINS. As rotas do admin são chamadas por servidor (BFF) e não
// têm CORS
@Configuration
public class CorsConfig {

  // Rotas de ticket: UPLOAD_PATH é o envio dos arquivos, NO_LOGS_PATH o aviso de que não há logs e READ_ERROR_PATH o de que a leitura falhou
  static final String UPLOAD_PATH = "/requests/*/files";
  static final String NO_LOGS_PATH = "/requests/*/no-logs";
  static final String READ_ERROR_PATH = "/requests/*/read-error";

  @Bean
  public CorsConfigurationSource corsConfigurationSource(@Value("${cors.allowed-origins:}") String origins) {
    UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();

    List<String> allowed = parseOrigins(origins);
    if (!allowed.isEmpty()) {
      CorsConfiguration config = new CorsConfiguration();
      config.setAllowedOrigins(allowed);
      config.setAllowedMethods(List.of("POST"));
      config.setAllowedHeaders(List.of("Authorization", "Content-Type"));
      // Sem cookies: o ticket vai no cabeçalho Authorization
      config.setAllowCredentials(false);
      config.setMaxAge(3600L);
      source.registerCorsConfiguration(UPLOAD_PATH, config);
      source.registerCorsConfiguration(NO_LOGS_PATH, config);
      source.registerCorsConfiguration(READ_ERROR_PATH, config);
    }

    return source;
  }

  // Origens separadas por vírgula. "*" é recusado (qualquer site poderia chamar a rota), e não pode haver barra final nem caminho
  static List<String> parseOrigins(String value) {
    if (value == null || value.isBlank())
      return List.of();

    List<String> origins = Arrays.stream(value.split(",")).map(String::strip).filter(o -> !o.isEmpty()).toList();
    for (String origin : origins) {
      if (origin.contains("*") || !origin.matches("^https?://[^/\\s?#@]+$"))
        throw new IllegalStateException("CORS_ALLOWED_ORIGINS must list origins like https://app.example.com (no \"*\", path or trailing slash)");
    }

    return origins;
  }
}
