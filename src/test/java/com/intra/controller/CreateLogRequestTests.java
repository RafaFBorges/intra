package com.intra.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.intra.IntraTestBase;
import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.service.AuditEntry;
import com.intra.service.LogRequest;
import com.jayway.jsonpath.JsonPath;

@SpringBootTest
@AutoConfigureMockMvc
class CreateLogRequestTests extends IntraTestBase {

  private static final String INVALID = "pedido inválido";

  @Autowired
  private MockMvc mvc;

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private AuditPersistence audit;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

  @BeforeEach
  void clean() {
    requests.deleteAll();
    audit.deleteAll();
    resetFakeApi();
  }

  private ResultActions create(String role, String body) throws Exception {
    return mvc.perform(post("/requests")
        .header("Authorization", "Bearer " + Token.valid().role(role).subject("99").build())
        .contentType(MediaType.APPLICATION_JSON)
        .content(body));
  }

  private static String body(Object userId, Object from, Object to) {
    return "{\"userId\":" + userId + ",\"from\":" + quote(from) + ",\"to\":" + quote(to) + "}";
  }

  private static String quote(Object value) {
    return value == null ? "null" : "\"" + value + "\"";
  }

  private void expectInvalid(String body) throws Exception {
    create("SUPPORT", body)
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.message").value(INVALID));

    // Nada foi gravado nem enviado à API
    assertEquals(0, requests.count());
    assertEquals(0, audit.count());
    assertTrue(fakeApiCalls().isEmpty());
  }

  @Test
  void createsTheRequestAndRegistersItInTheApi() throws Exception {
    for (String role : new String[] { "SUPPORT", "ADMIN" }) {
      resetFakeApi();
      requests.deleteAll();
      audit.deleteAll();

      String response = create(role, body(3, today.minusDays(2), today.minusDays(1)))
          .andExpect(status().isCreated())
          .andExpect(header().string("Cache-Control", "no-store"))
          .andExpect(jsonPath("$.userId").value(3))
          // Quem pede vem do token (sub), não do corpo
          .andExpect(jsonPath("$.requestedBy").value(99))
          .andExpect(jsonPath("$.status").value("PENDING"))
          .andExpect(jsonPath("$.fileCount").value(0))
          .andReturn().getResponse().getContentAsString();

      String id = JsonPath.read(response, "$.id");
      Instant expiresAt = Instant.parse(JsonPath.read(response, "$.expiresAt"));
      assertTrue(Duration.between(Instant.now().plus(Duration.ofDays(30)), expiresAt).abs().compareTo(Duration.ofMinutes(1)) < 0);

      // A API recebeu o mesmo pedido, com a chave de serviço
      var calls = fakeApiRegistrations();
      assertEquals(1, calls.size());
      assertEquals("/internal/log-requests", calls.get(0).path());
      assertEquals(SERVICE_KEY, calls.get(0).serviceKey());
      String sent = calls.get(0).body();
      assertEquals(id, JsonPath.read(sent, "$.requestId"));
      assertEquals(3, (int) JsonPath.read(sent, "$.userId"));
      assertEquals(today.minusDays(2).toString(), JsonPath.read(sent, "$.from"));
      assertEquals(today.minusDays(1).toString(), JsonPath.read(sent, "$.to"));
      assertEquals(expiresAt, Instant.parse(JsonPath.read(sent, "$.expiresAt")));

      LogRequest saved = requests.findById(java.util.UUID.fromString(id)).orElseThrow();
      assertEquals(LogRequest.Status.PENDING, saved.getStatus());
      assertEquals(99L, saved.getRequestedBy());
      assertEquals(expiresAt, saved.getExpiresAt());

      var entries = audit.findAll();
      assertEquals(1, entries.size());
      assertEquals(AuditEntry.Action.REQUEST_CREATED, entries.get(0).getAction());
      assertEquals(99L, entries.get(0).getActorId());
      assertEquals(3L, entries.get(0).getTargetUserId());
      assertEquals(id, entries.get(0).getRequestId().toString());
    }
  }

  @Test
  void acceptsThePeriodLimits() throws Exception {
    // Do dia mais antigo que o cliente guarda até hoje
    create("SUPPORT", body(3, today.minusDays(30), today)).andExpect(status().isCreated());
    create("SUPPORT", body(3, today, today)).andExpect(status().isCreated());
  }

