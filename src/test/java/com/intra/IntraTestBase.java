package com.intra;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

// Base dos testes de integração: um Postgres real (Testcontainers) e uma "API" falsa que serve o JWKS, como a de verdade.
// Os dois sobem uma vez só por execução e são reaproveitados por todas as classes de teste
@ActiveProfiles("test")
public abstract class IntraTestBase {

  public static final String KID = "test-key";
  public static final String WEB_ORIGIN = "http://localhost:3000";
  public static final String SERVICE_KEY = "test-service-key-0123456789-abcdefghij-klmnop";

  // O que a API falsa recebeu nas rotas /internal
  public record ApiCall(String path, String serviceKey, String body) {
    public boolean isComplete() {
      return path.endsWith("/complete");
    }
  }

  private static final List<ApiCall> API_CALLS = new CopyOnWriteArrayList<>();
  private static final AtomicInteger REGISTER_CALLS = new AtomicInteger();
  private static volatile int[] registerStatuses = { 201 };
  private static volatile int completeStatus = 204;
  private static final java.util.Map<String, Integer> COMPLETE_STATUS_BY_ID = new java.util.concurrent.ConcurrentHashMap<>();

  // Onde os testes gravam os arquivos recebidos (uma pasta temporária por execução)
  public static final Path STORAGE = createStorage();

  private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine");
  private static final RSAKey KEY = generateKey(KID);
  private static final HttpServer API = startFakeApi();

  static {
    POSTGRES.start();
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("intra.api-url", () -> "http://localhost:" + API.getAddress().getPort());
    registry.add("intra.service-key", () -> SERVICE_KEY);
    registry.add("intra.storage-dir", STORAGE::toString);
    registry.add("cors.allowed-origins", () -> WEB_ORIGIN);
  }

