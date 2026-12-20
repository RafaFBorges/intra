package com.intra.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

import com.intra.IntraTestBase;
import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;
import com.intra.service.AuditEntry;
import com.intra.service.LogRequest;

@SpringBootTest
@AutoConfigureMockMvc
class UploadTests extends IntraTestBase {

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
  private com.intra.service.CompletionNotifier notifier;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);
  private LogRequest request;

  @BeforeEach
  void setUp() throws IOException {
    files.deleteAll();
    requests.deleteAll();
    audit.deleteAll();
    resetFakeApi();
    // Pedido de 3 dias: de hoje-3 a hoje-1
    request = requests.save(new LogRequest(UUID.randomUUID(), USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now(),
        Instant.now().plusSeconds(3600)));
    try (Stream<Path> children = Files.list(STORAGE)) {
      children.forEach(UploadTests::deleteTree);
    }
  }

  private static void deleteTree(Path path) {
    try (Stream<Path> all = Files.walk(path)) {
      all.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private String ticket() {
    return "Bearer " + Token.ticket(USER, request.getId()).build();
  }

  private static MockMultipartFile file(String name, String content) {
    return new MockMultipartFile("files", name, "text/plain", content.getBytes(StandardCharsets.UTF_8));
  }

  private ResultActions upload(UUID id, String authorization, MockMultipartFile... parts) throws Exception {
    MockMultipartHttpServletRequestBuilder builder = multipart("/requests/" + id + "/files");
    for (MockMultipartFile part : parts)
      builder.file(part);
    if (authorization != null)
      builder.header("Authorization", authorization);

    return mvc.perform(builder);
  }

  private ResultActions upload(MockMultipartFile... parts) throws Exception {
    return upload(request.getId(), ticket(), parts);
  }

  private String day(int daysAgo) {
    return today.minusDays(daysAgo) + ".log";
  }

  // Onde o conteúdo do arquivo foi gravado (a chave está na linha do banco)
  private Path stored(String name) {
    var row = files.findByRequestId(request.getId()).stream().filter(f -> f.getName().equals(name)).findFirst().orElseThrow();

    return STORAGE.resolve(row.key());
  }

  private void expectRefusedAndNothingKept(ResultActions result, int expectedStatus) throws Exception {
    result.andExpect(status().is(expectedStatus));

    assertEquals(0, files.count());
    assertEquals(LogRequest.Status.PENDING, requests.findById(request.getId()).orElseThrow().getStatus());
    assertTrue(fakeApiCompletions().isEmpty());
    assertFalse(Files.exists(STORAGE.resolve(request.getId().toString())));
  }

  @Test
  void storesTheFilesAndConcludesTheRequest() throws Exception {
    upload(file(day(3), "linha 1\nlinha 2\n"), file(day(1), "outra"))
        .andExpect(status().isCreated())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.id").value(request.getId().toString()))
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.fileCount").value(2));

    assertEquals("linha 1\nlinha 2\n", Files.readString(stored(day(3))));
    assertEquals("outra", Files.readString(stored(day(1))));

    var saved = files.findByRequestId(request.getId());
    assertEquals(2, saved.size());
    assertEquals(16L, saved.stream().filter(f -> f.getName().equals(day(3))).findFirst().orElseThrow().getSizeBytes());

    var done = requests.findById(request.getId()).orElseThrow();
    assertEquals(LogRequest.Status.COMPLETED, done.getStatus());
    assertEquals(2, done.getFileCount());
    assertTrue(done.getCompletedAt() != null);

    var entries = audit.findAll();
    assertEquals(1, entries.size());
    assertEquals(AuditEntry.Action.FILES_RECEIVED, entries.get(0).getAction());
    assertEquals(USER, entries.get(0).getActorId());

    // O envio não chama a API (não prende a thread do Tomcat): quem avisa, com a chave de serviço, é o notifier
    assertEquals(0, fakeApiCompletions().size());
    assertEquals(1, notifier.notifyPending());
    var completions = fakeApiCompletions();
    assertEquals(1, completions.size());
    assertEquals("/internal/log-requests/" + request.getId() + "/complete", completions.get(0).path());
    assertEquals(SERVICE_KEY, completions.get(0).serviceKey());
  }

  @Test
  void aValidPeriodWithOnlyAnEmptyFileConcludesWithZeroFiles() throws Exception {
    // Quem não tem log nenhum envia o arquivo do dia vazio: conclui com 0 arquivos
    upload(file(day(2), ""))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.fileCount").value(0));

    assertEquals(0, files.count());
    assertEquals(1, notifier.notifyPending());
    assertEquals(1, fakeApiCompletions().size());
  }

  @Test
  void aRequestWithoutTheFilesFieldIsRefusedAndStaysPending() throws Exception {
    // Nenhuma parte, ou um campo com outro nome: 400, e o pedido continua pendente para o cliente corrigir e tentar de novo
    upload().andExpect(status().isBadRequest());
    upload(new MockMultipartFile("logs", day(2), "text/plain", "x".getBytes(StandardCharsets.UTF_8))).andExpect(status().isBadRequest());

    assertEquals(LogRequest.Status.PENDING, requests.findById(request.getId()).orElseThrow().getStatus());
    assertEquals(0, fakeApiCompletions().size());

    upload(file(day(2), "x")).andExpect(status().isCreated());
  }

  @Test
  void aRequestGetsOnlyOneResponse() throws Exception {
    upload(file(day(2), "primeiro")).andExpect(status().isCreated());
    resetFakeApi();

    upload(file(day(2), "segundo")).andExpect(status().isConflict()).andExpect(jsonPath("$.message").value("pedido já respondido"));

    // Nada mudou; a API já tinha confirmado, então não é avisada de novo
    assertEquals("primeiro", Files.readString(stored(day(2))));
    assertEquals(1, files.count());
    assertTrue(fakeApiCompletions().isEmpty());
  }

  @Test
  void theApiIsToldByTheNotifierAfterTheRequestIsConcluded() throws Exception {
    upload(file(day(2), "x")).andExpect(status().isCreated());
    // Nenhuma chamada à API dentro do envio
    assertEquals(0, fakeApiCalls().size());
    assertEquals(null, requests.findById(request.getId()).orElseThrow().getApiNotifiedAt());

    assertEquals(1, notifier.notifyPending());

    assertTrue(requests.findById(request.getId()).orElseThrow().getApiNotifiedAt() != null);
  }

  @Test
  void ifTheApiDoesNotConfirmTheRequestStaysToBeNotified() throws Exception {
    fakeApiCompleteStatus(503);

    // O cliente recebe o 201 mesmo assim: os arquivos estão guardados
    upload(file(day(2), "x")).andExpect(status().isCreated());
    assertEquals(0, notifier.notifyPending());

    var done = requests.findById(request.getId()).orElseThrow();
    assertEquals(LogRequest.Status.COMPLETED, done.getStatus());
    assertEquals(null, done.getApiNotifiedAt());
    assertEquals(1, fakeApiCompletions().size());

    // A API voltou: a rodada seguinte confirma
    resetFakeApi();
    assertEquals(1, notifier.notifyPending());
  }

  @Test
  void aRetryAfterALostNoticeDoesNotCallTheApiInline() throws Exception {
    fakeApiCompleteStatus(503);
    upload(file(day(2), "primeiro")).andExpect(status().isCreated());

    // O cliente tenta de novo e recebe 409 sem que o servidor chame a API na hora: o reenvio é do CompletionNotifier
    resetFakeApi();
    upload(file(day(2), "segundo")).andExpect(status().isConflict());

    assertEquals(0, fakeApiCalls().size());
    assertEquals(null, requests.findById(request.getId()).orElseThrow().getApiNotifiedAt());
    assertEquals("primeiro", Files.readString(stored(day(2))));
  }

  @Test
  void acceptsFilesOneDayOutsideThePeriodForTheTimeZone() throws Exception {
    upload(file(day(4), "a"), file(day(0), "b")).andExpect(status().isCreated()).andExpect(jsonPath("$.fileCount").value(2));
  }

  @Test
  void refusesWithoutATicket() throws Exception {
    upload(request.getId(), null, file(day(2), "x")).andExpect(status().isUnauthorized());
    expectRefusedAndNothingKept(upload(request.getId(), "Bearer lixo", file(day(2), "x")), 401);
  }

  @Test
  void anAdminTokenIsNotATicketAndATicketIsNotAnAdminToken() throws Exception {
    expectRefusedAndNothingKept(upload(request.getId(), "Bearer " + Token.valid().build(), file(day(2), "x")), 401);

    mvc.perform(get("/requests").header("Authorization", ticket())).andExpect(status().isUnauthorized());
  }

  @Test
  void refusesATicketWithoutTheRequestOrWithAnotherAudience() throws Exception {
    expectRefusedAndNothingKept(upload(request.getId(), "Bearer " + Token.ticket(USER, null).build(), file(day(2), "x")), 401);
    expectRefusedAndNothingKept(
        upload(request.getId(), "Bearer " + Token.ticket(USER, request.getId()).audience("minhascontas-api").build(), file(day(2), "x")), 401);
    expectRefusedAndNothingKept(
        upload(request.getId(), "Bearer " + Token.ticket(USER, request.getId()).requestId("not-a-uuid").build(), file(day(2), "x")), 401);
    expectRefusedAndNothingKept(
        upload(request.getId(), "Bearer " + Token.ticket(USER, request.getId()).expiresAt(Instant.now().minusSeconds(300)).build(),
            file(day(2), "x")), 401);
    // Sem "exp" ou com vencimento além do teto de 1 hora: o ticket não vale
    expectRefusedAndNothingKept(
        upload(request.getId(), "Bearer " + Token.ticket(USER, request.getId()).withoutExpiry().build(), file(day(2), "x")), 401);
    expectRefusedAndNothingKept(upload(request.getId(),
        "Bearer " + Token.ticket(USER, request.getId()).expiresAt(Instant.now().plusSeconds(3 * 3600)).build(), file(day(2), "x")), 401);
  }

  @Test
  void aTicketOnlyWorksForItsOwnRequest() throws Exception {
    UUID other = UUID.randomUUID();
    requests.save(new LogRequest(other, USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now(), Instant.now().plusSeconds(3600)));

    // Ticket do outro pedido na rota deste (e o contrário): 403 sem dizer se o pedido existe
    expectRefusedAndNothingKept(upload(request.getId(), "Bearer " + Token.ticket(USER, other).build(), file(day(2), "x")), 403);
    upload(UUID.randomUUID(), ticket(), file(day(2), "x")).andExpect(status().isForbidden());
  }

  @Test
  void aTicketOnlyWorksForItsOwnUser() throws Exception {
    expectRefusedAndNothingKept(upload(request.getId(), "Bearer " + Token.ticket(USER + 1, request.getId()).build(), file(day(2), "x")), 403);
  }

  @Test
  void unknownRequestIsNotFound() throws Exception {
    UUID unknown = UUID.randomUUID();

    upload(unknown, "Bearer " + Token.ticket(USER, unknown).build(), file(day(2), "x"))
        .andExpect(status().isNotFound()).andExpect(jsonPath("$.message").value("pedido não encontrado"));
  }

  @Test
  void anExpiredRequestIsGone() throws Exception {
    UUID expired = UUID.randomUUID();
    requests.save(new LogRequest(expired, USER, 99L, today.minusDays(3), today.minusDays(1), Instant.now().minusSeconds(7200),
        Instant.now().minusSeconds(60)));

    upload(expired, "Bearer " + Token.ticket(USER, expired).build(), file(day(2), "x"))
        .andExpect(status().isGone()).andExpect(jsonPath("$.message").value("pedido vencido"));
  }

  @Test
  void refusesInvalidFilesAsAWholeWithoutStoringAnything() throws Exception {
    // um arquivo ruim recusa o envio inteiro, mesmo ao lado de um bom
    MockMultipartFile good = file(day(2), "ok");
    for (String name : new String[] { "../" + day(2), "a/" + day(2), "..\\" + day(2), day(2) + ".txt", "log.log", "2026-13-40.log",
        "2026-02-30.log", "x" + day(2), day(2) + "\n", "", ".log" }) {
      expectRefusedAndNothingKept(upload(good, file(name, "x")), 400);
    }
    // fora do período (além da tolerância de um dia) e no futuro
    expectRefusedAndNothingKept(upload(good, file(day(5), "x")), 400);
    expectRefusedAndNothingKept(upload(good, file(today.plusDays(2) + ".log", "x")), 400);
    // repetido e vazio
    expectRefusedAndNothingKept(upload(file(day(2), "a"), file(day(2), "b")), 400);
  }

  @Test
  void anEmptyFileIsSkippedWithoutFailingTheOthers() throws Exception {
    upload(file(day(2), "conteúdo"), file(day(1), ""))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.status").value("COMPLETED"))
        .andExpect(jsonPath("$.fileCount").value(1));

    assertEquals(1, files.count());
    assertEquals("conteúdo", Files.readString(stored(day(2))));
  }

  @Test
  void anEmptyFileStillHasToHaveAValidName() throws Exception {
    expectRefusedAndNothingKept(upload(file("../" + day(1), "")), 400);
    expectRefusedAndNothingKept(upload(file(day(2), ""), file(day(2), "x")), 400);
  }

  @Test
  void refusesMoreThanThirtyOneFiles() throws Exception {
    // 32 nomes distintos dentro da tolerância não existem num pedido curto: usa um pedido do mês inteiro
    UUID wide = UUID.randomUUID();
    requests.save(new LogRequest(wide, USER, 99L, today.minusDays(30), today, Instant.now(), Instant.now().plusSeconds(3600)));
    MockMultipartFile[] parts = new MockMultipartFile[32];
    for (int i = 0; i < parts.length; i++)
      parts[i] = file(today.minusDays(i) + ".log", "x");

    upload(wide, "Bearer " + Token.ticket(USER, wide).build(), parts).andExpect(status().isBadRequest());
    assertEquals(0, files.count());
  }

  @Test
  void aRequestThatIsNotMultipartIsRefused() throws Exception {
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/requests/" + request.getId() + "/files")
        .header("Authorization", ticket()).contentType("application/json").content("{}"))
        .andExpect(status().is4xxClientError());

    assertEquals(0, files.count());
  }

  @Test
  void corsAllowsOnlyTheWebOriginOnTheUploadRoute() throws Exception {
    String path = "/requests/" + request.getId() + "/files";

    mvc.perform(options(path).header("Origin", WEB_ORIGIN).header("Access-Control-Request-Method", "POST")
        .header("Access-Control-Request-Headers", "authorization,content-type"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", WEB_ORIGIN))
        .andExpect(header().doesNotExist("Access-Control-Allow-Credentials"));

    mvc.perform(options(path).header("Origin", "https://evil.example").header("Access-Control-Request-Method", "POST"))
        .andExpect(status().isForbidden());

    // As rotas do admin não têm CORS, nem para o Web
    mvc.perform(options("/requests").header("Origin", WEB_ORIGIN).header("Access-Control-Request-Method", "GET"))
        .andExpect(status().isForbidden());
  }

  @Test
  void theUploadResponseCarriesTheCorsHeaderForTheWebOrigin() throws Exception {
    upload(request.getId(), ticket(), file(day(2), "x"))
        .andExpect(status().isCreated());

    var builder = multipart("/requests/" + UUID.randomUUID() + "/files").file(file(day(2), "x")).header("Origin", WEB_ORIGIN)
        .header("Authorization", ticket());
    mvc.perform(builder).andExpect(header().string("Access-Control-Allow-Origin", WEB_ORIGIN));
  }
}
