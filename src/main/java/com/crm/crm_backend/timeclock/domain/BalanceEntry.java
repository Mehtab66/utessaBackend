package com.crm.crm_backend.timeclock.domain;

import java.math.BigDecimal;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** One line of a PTO or sick balance: hours earned from an approved timesheet, or a manager's adjustment. */
@Getter
@Setter
@Entity
@Table(name = "tc_balance_ledger")
public class BalanceEntry extends TcEntity {

	public static final String PTO = "PTO";
	public static final String SICK = "SICK";
	public static final String ACCRUAL = "ACCRUAL";
	public static final String ADJUSTMENT = "ADJUSTMENT";

	@Column(name = "user_id", nullable = false)
	private UUID userId;

	@Column(nullable = false)
	private String bank;

	@Column(nullable = false)
	private String kind;

	@Column(nullable = false)
	private BigDecimal hours;

	@Column(name = "timesheet_id")
	private UUID timesheetId;

	@Column(columnDefinition = "TEXT")
	private String note;

	@Column(name = "created_by")
	private UUID createdBy;

	@Column(name = "created_by_name")
	private String createdByName;
}
