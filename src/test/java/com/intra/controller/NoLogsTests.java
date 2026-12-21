package com.intra.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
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
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.intra.IntraTestBase;
import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;
import com.intra.service.AuditEntry;
import com.intra.service.CompletionNotifier;
import com.intra.service.LogRequest;

// POST /requests/{id}/no-logs: "li os logs e não há nenhum no período"
@SpringBootTest
@AutoConfigureMockMvc
class NoLogsTests extends IntraTestBase {

  private static final long USER = 3L;

  @Autowired
  private MockMvc mvc;

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private RequestFilePersistence files;

  @Autowired
  private AuditPersistence audit;

  @Autowired
  private CompletionNotifier notifier;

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

  private ResultActions noLogs(UUID id, String authorization) throws Exception {
    var builder = post("/requests/" + id + "/no-logs");
    if (authorization != null)
      builder.header("Authorization", authorization);

    return mvc.perform(builder);
  }

  private ResultActions noLogs() throws Exception {
    return noLogs(request.getId(), ticket());
  }

  private void expectStillPending() {
    assertEquals(LogRequest.Status.PENDING, requests.findById(request.getId()).orElseThrow().getStatus());
    assertEquals(0, audit.count());
  }

  @Test
  void concludesTheRequestWithZeroFilesAndTheNotifierTellsTheApi() throws Exception {
    noLogs()
        .andExpect(status().isCreated())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.id").value(request.getId().toString()))
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.fileCount").value(0));

    assertEquals(0, files.count());
    var entries = audit.findAll();
    assertEquals(1, entries.size());
    assertEquals(AuditEntry.Action.NO_LOGS, entries.get(0).getAction());
    assertEquals(USER, entries.get(0).getActorId());

    // Não chama a API na hora; o notifier avisa
    assertTrue(fakeApiCompletions().isEmpty());
    assertEquals(1, notifier.notifyPending());
    assertEquals("/internal/log-requests/" + request.getId() + "/complete", fakeApiCompletions().get(0).path());
  }

  @Test
  void aRequestGetsOnlyOneResponseWhateverItsKind() throws Exception {
    noLogs().andExpect(status().isCreated());

    noLogs().andExpect(status().isConflict());
    mvc.perform(multipart("/requests/" + request.getId() + "/files")
        .file(new MockMultipartFile("files", today.minusDays(2) + ".log", "text/plain", "x".getBytes(StandardCharsets.UTF_8)))
        .header("Authorization", ticket())).andExpect(status().isConflict());
    assertEquals(0, files.count());
  }

  @Test
  void aRequestAnsweredWithFilesRefusesNoLogs() throws Exception {
    mvc.perform(multipart("/requests/" + request.getId() + "/files")
        .file(new MockMultipartFile("files", today.minusDays(2) + ".log", "text/plain", "x".getBytes(StandardCharsets.UTF_8)))
        .header("Authorization", ticket())).andExpect(status().isCreated());

    noLogs().andExpect(status().isConflict());
    assertEquals(1, files.count());
    assertEquals(1, requests.findById(request.getId()).orElseThrow().getFileCount());
  }

  @Test
  void anExpiredRequestIsGone() throws Exception {
    UUID expired = UUID.randomUUID();
    requests.save(new LogRequest(expired, USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now().minusSeconds(7200),
        Instant.now().minusSeconds(60)));

    noLogs(expired, "Bearer " + Token.ticket(USER, expired).build()).andExpect(status().isGone());
    assertEquals(LogRequest.Status.PENDING, requests.findById(expired).orElseThrow().getStatus());
  }

  @Test
  void unknownRequestIsNotFound() throws Exception {
    UUID unknown = UUID.randomUUID();

    noLogs(unknown, "Bearer " + Token.ticket(USER, unknown).build()).andExpect(status().isNotFound());
  }

  @Test
  void refusesWithoutAValidTicket() throws Exception {
    noLogs(request.getId(), null).andExpect(status().isUnauthorized());
    noLogs(request.getId(), "Bearer lixo").andExpect(status().isUnauthorized());
    // O token do Admin não é ticket
    noLogs(request.getId(), "Bearer " + Token.valid().build()).andExpect(status().isUnauthorized());
    noLogs(request.getId(), "Bearer " + Token.ticket(USER, null).build()).andExpect(status().isUnauthorized());
    noLogs(request.getId(), "Bearer " + Token.ticket(USER, request.getId()).expiresAt(Instant.now().minusSeconds(300)).build())
        .andExpect(status().isUnauthorized());
    noLogs(request.getId(), "Bearer " + Token.ticket(USER, request.getId()).withoutExpiry().build()).andExpect(status().isUnauthorized());
    expectStillPending();
  }

  @Test
  void aTicketOnlyWorksForItsOwnRequestAndUser() throws Exception {
    UUID other = UUID.randomUUID();
    requests.save(new LogRequest(other, USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now(), Instant.now().plusSeconds(3600)));

    noLogs(request.getId(), "Bearer " + Token.ticket(USER, other).build()).andExpect(status().isForbidden());
    noLogs(UUID.randomUUID(), ticket()).andExpect(status().isForbidden());
    noLogs(request.getId(), "Bearer " + Token.ticket(USER + 1, request.getId()).build()).andExpect(status().isForbidden());
    expectStillPending();
  }

  @Test
  void onlyPostIsAllowed() throws Exception {
    // Fora do POST a rota nem é de ticket: cai no token do Admin, e o ticket não vale nele
    mvc.perform(get("/requests/" + request.getId() + "/no-logs").header("Authorization", ticket())).andExpect(status().isUnauthorized());
    // Com o token do Admin, nenhuma rota além das conhecidas existe
    mvc.perform(get("/requests/" + request.getId() + "/no-logs").header("Authorization", "Bearer " + Token.valid().build()))
        .andExpect(status().isForbidden());
    expectStillPending();
  }

  @Test
  void corsAllowsOnlyTheWebOrigin() throws Exception {
    String path = "/requests/" + request.getId() + "/no-logs";

    mvc.perform(options(path).header("Origin", WEB_ORIGIN).header("Access-Control-Request-Method", "POST")
        .header("Access-Control-Request-Headers", "authorization"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", WEB_ORIGIN));
    mvc.perform(options(path).header("Origin", "https://evil.example").header("Access-Control-Request-Method", "POST"))
        .andExpect(status().isForbidden());

    noLogs(request.getId(), ticket()).andExpect(status().isCreated());
  }
}
