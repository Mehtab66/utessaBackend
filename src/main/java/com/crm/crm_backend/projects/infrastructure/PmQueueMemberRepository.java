package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmQueueMember;

public interface PmQueueMemberRepository extends JpaRepository<PmQueueMember, UUID> {
	List<PmQueueMember> findByQueueId(UUID queueId);
	List<PmQueueMember> findByQueueIdIn(java.util.Collection<UUID> queueIds);
	void deleteByQueueId(UUID queueId);
	boolean existsByQueueIdAndUserId(UUID queueId, UUID userId);
}
