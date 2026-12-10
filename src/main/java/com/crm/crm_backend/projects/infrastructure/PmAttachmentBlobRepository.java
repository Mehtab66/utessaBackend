package com.crm.crm_backend.projects.infrastructure;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmAttachmentBlob;

public interface PmAttachmentBlobRepository extends JpaRepository<PmAttachmentBlob, UUID> {
}
