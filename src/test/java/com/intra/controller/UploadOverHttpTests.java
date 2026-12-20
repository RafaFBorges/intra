package com.intra.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.web.client.RestClient;

import com.intra.IntraTestBase;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;
import com.intra.service.LogRequest;

// Com o servidor de verdade (Tomcat): os limites de tamanho e de quantidade de partes valem aqui, não no MockMvc
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class UploadOverHttpTests extends IntraTestBase {

  private static final long USER = 3L;

  @LocalServerPort
  private int port;

  @Autowired
  private LogRequestPersistence requests;

  @Autowired
  private RequestFilePersistence files;

  private final LocalDate today = LocalDate.now(ZoneOffset.UTC);

  @BeforeEach
  void clean() {
    files.deleteAll();
    requests.deleteAll();
    resetFakeApi();
  }

  private static ByteArrayResource named(String name, byte[] content) {
    return new ByteArrayResource(content) {
      @Override
      public String getFilename() {
        return name;
      }
    };
  }

  private HttpStatusCode post(UUID id, LinkedMultiValueMap<String, Object> parts) {
    return RestClient.create("http://localhost:" + port).post().uri("/requests/{id}/files", id)
        .header("Authorization", "Bearer " + Token.ticket(USER, id).build())
        .contentType(MediaType.MULTIPART_FORM_DATA)
        .body(parts)
        .exchange((request, response) -> response.getStatusCode());
  }

  private UUID newRequest(int days) {
    UUID id = UUID.randomUUID();
    requests.save(new LogRequest(id, USER, 99L, today.minusDays(days), today, Instant.now(), Instant.now().plusSeconds(3600)));

    return id;
  }

  @Test
  void aFullMonthOfLogsIsAccepted() {
    UUID id = newRequest(30);
    LinkedMultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
    for (int i = 0; i <= 30; i++)
      parts.add("files", named(today.minusDays(i) + ".log", "linha\n".repeat(100).getBytes()));

    assertEquals(201, post(id, parts).value());
    assertEquals(31, files.findByRequestId(id).size());
  }

  @Test
  void aFileOverFiveMegabytesIsRefused() {
    UUID id = newRequest(2);
    LinkedMultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
    parts.add("files", named(today + ".log", new byte[5 * 1024 * 1024 + 1]));

    // O Tomcat responde 413 e pode fechar a conexão enquanto o cliente ainda envia (max-swallow-size, documentado no README): então o
    // cliente vê o 413 ou uma falha de rede, conforme a corrida. O que importa é que nada foi guardado
    try {
      assertEquals(413, post(id, parts).value());
    } catch (org.springframework.web.client.ResourceAccessException e) {
      // falha de rede: aceito
    }
    assertEquals(0, files.count());
  }

  @Test
  void aFileOfExactlyFiveMegabytesIsAccepted() {
    UUID id = newRequest(2);
    LinkedMultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
    parts.add("files", named(today + ".log", new byte[5 * 1024 * 1024]));

    assertEquals(201, post(id, parts).value());
  }
}
