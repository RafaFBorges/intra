package com.intra.dto;

import com.intra.service.LogRequest;

// Corpo de POST /requests/{id}/read-error. Só um código da lista fechada: um valor desconhecido faz o corpo ser recusado (400)
public record ReadErrorDTO(LogRequest.ReadError code) {
}
