package com.crm.crm_backend.projects.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.projects.domain.PmTaskPerson;

public interface PmTaskPersonRepository extends JpaRepository<PmTaskPerson, UUID> {

	List<PmTaskPerson> findByTaskId(UUID taskId);

	List<PmTaskPerson> findByTaskIdIn(Collection<UUID> taskIds);
}
