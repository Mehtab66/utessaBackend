package com.crm.crm_backend.calendar.infrastructure;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.calendar.domain.CalSyncLog;

public interface CalSyncLogRepository extends JpaRepository<CalSyncLog, UUID> {

	List<CalSyncLog> findTop50ByConnectionIdOrderByCreatedAtDesc(UUID connectionId);

	@Modifying
	@Query("delete from CalSyncLog l where l.createdAt < :cutoff")
	int deleteOlderThan(@Param("cutoff") Instant cutoff);
}
