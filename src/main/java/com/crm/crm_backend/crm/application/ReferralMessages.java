package com.crm.crm_backend.crm.application;

import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.crm.api.dto.ReferralDtos.MessageInfo;
import com.crm.crm_backend.shared.exception.ApiException;

/** Messages between the practice and an outside office about one referral. Both sides read the same list. */
@Component
public class ReferralMessages {

	private static final int MAX = 4000;

	private final JdbcTemplate jdbc;

	public ReferralMessages(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public List<MessageInfo> list(UUID orgId, UUID referralId) {
		return jdbc.query("SELECT id, from_office, author_name, body, read_at, created_at FROM crm_referral_messages "
				+ "WHERE organization_id = ? AND referral_id = ? ORDER BY created_at", (rs, i) -> {
					Timestamp read = rs.getTimestamp("read_at");
					return new MessageInfo(rs.getObject("id", UUID.class), rs.getBoolean("from_office"), rs.getString("author_name"), rs.getString("body"),
							read == null ? null : read.toInstant(), rs.getTimestamp("created_at").toInstant());
				}, orgId, referralId);
	}

	public void add(UUID orgId, UUID referralId, boolean fromOffice, String author, String text) {
		String body = CrmSupport.clean(text);
		if (body == null) {
			throw ApiException.badRequest("Write a message.");
		}
		if (body.length() > MAX) {
			throw ApiException.badRequest("Messages can be up to " + MAX + " characters.");
		}
		jdbc.update("INSERT INTO crm_referral_messages (id, organization_id, referral_id, from_office, author_name, body) VALUES (?, ?, ?, ?, ?, ?)",
				UUID.randomUUID(), orgId, referralId, fromOffice, CrmSupport.truncate(author, 255), body);
	}

	/** Copies the conversation so far to the other practice, seen from its side. */
	public void give(UUID fromOrg, UUID fromReferral, UUID toOrg, UUID toReferral) {
		jdbc.update("INSERT INTO crm_referral_messages (id, organization_id, referral_id, from_office, author_name, body, read_at, created_at) "
				+ "SELECT gen_random_uuid(), ?, ?, NOT from_office, author_name, body, read_at, created_at FROM crm_referral_messages "
				+ "WHERE organization_id = ? AND referral_id = ?", toOrg, toReferral, fromOrg, fromReferral);
	}

	/** Marks what the other side wrote as read. */
	public void read(UUID orgId, UUID referralId, boolean byOffice) {
		jdbc.update("UPDATE crm_referral_messages SET read_at = NOW() WHERE organization_id = ? AND referral_id = ? AND from_office = ? AND read_at IS NULL",
				orgId, referralId, !byOffice);
	}
}
