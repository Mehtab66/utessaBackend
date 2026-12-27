package com.crm.crm_backend.operations.domain;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@Entity
@Table(name = "ops_payer_enrollments")
public class PayerEnrollment extends OpsEntity {

	@Column(name = "staff_id", nullable = false)
	private UUID staffId;

	@Column(name = "payer_id", nullable = false)
	private UUID payerId;

	@Column(nullable = false)
	private String status;

	private String products;

	/** Two-letter state, when the payer enrolls by state. */
	private String state;

	@Column(name = "enrollment_type")
	private String enrollmentType;

	/** The practice group it is for. */
	@Column(name = "group_id")
	private UUID groupId;

	/** Name of that group, or what was typed here before groups existed. */
	@Column(name = "group_info")
	private String groupInfo;

	private String method;

	@Column(name = "submitted_on")
	private LocalDate submittedOn;

	private String reference;

	@Column(name = "provider_pin")
	private String providerPin;

	@Column(name = "effective_on")
	private LocalDate effectiveOn;

	@Column(name = "recred_due")
	private LocalDate recredDue;

	@Column(name = "follow_up_on")
	private LocalDate followUpOn;

	/** The team member who works on it and gets its reminders. */
	@Column(name = "owner_user_id")
	private UUID ownerUserId;

	/** Name of that member, or what was typed here before people could be chosen. */
	@Column(name = "owner_name")
	private String ownerName;

	@Column(columnDefinition = "TEXT")
	private String notes;

	@JdbcTypeCode(SqlTypes.JSON)
	@Column(nullable = false, columnDefinition = "jsonb")
	private List<Map<String, Object>> history = new ArrayList<>();
}
