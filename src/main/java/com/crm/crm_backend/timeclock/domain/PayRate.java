package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A person's hourly pay rate from a date on. The latest rate on or before a day applies to that day. */
@Getter
@Setter
@Entity
@Table(name = "tc_pay_rates")
public class PayRate extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "effective_from", nullable = false)
	private LocalDate effectiveFrom;

	@Column(name = "hourly_rate", nullable = false)
	private BigDecimal hourlyRate;

	/** Salaried / overtime-exempt: all hours count as regular. */
	@Column(name = "ot_exempt", nullable = false)
	private boolean otExempt;

	@Column(name = "created_by")
	private UUID createdBy;
}
