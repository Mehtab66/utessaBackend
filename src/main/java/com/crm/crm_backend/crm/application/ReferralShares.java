package com.crm.crm_backend.crm.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** The small record that connects one practice's outgoing referral with the other practice's incoming one. */
@Component
public class ReferralShares {

	public record Share(UUID id, UUID senderOrg, UUID senderReferral, UUID receiverOrg, UUID receiverReferral, Instant createdAt, Instant openedAt,
			String openedBy, boolean checkPatient) {

		boolean sentBy(UUID orgId) {
			return senderOrg.equals(orgId);
		}

		UUID otherOrg(UUID orgId) {
			return sentBy(orgId) ? receiverOrg : senderOrg;
		}

		UUID otherReferral(UUID orgId) {
			return sentBy(orgId) ? receiverReferral : senderReferral;
		}
	}

	private final JdbcTemplate jdbc;

	public ReferralShares(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	/** The shared record of this practice's referral, or null. */
	public Share of(UUID orgId, UUID referralId) {
		return jdbc.query("SELECT * FROM crm_referral_shares WHERE (sender_org_id = ? AND sender_referral_id = ?) "
				+ "OR (receiver_org_id = ? AND receiver_referral_id = ?)", (rs, i) -> {
					Timestamp opened = rs.getTimestamp("opened_at");
					return new Share(rs.getObject("id", UUID.class), rs.getObject("sender_org_id", UUID.class), rs.getObject("sender_referral_id", UUID.class),
							rs.getObject("receiver_org_id", UUID.class), rs.getObject("receiver_referral_id", UUID.class),
							rs.getTimestamp("created_at").toInstant(), opened == null ? null : opened.toInstant(), rs.getString("opened_by_name"),
							rs.getBoolean("check_patient"));
				}, orgId, referralId, orgId, referralId).stream().findFirst().orElse(null);
	}

	/**
	 * Call before locking a referral row. A change on one side also changes the other side, so without one common lock
	 * two people working at the same time, one in each practice, could wait for each other forever.
	 */
	public void lock(UUID referralId) {
		for (UUID id : jdbc.queryForList("SELECT id FROM crm_referral_shares WHERE sender_referral_id = ? OR receiver_referral_id = ?", UUID.class,
				referralId, referralId)) {
			jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> {
			}, "referral-share:" + id);
		}
	}

	public UUID create(UUID senderOrg, UUID senderReferral, UUID receiverOrg, UUID receiverReferral, boolean checkPatient) {
		UUID id = UUID.randomUUID();
		jdbc.update("INSERT INTO crm_referral_shares (id, sender_org_id, sender_referral_id, receiver_org_id, receiver_referral_id, check_patient) "
				+ "VALUES (?, ?, ?, ?, ?, ?)", id, senderOrg, senderReferral, receiverOrg, receiverReferral, checkPatient);
		return id;
	}

	/** True the first time somebody at the receiving practice opens the referral. */
	public boolean opened(UUID receiverOrg, UUID referralId, String who) {
		return jdbc.update("UPDATE crm_referral_shares SET opened_at = NOW(), opened_by_name = ? WHERE receiver_org_id = ? AND receiver_referral_id = ? "
				+ "AND opened_at IS NULL", who, receiverOrg, referralId) > 0;
	}

	public void patientChecked(UUID shareId) {
		jdbc.update("UPDATE crm_referral_shares SET check_patient = FALSE WHERE id = ?", shareId);
	}

	/** A patient whose referral is in two practices must stay, or the other practice would wait for an answer forever. */
	public boolean hasPatient(UUID orgId, UUID patientId) {
		Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM crm_referral_shares s JOIN crm_referrals r ON r.id IN (s.sender_referral_id, s.receiver_referral_id) "
				+ "WHERE r.organization_id = ? AND r.patient_id = ?", Integer.class, orgId, patientId);
		return n != null && n > 0;
	}
}
