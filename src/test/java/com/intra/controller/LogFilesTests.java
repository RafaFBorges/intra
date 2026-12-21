package com.intra.controller;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import com.intra.IntraTestBase;
import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;
import com.intra.service.AuditEntry;
import com.intra.service.FileStorage;
import com.intra.service.LogFileService;
import com.intra.service.LogRequest;
import com.intra.service.RequestFile;

// GET /requests/{id}/files, /files/{fileId} e /download: Admin e Suporte leem o que o usuário enviou
@SpringBootTest
@AutoConfigureMockMvc
class LogFilesTests extends IntraTestBase {

  private static final long USER = 3L;
  private static final long ACTOR = 7L;

  @Autowired
  private MockMvc mvc;

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private RequestFilePersistence files;

  @Autowired
  private AuditPersistence audit;

  @Autowired
  private JdbcTemplate jdbc;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);
  private UUID requestId;
  private final Map<String, RequestFile> stored = new LinkedHashMap<>();

  @BeforeEach
  void setUp() throws IOException {
    files.deleteAll();
    requests.deleteAll();
    audit.deleteAll();
    stored.clear();
    try (Stream<Path> children = Files.list(STORAGE)) {
      children.filter(p -> !p.getFileName().toString().equals(".tmp")).forEach(LogFilesTests::deleteTree);
    }

    requestId = UUID.randomUUID();
    requests.save(new LogRequest(requestId, USER, ACTOR, today.minusDays(3), today.minusDays(1), Instant.now(), Instant.now().plusSeconds(3600)));
    // Os dois arquivos do envio, gravados fora de ordem para provar que a lista ordena
    store(requestId, today.minusDays(1) + ".log", "linha do dia 1\n");
    store(requestId, today.minusDays(2) + ".log", "{\"event\":\"click\"}\n{\"event\":\"click\"}\n");
    jdbc.update("update requests set status = 'COMPLETED', file_count = 2, completed_at = ? where id = ?",
        Timestamp.from(Instant.now()), requestId);
  }

  private static void deleteTree(Path path) {
    try (Stream<Path> all = Files.walk(path)) {
      all.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private RequestFile store(UUID request, String name, String content) throws IOException {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    RequestFile file = new RequestFile(request, UUID.randomUUID(), name, bytes.length, Instant.now());
    Path target = STORAGE.resolve(file.key());
    Files.createDirectories(target.getParent());
    Files.write(target, bytes);
    files.save(file);
    stored.put(name, file);

    return file;
  }

  private static String bearer(Token token) {
    return "Bearer " + token.build();
  }

  private String support() {
    return bearer(Token.valid().role("SUPPORT").subject(String.valueOf(ACTOR)));
  }

  @Test
  void listsTheFilesOfARequestOldestDayFirstWithoutTheStorageKey() throws Exception {
    var body = mvc.perform(get("/requests/" + requestId + "/files").header("Authorization", support()))
        .andExpect(status().isOk())
        .andExpect(header().string("Cache-Control", "no-store"))
        .andExpect(jsonPath("$.length()").value(2))
        .andExpect(jsonPath("$[0].name").value(today.minusDays(2) + ".log"))
        .andExpect(jsonPath("$[1].name").value(today.minusDays(1) + ".log"))
        .andExpect(jsonPath("$[0].sizeBytes").value(stored.get(today.minusDays(2) + ".log").getSizeBytes()))
        .andExpect(jsonPath("$[0].id").value(stored.get(today.minusDays(2) + ".log").getId().toString()))
        .andReturn().getResponse().getContentAsString();

    // O caminho em disco não sai do intra
    assertFalse(body.contains("storage"));
    assertFalse(body.contains(requestId + "/"));
    // Listar não é baixar: nada na auditoria
    assertEquals(0, audit.count());
  }

  @Test
  void aRequestWithoutFilesListsNothing() throws Exception {
    UUID empty = UUID.randomUUID();
    requests.save(new LogRequest(empty, USER, ACTOR, today.minusDays(3), today.minusDays(1), Instant.now(), Instant.now().plusSeconds(3600)));

    mvc.perform(get("/requests/" + empty + "/files").header("Authorization", support()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
    mvc.perform(get("/requests/" + empty + "/download").header("Authorization", support())).andExpect(status().isNotFound());
  }

  @Test
  void downloadsOneFileAsAnAttachmentAndAuditsIt() throws Exception {
    RequestFile file = stored.get(today.minusDays(2) + ".log");

    var response = mvc.perform(get("/requests/" + requestId + "/files/" + file.getId()).header("Authorization", support()))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/octet-stream"))
        .andExpect(header().string("Content-Disposition", "attachment; filename=\"" + file.getName() + "\""))
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("Cache-Control", "no-store"))
        .andReturn().getResponse();

    assertArrayEquals(Files.readAllBytes(STORAGE.resolve(file.key())), response.getContentAsByteArray());
    var entries = audit.findAll();
    assertEquals(1, entries.size());
    assertEquals(AuditEntry.Action.FILES_DOWNLOADED, entries.get(0).getAction());
    assertEquals(ACTOR, entries.get(0).getActorId());
    assertEquals(USER, entries.get(0).getTargetUserId());
    assertEquals(requestId, entries.get(0).getRequestId());
  }

  @Test
  void downloadsEverythingAsAZip() throws Exception {
    var response = mvc.perform(get("/requests/" + requestId + "/download").header("Authorization", support()))
        .andExpect(status().isOk())
        .andExpect(header().string("Content-Type", "application/zip"))
        .andExpect(header().string("Content-Disposition", "attachment; filename=\"logs-" + requestId + ".zip\""))
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andReturn().getResponse();

    Map<String, String> entries = new LinkedHashMap<>();
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
      for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry())
        entries.put(entry.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
    }
    assertEquals(2, entries.size());
    assertEquals("{\"event\":\"click\"}\n{\"event\":\"click\"}\n", entries.get(today.minusDays(2) + ".log"));
    assertEquals("linha do dia 1\n", entries.get(today.minusDays(1) + ".log"));
    assertEquals(1, audit.count());
    assertEquals(AuditEntry.Action.FILES_DOWNLOADED, audit.findAll().get(0).getAction());
  }

  @Test
  void unknownRequestsAndFilesAreNotFound() throws Exception {
    UUID unknown = UUID.randomUUID();
    RequestFile file = stored.get(today.minusDays(2) + ".log");

    mvc.perform(get("/requests/" + unknown + "/files").header("Authorization", support())).andExpect(status().isNotFound());
    mvc.perform(get("/requests/" + unknown + "/files/" + file.getId()).header("Authorization", support())).andExpect(status().isNotFound());
    mvc.perform(get("/requests/" + unknown + "/download").header("Authorization", support())).andExpect(status().isNotFound());
    mvc.perform(get("/requests/" + requestId + "/files/" + unknown).header("Authorization", support())).andExpect(status().isNotFound());
    // Um id que não é UUID
    mvc.perform(get("/requests/" + requestId + "/files/nao-e-uuid").header("Authorization", support())).andExpect(status().isBadRequest());
    assertEquals(0, audit.count());
  }

  @Test
  void aFileCannotBeReadThroughAnotherRequest() throws Exception {
    UUID other = UUID.randomUUID();
    requests.save(new LogRequest(other, 4L, ACTOR, today.minusDays(3), today.minusDays(1), Instant.now(), Instant.now().plusSeconds(3600)));
    RequestFile file = stored.get(today.minusDays(2) + ".log");

    mvc.perform(get("/requests/" + other + "/files/" + file.getId()).header("Authorization", support())).andExpect(status().isNotFound());
    assertEquals(0, audit.count());
  }

  @Test
  void aFileMissingFromTheDiskIsNotFoundAndNotAudited() throws Exception {
    RequestFile file = stored.get(today.minusDays(2) + ".log");
    Files.delete(STORAGE.resolve(file.key()));

    mvc.perform(get("/requests/" + requestId + "/files/" + file.getId()).header("Authorization", support())).andExpect(status().isNotFound());
    assertEquals(0, audit.count());

    // No zip, o que sumiu fica de fora e o resto vai
    var response = mvc.perform(get("/requests/" + requestId + "/download").header("Authorization", support()))
        .andExpect(status().isOk()).andReturn().getResponse();
    try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(response.getContentAsByteArray()))) {
      assertEquals(today.minusDays(1) + ".log", zip.getNextEntry().getName());
      assertNull(zip.getNextEntry());
    }
  }

  @Test
  void onlyAdminAndSupportCanRead() throws Exception {
    String path = "/requests/" + requestId + "/files";
    String one = path + "/" + stored.get(today.minusDays(2) + ".log").getId();
    String all = "/requests/" + requestId + "/download";

    for (String url : new String[] { path, one, all }) {
      mvc.perform(get(url)).andExpect(status().isUnauthorized());
      mvc.perform(get(url).header("Authorization", bearer(Token.valid().role("USER")))).andExpect(status().isForbidden());
      // O ticket do usuário não abre a leitura, nem o do próprio dono dos arquivos
      mvc.perform(get(url).header("Authorization", bearer(Token.ticket(USER, requestId)))).andExpect(status().isUnauthorized());
    }
    // Admin também lê (só a lista aqui: baixar deixaria entradas na auditoria, e os downloads já têm os seus testes)
    mvc.perform(get(path).header("Authorization", bearer(Token.valid().role("ADMIN")))).andExpect(status().isOk());
    assertEquals(0, audit.count());
  }

  @Test
  void aFailedAuditClosesTheOpenedFileAndOtherDiskErrorsAreNotNotFound() throws Exception {
    RequestFile file = stored.get(today.minusDays(2) + ".log");
    int[] opened = { 0 };
    int[] closed = { 0 };
    FileStorage counting = new FileStorage() {
      @Override
      public void put(String key, InputStream data) {
      }

      @Override
      public InputStream open(String key) throws IOException {
        opened[0]++;

        return new FilterInputStream(Files.newInputStream(STORAGE.resolve(key))) {
          @Override
          public void close() throws IOException {
            closed[0]++;
            super.close();
          }
        };
      }

      @Override
      public void delete(String key) {
      }
    };
    AuditPersistence brokenAudit = mock(AuditPersistence.class);
    when(brokenAudit.save(any())).thenThrow(new IllegalStateException("database down"));

    LogFileService service = new LogFileService(requests, files, brokenAudit, counting, Clock.systemUTC());

    assertThrows(IllegalStateException.class, () -> service.open(ACTOR, requestId, file.getId()));
    assertEquals(1, opened[0]);
    assertEquals(1, closed[0]);

    // Um erro de disco que não é "o arquivo não existe" não vira 404
    FileStorage denied = new FileStorage() {
      @Override
      public void put(String key, InputStream data) {
      }

      @Override
      public InputStream open(String key) throws IOException {
        throw new AccessDeniedException(key);
      }

      @Override
      public void delete(String key) {
      }
    };
    assertThrows(UncheckedIOException.class,
        () -> new LogFileService(requests, files, audit, denied, Clock.systemUTC()).open(ACTOR, requestId, file.getId()));
    assertEquals(0, audit.count());
  }

  @Test
  void aDiskErrorWhileReadingIsAnInternalErrorInTheSameFormat() throws Exception {
    RequestFile file = stored.get(today.minusDays(2) + ".log");
    // Precisa de permissões POSIX
    assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"), "sistema de arquivos sem permissões POSIX");
    Path folder = STORAGE.resolve(file.key()).getParent();
    // Sem permissão na pasta do envio: abrir não é "arquivo inexistente", é erro de leitura
    Files.setPosixFilePermissions(folder, Set.of());
    try {
      // Quem ignora permissões (root, em CI ou Docker) consegue ler: o teste não tem o que provar e é pulado, em vez de falhar
      assumeFalse(Files.isReadable(folder), "o usuário ignora permissões (root)");
      mvc.perform(get("/requests/" + requestId + "/files/" + file.getId()).header("Authorization", support()))
          .andExpect(status().isInternalServerError())
          .andExpect(jsonPath("$.message").value("erro interno"));
    } finally {
      Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"));
    }
    assertEquals(0, audit.count());
  }

  @Test
  void theReadRoutesAreOnlyGet() throws Exception {
    mvc.perform(post("/requests/" + requestId + "/download").header("Authorization", support())).andExpect(status().is4xxClientError());
    assertEquals(0, audit.count());
  }
}