  private static Path createStorage() {
    try {
      Path dir = Files.createTempDirectory("intra-test-storage");
      dir.toFile().deleteOnExit();

      return dir;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  // Zera o que a API falsa recebeu e volta a responder 201 ao registro
  public static void resetFakeApi() {
    API_CALLS.clear();
    REGISTER_CALLS.set(0);
    registerStatuses = new int[] { 201 };
    completeStatus = 204;
    COMPLETE_STATUS_BY_ID.clear();
  }

  // Status que a API falsa dá ao aviso de conclusão (204 quando funciona)
  // Status do aviso de conclusão de um pedido só (os outros seguem o status geral)
  public static void fakeApiCompleteStatusFor(UUID requestId, int status) {
    COMPLETE_STATUS_BY_ID.put(requestId.toString(), status);
  }

  public static void fakeApiCompleteStatus(int status) {
    completeStatus = status;
  }

  // Status que a API falsa dá ao registro, na ordem das chamadas (a última resposta se repete)
  public static void fakeApiRegisterStatuses(int... statuses) {
    registerStatuses = statuses;
  }

  public static List<ApiCall> fakeApiCalls() {
    return List.copyOf(API_CALLS);
  }

  public static List<ApiCall> fakeApiRegistrations() {
    return fakeApiCalls().stream().filter(c -> !c.isComplete()).toList();
  }

  public static List<ApiCall> fakeApiCompletions() {
    return fakeApiCalls().stream().filter(ApiCall::isComplete).toList();
  }

  public static RSAKey generateKey(String kid) {
    try {
      KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
      generator.initialize(2048);
      KeyPair pair = generator.generateKeyPair();

      return new RSAKey.Builder((RSAPublicKey) pair.getPublic()).privateKey(pair.getPrivate()).keyID(kid).build();
    } catch (java.security.GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  private static HttpServer startFakeApi() {
    try {
      HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
      byte[] jwks = new JWKSet(KEY.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);
      server.createContext("/.well-known/jwks.json", exchange -> {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, jwks.length);
        exchange.getResponseBody().write(jwks);
        exchange.close();
      });
      server.createContext("/internal/log-requests", exchange -> {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String path = exchange.getRequestURI().getPath();
        API_CALLS.add(new ApiCall(path, exchange.getRequestHeaders().getFirst("X-Service-Key"), body));

        int status = completeStatus;
        if (path.endsWith("/complete")) {
          String id = path.substring(path.lastIndexOf('/', path.length() - "/complete".length() - 1) + 1, path.length() - "/complete".length());
          status = COMPLETE_STATUS_BY_ID.getOrDefault(id, status);
        } else {
          int[] statuses = registerStatuses;
          status = statuses[Math.min(REGISTER_CALLS.getAndIncrement(), statuses.length - 1)];
        }
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
      });
      server.start();

      return server;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  // Um token como o que a API principal emite, com cada parte ajustável para os testes de recusa
  public static final class Token {
    private String issuer = "minhascontas-db";
    private List<String> audience = List.of("minhascontas-api");
    private String subject = "7";
    private String role = "ADMIN";
    private Instant expiresAt = Instant.now().plusSeconds(600);
    private RSAKey signer = KEY;
    private String requestId;
    private Instant issuedAt;
    private boolean withoutExpiry;
    private boolean withoutIssuedAt;

    public static Token valid() {
      return new Token();
    }

    // O ticket de envio que a API dá ao cliente: audiência intra-upload, o usuário no sub, o pedido no request_id e nenhum papel
    public static Token ticket(long userId, UUID requestId) {
      Token token = new Token();
      token.audience = List.of("intra-upload");
      token.subject = String.valueOf(userId);
      token.role = null;
      token.requestId = requestId == null ? null : requestId.toString();

      return token;
    }

    public Token requestId(String requestId) {
      this.requestId = requestId;
      return this;
    }

    public Token role(String role) {
      this.role = role;
      return this;
    }

    public Token issuer(String issuer) {
      this.issuer = issuer;
      return this;
    }

    public Token audience(String... audience) {
      this.audience = List.of(audience);
      return this;
    }

    public Token subject(String subject) {
      this.subject = subject;
      return this;
    }

    public Token expiresAt(Instant expiresAt) {
      this.expiresAt = expiresAt;
      return this;
    }

    public Token issuedAt(Instant issuedAt) {
      this.issuedAt = issuedAt;
      return this;
    }

    public Token withoutExpiry() {
      this.withoutExpiry = true;
      return this;
    }

    public Token withoutIssuedAt() {
      this.withoutIssuedAt = true;
      return this;
    }

    public Token signedBy(RSAKey signer) {
      this.signer = signer;
      return this;
    }

    private JWTClaimsSet claims() {
      JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
          .issuer(issuer)
          .audience(audience)
          .subject(subject)
          .jwtID(UUID.randomUUID().toString())
          .claim("username", "someone");
      if (!withoutIssuedAt)
        claims.issueTime(java.util.Date.from(issuedAt != null ? issuedAt : expiresAt.minusSeconds(900)));
      if (!withoutExpiry)
        claims.expirationTime(java.util.Date.from(expiresAt));
      if (role != null)
        claims.claim("role", role);
      else
        claims.claim("username", null);
      if (requestId != null)
        claims.claim("request_id", requestId);

      return claims.build();
    }

    public String build() {
      try {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID()).build(), claims());
        jwt.sign(new RSASSASigner(signer));

        return jwt.serialize();
      } catch (JOSEException e) {
        throw new IllegalStateException(e);
      }
    }

    // Mesmo conteúdo assinado com HMAC: o ataque de confusão de algoritmo
    public String buildHs256() {
      try {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID(KID).build(), claims());
        jwt.sign(new MACSigner("0123456789abcdef0123456789abcdef0123456789abcdef"));

        return jwt.serialize();
      } catch (JOSEException e) {
        throw new IllegalStateException(e);
      }
    }

    // Sem assinatura nenhuma (alg "none")
    public String buildUnsigned() {
      java.util.Base64.Encoder base64 = java.util.Base64.getUrlEncoder().withoutPadding();
      String header = base64.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
      String payload = base64.encodeToString(claims().toString().getBytes(StandardCharsets.UTF_8));

      return header + "." + payload + ".";
    }
  }
}
