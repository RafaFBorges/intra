package com.intra.service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

// Chamadas do intra à API principal (rotas /internal, autenticadas pelo cabeçalho X-Service-Key)
@Component
public class ApiClient {

  public enum Outcome {
    REGISTERED,
    USER_NOT_FOUND,
    FAILED
  }

  static final String HEADER = "X-Service-Key";
  static final int MIN_KEY_BYTES = 32;
  // Repetir é seguro: a API trata o mesmo requestId com os mesmos dados como o mesmo pedido (200 em vez de 201)
  static final int REGISTER_ATTEMPTS = 2;

  private static final Logger log = LoggerFactory.getLogger(ApiClient.class);

  private record Registration(UUID requestId, Long userId, LocalDate from, LocalDate to, Instant expiresAt) {
  }

  private final RestClient client;
  private final String key;

  public ApiClient(@Value("${intra.api-url:}") String apiUrl, @Value("${intra.service-key:}") String serviceKey,
      RestClient.Builder builder) {
    this.key = requireKey(serviceKey);

    // Com a API lenta ou fora do ar, o pedido do admin não pode ficar pendurado
    SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
    factory.setConnectTimeout((int) Duration.ofSeconds(3).toMillis());
    factory.setReadTimeout((int) Duration.ofSeconds(5).toMillis());
    this.client = builder.baseUrl(ApiUrl.require(apiUrl)).requestFactory(factory).build();
  }

  // Um espaço ou quebra de linha no fim (comum ao colar a variável) não pode fazer toda chamada dar 401 sem pista.
  // A mensagem nunca traz o valor
  static String requireKey(String value) {
    if (value == null || value.isBlank())
      throw new IllegalStateException("INTRA_SERVICE_KEY is required (the same value as in the API). Generate one with: openssl rand -base64 48");

    String stripped = value.strip();
    if (stripped.getBytes(StandardCharsets.UTF_8).length < MIN_KEY_BYTES)
      throw new IllegalStateException("INTRA_SERVICE_KEY must have at least " + MIN_KEY_BYTES + " bytes. Generate one with: openssl rand -base64 48");

    return stripped;
  }

  // Avisa a API que há um pedido para o usuário. Tenta de novo só quando a falha pode ser passageira (sem resposta ou erro 5xx)
  public Outcome register(LogRequest request) {
    Registration body = new Registration(request.getId(), request.getUserId(), request.getPeriodFrom(), request.getPeriodTo(),
        request.getExpiresAt());

    for (int attempt = 1; attempt <= REGISTER_ATTEMPTS; attempt++) {
      int status = post("/internal/log-requests", body);
      if (status == 200 || status == 201)
        return Outcome.REGISTERED;
      if (status == 404)
        return Outcome.USER_NOT_FOUND;

      log.warn("API did not register request {} (status {}, attempt {})", request.getId(), status, attempt);
      if (status >= 0 && status < 500)
        break;
    }

    return Outcome.FAILED;
  }

  // Encerra o pedido na API (idempotente, 204 até para id desconhecido). Melhor esforço: quem chama já está tratando uma falha
  public void complete(UUID requestId) {
    int status = post("/internal/log-requests/" + requestId + "/complete", null);
    if (status != 204)
      log.warn("API did not close request {} (status {})", requestId, status);
  }

  // Devolve o status HTTP, ou -1 se não houve resposta
  private int post(String path, Object body) {
    try {
      RestClient.RequestBodySpec spec = client.post().uri(path).header(HEADER, key).contentType(MediaType.APPLICATION_JSON);
      if (body != null)
        spec = spec.body(body);

      return spec.exchange((request, response) -> response.getStatusCode().value());
    } catch (RestClientException e) {
      log.warn("API call {} failed: {}", path.replaceAll("[0-9a-f-]{36}", "{id}"), e.getClass().getSimpleName());
      return -1;
    }
  }
}
