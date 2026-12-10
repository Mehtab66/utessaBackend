package com.crm.crm_backend.timeclock.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** Someone picking up an open shift, or taking over a colleague's shift. */
@Getter
@Setter
@Entity
@Table(name = "tc_shift_trades")
public class ShiftTrade extends TcEntity {

	public static final String PICKUP = "PICKUP";
	public static final String GIVEAWAY = "GIVEAWAY";

	public static final String OFFERED = "OFFERED";
	public static final String PENDING = "PENDING";
	public static final String APPROVED = "APPROVED";
	public static final String DENIED = "DENIED";
	public static final String CANCELLED = "CANCELLED";

	@Column(nullable = false, length = 20)
	private String kind;

	@Column(name = "open_shift_id")
	private UUID openShiftId;

	@Column(name = "shift_id")
	private UUID shiftId;

	@Column(name = "from_user_id")
	private UUID fromUserId;

	@Column(name = "to_user_id")
	private UUID toUserId;

	@Column(nullable = false, length = 20)
	private String status;

	/** Checks it didn't pass (so a manager has to decide). */
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(nullable = false, columnDefinition = "jsonb")
	private List<String> problems = new ArrayList<>();

	@Column(columnDefinition = "TEXT")
	private String note;

	@Column(name = "decided_by")
	private UUID decidedBy;

	@Column(name = "decided_by_name")
	private String decidedByName;

	@Column(name = "decided_at")
	private Instant decidedAt;
}
