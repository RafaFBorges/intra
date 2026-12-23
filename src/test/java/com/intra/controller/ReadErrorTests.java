package com.intra.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.intra.IntraTestBase;
import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;
import com.intra.service.LogRequest;

// POST /requests/{id}/read-error: "não consegui ler os logs". Não conclui o pedido: só deixa o motivo para o suporte
@SpringBootTest
@AutoConfigureMockMvc
class ReadErrorTests extends IntraTestBase {

  private static final long USER = 3L;

  @Autowired
  private MockMvc mvc;

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private RequestFilePersistence files;

  @Autowired
  private AuditPersistence audit;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);
  private LogRequest request;

  @BeforeEach
  void setUp() {
    files.deleteAll();
    requests.deleteAll();
    audit.deleteAll();
    resetFakeApi();
    request = requests.save(new LogRequest(UUID.randomUUID(), USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now(),
        Instant.now().plusSeconds(3600)));
  }

  private String ticket() {
    return "Bearer " + Token.ticket(USER, request.getId()).build();
  }

  private ResultActions readError(UUID id, String authorization, String body) throws Exception {
    var builder = post("/requests/" + id + "/read-error").contentType(MediaType.APPLICATION_JSON).content(body);
    if (authorization != null)
      builder.header("Authorization", authorization);

    return mvc.perform(builder);
  }

  private ResultActions readError(String code) throws Exception {
    return readError(request.getId(), ticket(), "{\"code\":\"" + code + "\"}");
  }

  private LogRequest stored() {
    return requests.findById(request.getId()).orElseThrow();
  }

  private void expectNothingRecorded() {
    assertNull(stored().getReadErrorCode());
    assertNull(stored().getReadErrorAt());
  }

  @Test
  void recordsTheCodeAndKeepsTheRequestPending() throws Exception {
    readError("READ_FAILED")
        .andExpect(status().isNoContent())
        .andExpect(header().string("Cache-Control", "no-store"));

    var saved = stored();
    assertEquals(LogRequest.Status.PENDING, saved.getStatus());
    assertEquals(LogRequest.ReadError.READ_FAILED, saved.getReadErrorCode());
    assertNotNull(saved.getReadErrorAt());
    assertEquals(0, saved.getFileCount());
    assertEquals(0, files.count());
    // Não é uma resposta: nada para a API saber e nada na auditoria
    assertEquals(0, audit.count());
    assertEquals(0, fakeApiCompletions().size());
  }

  @Test
  void theLatestErrorReplacesThePreviousOne() throws Exception {
    readError("READ_FAILED").andExpect(status().isNoContent());
    readError("UNSUPPORTED").andExpect(status().isNoContent());

    assertEquals(LogRequest.ReadError.UNSUPPORTED, stored().getReadErrorCode());
  }

  @Test
  void theRequestStillTakesTheRealAnswerAndTheErrorGoesAway() throws Exception {
    readError("READ_FAILED").andExpect(status().isNoContent());

    mvc.perform(multipart("/requests/" + request.getId() + "/files")
        .file(new MockMultipartFile("files", today.minusDays(2) + ".log", "text/plain", "x".getBytes(StandardCharsets.UTF_8)))
        .header("Authorization", ticket())).andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.readError").doesNotExist());

    assertEquals(LogRequest.Status.COMPLETED, stored().getStatus());
    expectNothingRecorded();
  }

  @Test
  void theAdminListShowsTheErrorOfAPendingRequest() throws Exception {
    readError("UNSUPPORTED").andExpect(status().isNoContent());

    mvc.perform(get("/requests").header("Authorization", "Bearer " + Token.valid().build()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].status").value("PENDING"))
        .andExpect(jsonPath("$[0].readError").value("UNSUPPORTED"))
        .andExpect(jsonPath("$[0].readErrorAt").isNotEmpty());
  }

  @Test
  void aRequestWithoutErrorShowsNullFields() throws Exception {
    mvc.perform(get("/requests").header("Authorization", "Bearer " + Token.valid().build()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].readError").value(org.hamcrest.Matchers.nullValue()))
        .andExpect(jsonPath("$[0].readErrorAt").value(org.hamcrest.Matchers.nullValue()));
  }

  @Test
  void anAnsweredRequestRefusesTheError() throws Exception {
    mvc.perform(post("/requests/" + request.getId() + "/no-logs").header("Authorization", ticket())).andExpect(status().isCreated());

    readError("READ_FAILED").andExpect(status().isConflict());
    expectNothingRecorded();
  }

  @Test
  void anExpiredRequestIsGone() throws Exception {
    UUID expired = UUID.randomUUID();
    requests.save(new LogRequest(expired, USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now().minusSeconds(7200),
        Instant.now().minusSeconds(60)));

    readError(expired, "Bearer " + Token.ticket(USER, expired).build(), "{\"code\":\"READ_FAILED\"}").andExpect(status().isGone());
    assertNull(requests.findById(expired).orElseThrow().getReadErrorCode());
  }

  @Test
  void unknownRequestIsNotFound() throws Exception {
    UUID unknown = UUID.randomUUID();

    readError(unknown, "Bearer " + Token.ticket(USER, unknown).build(), "{\"code\":\"READ_FAILED\"}").andExpect(status().isNotFound());
  }

  @Test
  void onlyACodeFromTheClosedListIsAccepted() throws Exception {
    // Texto livre do cliente nunca é guardado
    readError("o disco do usuário pifou").andExpect(status().isBadRequest());
    readError("read_failed").andExpect(status().isBadRequest());
    readError(request.getId(), ticket(), "{\"code\":null}").andExpect(status().isBadRequest());
    readError(request.getId(), ticket(), "{}").andExpect(status().isBadRequest());
    readError(request.getId(), ticket(), "{\"code\":\"READ_FAILED\",\"message\":\"texto livre\"}").andExpect(status().isNoContent());
    readError(request.getId(), ticket(), "não é json").andExpect(status().isBadRequest());
    readError(request.getId(), ticket(), "").andExpect(status().isBadRequest());
  }

  @Test
  void refusesWithoutAValidTicket() throws Exception {
    String body = "{\"code\":\"READ_FAILED\"}";

    readError(request.getId(), null, body).andExpect(status().isUnauthorized());
    readError(request.getId(), "Bearer lixo", body).andExpect(status().isUnauthorized());
    // O token do Admin não é ticket
    readError(request.getId(), "Bearer " + Token.valid().build(), body).andExpect(status().isUnauthorized());
    readError(request.getId(), "Bearer " + Token.ticket(USER, request.getId()).expiresAt(Instant.now().minusSeconds(300)).build(), body)
        .andExpect(status().isUnauthorized());
    expectNothingRecorded();
  }

  @Test
  void aTicketOnlyWorksForItsOwnRequestAndUser() throws Exception {
    UUID other = UUID.randomUUID();
    requests.save(new LogRequest(other, USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now(), Instant.now().plusSeconds(3600)));
    String body = "{\"code\":\"READ_FAILED\"}";

    readError(request.getId(), "Bearer " + Token.ticket(USER, other).build(), body).andExpect(status().isForbidden());
    readError(request.getId(), "Bearer " + Token.ticket(USER + 1, request.getId()).build(), body).andExpect(status().isForbidden());
    expectNothingRecorded();
  }

  @Test
  void corsAllowsOnlyTheWebOrigin() throws Exception {
    String path = "/requests/" + request.getId() + "/read-error";

    mvc.perform(options(path).header("Origin", WEB_ORIGIN).header("Access-Control-Request-Method", "POST")
        .header("Access-Control-Request-Headers", "authorization,content-type"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", WEB_ORIGIN));
    mvc.perform(options(path).header("Origin", "https://evil.example").header("Access-Control-Request-Method", "POST"))
        .andExpect(status().isForbidden());
  }

  @Test
  void onlyPostIsAllowed() throws Exception {
    mvc.perform(get("/requests/" + request.getId() + "/read-error").header("Authorization", ticket())).andExpect(status().isUnauthorized());
    mvc.perform(get("/requests/" + request.getId() + "/read-error").header("Authorization", "Bearer " + Token.valid().build()))
        .andExpect(status().isForbidden());
  }
}
