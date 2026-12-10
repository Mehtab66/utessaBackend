package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmComment;

public interface PmCommentRepository extends JpaRepository<PmComment, UUID> {

	List<PmComment> findByTaskIdOrderByCreatedAtAsc(UUID taskId);

	List<PmComment> findByTaskIdIn(Collection<UUID> taskIds);

	Optional<PmComment> findByIdAndOrganizationId(UUID id, UUID organizationId);
}
