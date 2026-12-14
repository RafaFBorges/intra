package com.intra.persistence;

import org.springframework.data.jpa.repository.JpaRepository;

import com.intra.service.AuditEntry;

public interface AuditPersistence extends JpaRepository<AuditEntry, Long> {
}
