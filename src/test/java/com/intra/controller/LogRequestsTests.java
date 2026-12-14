package com.intra.controller;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import com.intra.IntraTestBase;
import com.intra.persistence.LogRequestPersistence;
import com.intra.service.LogRequest;

@SpringBootTest
@AutoConfigureMockMvc
class LogRequestsTests extends IntraTestBase {

  @Autowired
  private MockMvc mvc;

  @Autowired
  private LogRequestPersistence requests;

  @BeforeEach
  void clean() {
    requests.deleteAll();
  }

  private static String bearer(Token token) {
    return "Bearer " + token.build();
  }

  @Test
  void listWithoutTokenIsUnauthorized() throws Exception {
    mvc.perform(get("/requests")).andExpect(status().isUnauthorized());
  }

  @Test
  void adminAndSupportSeeEveryRequest() throws Exception {
    Instant now = Instant.now();
    // Pedidos de pessoas diferentes: quem lista vê todos, não só os próprios
    requests.save(new LogRequest(UUID.randomUUID(), 3L, 7L, LocalDate.parse("2026-12-01"), LocalDate.parse("2026-12-03"),
        now.minusSeconds(60), now.plusSeconds(3600)));
    requests.save(new LogRequest(UUID.randomUUID(), 4L, 8L, LocalDate.parse("2026-12-02"), LocalDate.parse("2026-12-04"),
        now, now.plusSeconds(3600)));

    for (String role : new String[] { "ADMIN", "SUPPORT" }) {
      mvc.perform(get("/requests").header("Authorization", bearer(Token.valid().role(role).subject("99"))))
          .andExpect(status().isOk())
          .andExpect(header().string("Cache-Control", "no-store"))
          .andExpect(jsonPath("$.length()").value(2))
          // Do mais recente para o mais antigo
          .andExpect(jsonPath("$[0].userId").value(4))
          .andExpect(jsonPath("$[0].requestedBy").value(8))
          .andExpect(jsonPath("$[0].status").value("PENDING"))
          .andExpect(jsonPath("$[1].userId").value(3));
    }
  }

  @Test
  void regularUserIsForbidden() throws Exception {
    mvc.perform(get("/requests").header("Authorization", bearer(Token.valid().role("USER"))))
        .andExpect(status().isForbidden());
  }

  @Test
  void otherRoutesAndMethodsAreClosed() throws Exception {
    String admin = bearer(Token.valid());

    mvc.perform(put("/requests").header("Authorization", admin)).andExpect(status().isForbidden());
    mvc.perform(delete("/requests").header("Authorization", admin)).andExpect(status().isForbidden());
    mvc.perform(get("/requests/" + UUID.randomUUID()).header("Authorization", admin)).andExpect(status().isForbidden());
    mvc.perform(get("/anything").header("Authorization", admin)).andExpect(status().isForbidden());
  }
}
