package com.intra;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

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

    public static Token valid() {
      return new Token();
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
          .issueTime(java.util.Date.from(expiresAt.minusSeconds(900)))
          .expirationTime(java.util.Date.from(expiresAt))
          .claim("username", "someone");
      if (role != null)
        claims.claim("role", role);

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
