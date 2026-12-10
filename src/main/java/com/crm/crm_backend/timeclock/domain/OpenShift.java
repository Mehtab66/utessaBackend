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

/** A shift with nobody on it yet. Eligible staff can pick it up. */
@Getter
@Setter
@Entity
@Table(name = "tc_open_shifts")
public class OpenShift extends TcEntity {

	public static final String OPEN = "OPEN";
	public static final String FILLED = "FILLED";
	public static final String CANCELLED = "CANCELLED";

	public static final String MANUAL = "MANUAL";
	public static final String TIME_OFF = "TIME_OFF";
	public static final String GIVEAWAY = "GIVEAWAY";

	@Column(name = "starts_at", nullable = false)
	private Instant startsAt;

	@Column(name = "ends_at", nullable = false)
	private Instant endsAt;

	@Column(columnDefinition = "TEXT")
	private String note;

	/** Role keys that may pick it up; empty = anyone. */
	@JdbcTypeCode(SqlTypes.JSON)
	@Column(name = "role_keys", nullable = false, columnDefinition = "jsonb")
	private List<String> roleKeys = new ArrayList<>();

	@Column(nullable = false, length = 20)
	private String status = OPEN;

	@Column(nullable = false, length = 20)
	private String source = MANUAL;

	@Column(name = "released_by")
	private UUID releasedBy;

	@Column(name = "filled_by")
	private UUID filledBy;

	@Column(name = "shift_id")
	private UUID shiftId;

	@Column(name = "created_by")
	private UUID createdBy;
}
