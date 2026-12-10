package com.crm.crm_backend.timeclock.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** The employee ID a payroll provider (ADP, Paychex, ...) knows a person by. */
@Getter
@Setter
@Entity
@Table(name = "tc_payroll_ids")
public class PayrollId extends TcEntity {

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(name = "payroll_id", nullable = false, length = 50)
	private String payrollId;
}
