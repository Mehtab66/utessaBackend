package com.crm.crm_backend.team.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.crm.crm_backend.shared.validation.PersonName;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class TeamDtos {

	private TeamDtos() {
	}

	/** A person with access to the practice. linkedType is STAFF, PROVIDER or null. lastActiveAt is null until they use the app. */
	/** Practice sign-in rules shown on the Team page. */
	public record SecuritySettings(boolean requireTwoStep, java.time.Instant requiredSince, String requiredBy, int membersWithTwoStep,
			int members, boolean youHaveTwoStep) {
	}

	public record SecurityUpdate(Boolean requireTwoStep) {
	}

	public record MemberResponse(UUID userId, String fullName, String email, String phone, String role, boolean you,
			Instant joinedAt, UUID staffMemberId, String staffName, String linkedType, Instant lastActiveAt, boolean twoStepOn) {
	}

	/** sentAt = when the latest link went out (first send or last resend). */
	public record InviteResponse(UUID id, String email, String fullName, String role, UUID staffMemberId,
			String staffName, String invitedByName, Instant createdAt, Instant sentAt, Instant expiresAt, String status) {
	}

	/** used = members besides the owner, reserved = open invites, max = seats allowed besides the owner. */
	public record Seats(int used, int reserved, int max, boolean trial) {
	}

	public record TeamOverview(List<MemberResponse> members, List<InviteResponse> invites, Seats seats) {
	}

	/** Staff and provider records an admin can link to a login. */
	public record LinkableRecord(UUID id, String name, String jobTitle, boolean provider, String email, UUID userId) {
	}

	public record InviteRequest(
			@NotBlank(message = "Enter an email address.")
			@Email(message = "Enter a valid email address.")
			String email,
			@Size(max = 200, message = "Name is too long.")
			String fullName,
			@NotBlank(message = "Choose a role.")
			String role,
			UUID staffMemberId) {
	}

	/** Replaces the member's role and record link. A null staffMemberId removes the link. */
	public record MemberUpdateRequest(
			@NotBlank(message = "Choose a role.")
			String role,
			UUID staffMemberId) {
	}

	public record AuditResponse(UUID id, String actorName, UUID subjectUserId, String subjectEmail, String action,
			String detail, Instant createdAt) {
	}

	public record InvitePreview(String practiceName, String email, String fullName, String role, String roleName, String invitedByName,
			Instant expiresAt, boolean existingAccount) {
	}

	public record AcceptRequest(
			@NotBlank(message = "Add your full name.")
			@Size(max = 200, message = "Name is too long.")
			String fullName,
			@PersonName(required = false, field = "First name")
			String firstName,
			@PersonName(required = false, field = "Last name")
			String lastName,
			@NotBlank(message = "Use a password of at least 8 characters.")
			@Size(min = 8, max = 64, message = "Use a password of at least 8 characters.")
			String password) {
	}
}
