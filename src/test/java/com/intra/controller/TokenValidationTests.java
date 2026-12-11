package com.intra.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.intra.IntraTestBase;

// Tudo o que a validação do token do admin tem que recusar (401), mesmo que o resto do token esteja certo
@SpringBootTest
@AutoConfigureMockMvc
class TokenValidationTests extends IntraTestBase {

  @Autowired
  private MockMvc mvc;

  private void expectUnauthorized(String token) throws Exception {
    mvc.perform(get("/requests").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
  }

  @Test
  void validTokenIsAccepted() throws Exception {
    mvc.perform(get("/requests").header("Authorization", "Bearer " + Token.valid().build())).andExpect(status().isOk());
  }

  @Test
  void expiredTokenIsRefused() throws Exception {
    expectUnauthorized(Token.valid().expiresAt(Instant.now().minusSeconds(300)).build());
  }

  @Test
  void tokenJustExpiredIsAcceptedWithinTheClockSkew() throws Exception {
    mvc.perform(get("/requests").header("Authorization", "Bearer " + Token.valid().expiresAt(Instant.now().minusSeconds(10)).build()))
        .andExpect(status().isOk());
  }

  @Test
  void uploadTicketIsNotAnAdminToken() throws Exception {
    expectUnauthorized(Token.valid().audience("intra-upload").build());
  }

  @Test
  void tokenWithoutAudienceIsRefused() throws Exception {
    expectUnauthorized(Token.valid().audience().build());
  }

  @Test
  void wrongIssuerIsRefused() throws Exception {
    expectUnauthorized(Token.valid().issuer("someone-else").build());
  }

  @Test
  void tokenSignedByAnotherKeyIsRefused() throws Exception {
    // Mesmo kid da chave certa, mas assinado com outra chave: a assinatura não confere
    expectUnauthorized(Token.valid().signedBy(generateKey(KID)).build());
  }

  @Test
  void hmacTokenIsRefused() throws Exception {
    expectUnauthorized(Token.valid().buildHs256());
  }

  @Test
  void unsignedTokenIsRefused() throws Exception {
    expectUnauthorized(Token.valid().buildUnsigned());
  }

  @Test
  void garbageIsRefused() throws Exception {
    expectUnauthorized("not-a-jwt");
  }

  @Test
  void unknownRoleIsRefused() throws Exception {
    expectUnauthorized(Token.valid().role("SYSTEM").build());
    expectUnauthorized(Token.valid().role("ROOT").build());
    expectUnauthorized(Token.valid().role("admin").build());
  }

  @Test
  void missingRoleIsRefused() throws Exception {
    expectUnauthorized(Token.valid().role(null).build());
  }

  @Test
  void subjectThatIsNotAUserIdIsRefused() throws Exception {
    expectUnauthorized(Token.valid().subject("someone").build());
  }
}
