package com.crm.crm_backend.calendar.domain;

import java.util.UUID;

import com.crm.crm_backend.shared.tenant.BaseTenantEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/** A guest on a calendar event, as Google reports it. */
@Getter
@Setter
@Entity
@Table(name = "cal_event_attendees")
public class CalEventAttendee extends BaseTenantEntity {

	@Id
	private UUID id;

	@Column(name = "event_id", nullable = false)
	private UUID eventId;

	private String email;

	@Column(name = "display_name")
	private String displayName;

	@Column(name = "response_status")
	private String responseStatus;

	@Column(name = "is_optional", nullable = false)
	private boolean optional;

	@Column(name = "is_organizer", nullable = false)
	private boolean organizer;

	@Column(name = "is_self", nullable = false)
	private boolean self;

	@Column(name = "is_resource", nullable = false)
	private boolean resource;

	@PrePersist
	void onCreate() {
		assignTenant();
		if (id == null) {
			id = UUID.randomUUID();
		}
	}
}
