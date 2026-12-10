package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmAttachment;

public interface PmAttachmentRepository extends JpaRepository<PmAttachment, UUID> {

	List<PmAttachment> findByTaskIdOrderByCreatedAtAsc(UUID taskId);

	List<PmAttachment> findByTaskIdIn(Collection<UUID> taskIds);

	Optional<PmAttachment> findByIdAndOrganizationId(UUID id, UUID organizationId);

	long countByTaskId(UUID taskId);
}
