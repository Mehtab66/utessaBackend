package com.crm.crm_backend.timeclock.infrastructure;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.AttendanceNotice;

public interface AttendanceNoticeRepository extends JpaRepository<AttendanceNotice, UUID> {

	Optional<AttendanceNotice> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<AttendanceNotice> findByOrganizationIdOrderByCreatedAtDesc(UUID organizationId);

	List<AttendanceNotice> findByOrganizationIdAndUserIdOrderByCreatedAtDesc(UUID organizationId, UUID userId);
}
