package com.intra.service;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.NoSuchFileException;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.intra.persistence.AuditPersistence;
import com.intra.persistence.LogRequestPersistence;
import com.intra.persistence.RequestFilePersistence;

// Leitura dos logs que os usuários enviaram, para Admin e Suporte. Cada download fica na auditoria (quem baixou os logs de quem)
@Service
public class LogFileService {

  public record FileContent(RequestFile file, InputStream content) {
  }

  private static final Logger log = LoggerFactory.getLogger(LogFileService.class);

  private final LogRequestPersistence requests;
  private final RequestFilePersistence files;
  private final AuditPersistence audit;
  private final FileStorage storage;
  private final Clock clock;

  public LogFileService(LogRequestPersistence requests, RequestFilePersistence files, AuditPersistence audit, FileStorage storage,
      Clock clock) {
    this.requests = requests;
    this.files = files;
    this.audit = audit;
    this.storage = storage;
    this.clock = clock;
  }

  // Os arquivos do pedido, do dia mais antigo ao mais novo. Passada a retenção eles já foram apagados: a lista volta vazia
  public List<RequestFile> list(UUID requestId) {
    LogRequest request = requests.findById(requestId).orElseThrow(() -> new RequestRefusedException(HttpStatus.NOT_FOUND, "Unknown request"));

    return sorted(files.findByRequestId(request.getId()));
  }

  // Abre um arquivo. O arquivo tem que ser DESTE pedido: o id sozinho não basta. Quem chama fecha o conteúdo
  public FileContent open(long actorId, UUID requestId, UUID fileId) {
    LogRequest request = requests.findById(requestId).orElseThrow(() -> new RequestRefusedException(HttpStatus.NOT_FOUND, "Unknown request"));
    RequestFile file = files.findById(fileId).filter(f -> f.getRequestId().equals(request.getId()))
        .orElseThrow(() -> new RequestRefusedException(HttpStatus.NOT_FOUND, "Unknown file"));

    InputStream content;
    try {
      content = storage.open(file.key());
    } catch (NoSuchFileException e) {
      // A linha existe e o conteúdo não: a retenção apagou há pouco, ou o disco perdeu o arquivo. Para quem baixa é "não há mais"
      log.warn("Stored file {} of request {} is missing from the storage", file.getId(), requestId);
      throw new RequestRefusedException(HttpStatus.NOT_FOUND, "File not available");
    } catch (IOException e) {
      // Permissão negada, erro de disco: não é "o arquivo não existe", e vira 500 (o motivo fica no log)
      throw new UncheckedIOException("Stored file " + file.getId() + " of request " + requestId + " could not be opened", e);
    }

    try {
      recordDownload(actorId, request);
    } catch (RuntimeException e) {
      // Sem auditoria não há download (banco fora do ar, por exemplo), e o arquivo já aberto não pode ficar sem fechar
      try {
        content.close();
      } catch (IOException closing) {
        e.addSuppressed(closing);
      }
      throw e;
    }

    return new FileContent(file, content);
  }

  // Confere o pedido e registra o download ANTES de o primeiro byte sair: depois que a resposta começa não dá mais para mudar o status.
  // Devolve os arquivos que o zip vai ter
  public List<RequestFile> prepareZip(long actorId, UUID requestId) {
    LogRequest request = requests.findById(requestId).orElseThrow(() -> new RequestRefusedException(HttpStatus.NOT_FOUND, "Unknown request"));
    List<RequestFile> found = sorted(files.findByRequestId(request.getId()));
    if (found.isEmpty())
      throw new RequestRefusedException(HttpStatus.NOT_FOUND, "No files");

    recordDownload(actorId, request);

    return found;
  }

  // Escreve o zip aos poucos, um arquivo por vez (nada fica inteiro na memória). Um arquivo que sumiu do disco é pulado e vai para o log:
  // os outros ainda valem. Se TODOS sumiram depois de prepareZip (a retenção apagou no meio), o zip sai sem entradas e o download já
  // está na auditoria: é raro e sem dano, e a resposta já começou, então não dá para virar 404 aqui
  public void writeZip(List<RequestFile> toZip, OutputStream out) throws IOException {
    ZipOutputStream zip = new ZipOutputStream(out);
    for (RequestFile file : toZip) {
      try (InputStream in = storage.open(file.key())) {
        zip.putNextEntry(new ZipEntry(file.getName()));
        in.transferTo(zip);
        zip.closeEntry();
      } catch (NoSuchFileException e) {
        log.warn("Stored file {} of request {} is missing and was left out of the zip", file.getId(), file.getRequestId());
      }
    }
    zip.finish();
    zip.flush();
  }

  private void recordDownload(long actorId, LogRequest request) {
    audit.save(new AuditEntry(clock.instant(), actorId, AuditEntry.Action.FILES_DOWNLOADED, request.getId(), request.getUserId()));
  }

  private static List<RequestFile> sorted(List<RequestFile> found) {
    return found.stream().sorted(Comparator.comparing(RequestFile::getName)).toList();
  }
}
