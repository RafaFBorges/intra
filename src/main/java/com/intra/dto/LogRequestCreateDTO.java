package com.intra.dto;

import java.time.LocalDate;

// Corpo de POST /requests: de quem são os logs (id do usuário na API) e o período (datas em UTC, inclusive)
public record LogRequestCreateDTO(Long userId, LocalDate from, LocalDate to) {
}
