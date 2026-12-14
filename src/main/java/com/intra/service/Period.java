package com.intra.service;

import java.time.LocalDate;

// Regras do período pedido: data inicial menor ou igual à final, sem datas futuras e dentro dos 30 dias que o cliente mantém de log.
// "Hoje" é a data em UTC: o Admin que escolhe a data em UTC-3 nunca está à frente dela
public final class Period {

  public static final int CLIENT_LOG_DAYS = 30;

  private Period() {
  }

  public static void validate(LocalDate from, LocalDate to, LocalDate today) {
    if (from == null || to == null)
      throw new InvalidRequestException("from and to are required");
    if (from.isAfter(to))
      throw new InvalidRequestException("The start date must not be after the end date");
    if (to.isAfter(today))
      throw new InvalidRequestException("The period must not be in the future");
    if (from.isBefore(today.minusDays(CLIENT_LOG_DAYS)))
      throw new InvalidRequestException("The period must be within the last " + CLIENT_LOG_DAYS + " days");
  }
}
