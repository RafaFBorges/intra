package com.intra.service;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

class PeriodTests {

  private static final LocalDate TODAY = LocalDate.parse("2026-12-14");

  private static void valid(String from, String to) {
    assertDoesNotThrow(() -> Period.validate(LocalDate.parse(from), LocalDate.parse(to), TODAY));
  }

  private static void invalid(String from, String to) {
    assertThrows(InvalidRequestException.class, () -> Period.validate(LocalDate.parse(from), LocalDate.parse(to), TODAY));
  }

  @Test
  void acceptsAnyPeriodInsideTheLastThirtyDays() {
    valid("2026-12-14", "2026-12-14");
    valid("2026-12-01", "2026-12-14");
    valid("2026-11-14", "2026-11-14");
    valid("2026-11-14", "2026-12-14");
  }

  @Test
  void refusesStartAfterEnd() {
    invalid("2026-12-10", "2026-12-09");
  }

  @Test
  void refusesFutureDates() {
    invalid("2026-12-14", "2026-12-15");
    invalid("2026-12-15", "2026-12-15");
  }

  @Test
  void refusesDatesOlderThanTheClientLogRetention() {
    invalid("2026-11-13", "2026-12-14");
    invalid("2026-11-01", "2026-11-05");
  }

  @Test
  void refusesMissingDates() {
    assertThrows(InvalidRequestException.class, () -> Period.validate(null, TODAY, TODAY));
    assertThrows(InvalidRequestException.class, () -> Period.validate(TODAY, null, TODAY));
  }
}
