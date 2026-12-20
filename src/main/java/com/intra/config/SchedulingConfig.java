package com.intra.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

// Liga as tarefas agendadas: a limpeza de retenção e o aviso à API de que um pedido foi concluído (CompletionNotifier).
// Sem isto nenhuma das duas roda, e os avisos à API param sem erro algum
@Configuration
@EnableScheduling
public class SchedulingConfig {
}