  @Test
  void withoutTokenIsUnauthorizedAndRegularUserIsForbidden() throws Exception {
    mvc.perform(post("/requests").contentType(MediaType.APPLICATION_JSON).content(body(3, today, today)))
        .andExpect(status().isUnauthorized());
    create("USER", body(3, today, today)).andExpect(status().isForbidden());

    assertEquals(0, requests.count());
    assertTrue(fakeApiCalls().isEmpty());
  }

  @Test
  void refusesAnInvalidPeriodWithoutSavingOrCallingTheApi() throws Exception {
    // início depois do fim
    expectInvalid(body(3, today, today.minusDays(1)));
    // no futuro
    expectInvalid(body(3, today, today.plusDays(1)));
    expectInvalid(body(3, today.plusDays(1), today.plusDays(2)));
    // mais antigo que os 30 dias de log do cliente
    expectInvalid(body(3, today.minusDays(31), today));
    expectInvalid(body(3, today.minusDays(40), today.minusDays(35)));
  }

  @Test
  void refusesMissingOrMalformedData() throws Exception {
    expectInvalid(body(3, null, today));
    expectInvalid(body(3, today, null));
    expectInvalid(body(null, today, today));
    expectInvalid(body(0, today, today));
    expectInvalid(body(-1, today, today));
    expectInvalid("{}");
    expectInvalid("not json");
    expectInvalid("{\"userId\":\"abc\",\"from\":\"2026-01-01\",\"to\":\"2026-01-01\"}");
    expectInvalid(body(3, "31/12/2026", "31/12/2026"));
  }

  @Test
  void unknownUserIsNotFoundAndLeavesNothingBehind() throws Exception {
    fakeApiRegisterStatuses(404);

    create("SUPPORT", body(3, today, today))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.message").value("usuário não encontrado"));

    assertEquals(0, requests.count());
    assertEquals(0, audit.count());
    // Uma resposta definitiva: sem nova tentativa
    assertEquals(1, fakeApiRegistrations().size());
  }

  @Test
  void apiFailureIsRetriedThenTheRequestIsDiscardedAndClosedInTheApi() throws Exception {
    fakeApiRegisterStatuses(500);

    create("SUPPORT", body(3, today, today))
        .andExpect(status().isBadGateway())
        .andExpect(jsonPath("$.message").value("a API não registrou o pedido; tente de novo"));

    assertEquals(0, requests.count());
    assertEquals(0, audit.count());

    // As duas tentativas levaram o mesmo requestId, e o pedido foi encerrado na API (ela pode ter registrado e perdido a resposta)
    var registrations = fakeApiRegistrations();
    assertEquals(2, registrations.size());
    String id = JsonPath.read(registrations.get(0).body(), "$.requestId");
    assertEquals(id, JsonPath.read(registrations.get(1).body(), "$.requestId"));
    var completions = fakeApiCompletions();
    assertEquals(1, completions.size());
    assertEquals("/internal/log-requests/" + id + "/complete", completions.get(0).path());
    assertEquals(SERVICE_KEY, completions.get(0).serviceKey());
  }

  @Test
  void aTransientApiFailureIsRetriedWithTheSameRequest() throws Exception {
    fakeApiRegisterStatuses(503, 201);

    create("SUPPORT", body(3, today, today)).andExpect(status().isCreated());

    var registrations = fakeApiRegistrations();
    assertEquals(2, registrations.size());
    assertEquals(JsonPath.<String>read(registrations.get(0).body(), "$.requestId"),
        JsonPath.<String>read(registrations.get(1).body(), "$.requestId"));
    assertEquals(1, requests.count());
    assertEquals(1, audit.count());
    assertTrue(fakeApiCompletions().isEmpty());
  }

  @Test
  void aRefusalFromTheApiIsNotRetried() throws Exception {
    // 401 (chave errada), 400 e 409 não melhoram repetindo
    for (int status : new int[] { 401, 400, 409 }) {
      resetFakeApi();
      fakeApiRegisterStatuses(status);

      create("SUPPORT", body(3, today, today)).andExpect(status().isBadGateway());

      assertEquals(1, fakeApiRegistrations().size(), "status " + status);
      assertEquals(0, requests.count());
    }
  }
}
