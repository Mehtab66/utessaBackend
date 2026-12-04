package com.crm.crm_backend.team.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.Setter;

/**
 * An invite to join a practice. Only a SHA-256 hash of the link token is stored, so a database
 * read never reveals a working link. Not a BaseTenantEntity: accepting runs without a session.
 */
@Getter
@Setter
@Entity
@Table(name = "org_invitations")
public class Invitation {

	@Id
	private UUID id;

	@Column(name = "organization_id", nullable = false, updatable = false)
	private UUID organizationId;

	@Column(nullable = false)
	private String email;

	@Column(name = "full_name")
	private String fullName;

	@Column(nullable = false)
	private String role;

	/** Set when the invite is for a role the practice added (role is then MEMBER). */
	@Column(name = "custom_role_id")
	private UUID customRoleId;

	@Column(name = "staff_member_id")
	private UUID staffMemberId;

	@Column(name = "token_hash", nullable = false)
	private String tokenHash;

	@Column(name = "invited_by")
	private UUID invitedBy;

	@Column(name = "expires_at", nullable = false)
	private Instant expiresAt;

	@Column(name = "accepted_at")
	private Instant acceptedAt;

	@Column(name = "cancelled_at")
	private Instant cancelledAt;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	@PrePersist
	void onCreate() {
		if (id == null) {
			id = UUID.randomUUID();
		}
		createdAt = Instant.now();
		updatedAt = createdAt;
	}

	@PreUpdate
	void onUpdate() {
		updatedAt = Instant.now();
	}

	/** Open = not accepted, not cancelled and not past its expiry. Open invites hold a seat. */
	public boolean isOpen(Instant now) {
		return acceptedAt == null && cancelledAt == null && expiresAt.isAfter(now);
	}

	public String status(Instant now) {
		if (acceptedAt != null) {
			return "ACCEPTED";
		}
		if (cancelledAt != null) {
			return "CANCELLED";
		}
		return expiresAt.isAfter(now) ? "PENDING" : "EXPIRED";
	}
}
