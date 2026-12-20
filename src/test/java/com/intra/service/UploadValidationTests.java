package com.intra.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;

class UploadValidationTests {

  private static final LogRequest REQUEST = new LogRequest(UUID.randomUUID(), 3L, 99L, LocalDate.parse("2026-12-05"),
      LocalDate.parse("2026-12-10"), Instant.now(), Instant.now().plusSeconds(60));

  private static IncomingFile file(String name, long size) {
    return new IncomingFile(name, size, () -> null);
  }

  private static void ok(IncomingFile... files) {
    assertDoesNotThrow(() -> UploadService.validate(REQUEST, List.of(files)));
  }

  private static void refused(IncomingFile... files) {
    assertThrows(InvalidRequestException.class, () -> UploadService.validate(REQUEST, List.of(files)));
  }

  @Test
  void acceptsTheDaysOfThePeriodAndOneDayOfToleranceOnEachSide() {
    ok();
    // Arquivo vazio passa pela validação (é só não gravado)
    ok(file("2026-12-07.log", 0));
    ok(file("2026-12-04.log", 1), file("2026-12-07.log", 5 * 1024 * 1024), file("2026-12-11.log", 10));
  }

  @Test
  void refusesDaysBeyondTheTolerance() {
    refused(file("2026-12-03.log", 1));
    refused(file("2026-12-12.log", 1));
  }

  @Test
  void refusesBadNamesSizesAndDuplicates() {
    refused(file(null, 1));
    refused(file("2026-12-07.txt", 1));
    refused(file("../2026-12-07.log", 1));
    refused(file("2026-12-07.log", -1));
    refused(file("2026-12-07.log", 5 * 1024 * 1024 + 1));
    refused(file("2026-12-07.log", 1), file("2026-12-07.log", 1));
  }

  @Test
  void refusesMoreThanThirtyOneFiles() {
    LogRequest wide = new LogRequest(UUID.randomUUID(), 3L, 99L, LocalDate.parse("2026-11-01"), LocalDate.parse("2026-12-31"),
        Instant.now(), Instant.now().plusSeconds(60));
    List<IncomingFile> many = IntStream.range(0, 32).mapToObj(i -> file(LocalDate.parse("2026-11-01").plusDays(i) + ".log", 1)).toList();

    assertThrows(InvalidRequestException.class, () -> UploadService.validate(wide, many));
    assertDoesNotThrow(() -> UploadService.validate(wide, many.subList(0, 31)));
  }
}
