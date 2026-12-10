package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmCustomValue;

public interface PmCustomValueRepository extends JpaRepository<PmCustomValue, UUID> {
	List<PmCustomValue> findByEntityTypeAndEntityId(String entityType, UUID entityId);
	List<PmCustomValue> findByEntityTypeAndEntityIdIn(String entityType, Collection<UUID> entityIds);
	Optional<PmCustomValue> findByFieldIdAndEntityTypeAndEntityId(UUID fieldId, String entityType, UUID entityId);
	void deleteByFieldId(UUID fieldId);
}
