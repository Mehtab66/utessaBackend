package com.crm.crm_backend.timeclock.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;

import com.crm.crm_backend.timeclock.domain.ShiftTrade;

public interface ShiftTradeRepository extends JpaRepository<ShiftTrade, UUID> {

	Optional<ShiftTrade> findByIdAndOrganizationId(UUID id, UUID organizationId);

	List<ShiftTrade> findByOrganizationIdAndStatusInOrderByCreatedAtDesc(UUID organizationId, Collection<String> statuses);

	List<ShiftTrade> findByOrganizationIdAndShiftIdAndStatusIn(UUID organizationId, UUID shiftId, Collection<String> statuses);

	List<ShiftTrade> findByOrganizationIdAndOpenShiftIdAndStatusIn(UUID organizationId, UUID openShiftId, Collection<String> statuses);
}
