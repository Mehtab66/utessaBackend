package com.crm.crm_backend.projects.infrastructure;

import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmChecklistTemplateItem;

public interface PmChecklistTemplateItemRepository extends JpaRepository<PmChecklistTemplateItem, UUID> {
	List<PmChecklistTemplateItem> findByTemplateIdOrderByPositionAsc(UUID templateId);
	void deleteByTemplateId(UUID templateId);
}
