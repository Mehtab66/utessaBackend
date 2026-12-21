package com.crm.crm_backend.crm.application;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.crm.crm_backend.identity.application.SessionService;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Who opened, downloaded, sent or changed patient information. Call it from controllers, after the
 * service call succeeded and outside its transaction (reads run in read-only transactions).
 */
@Component
public class AccessLog {

	private static final Logger log = LoggerFactory.getLogger(AccessLog.class);

	public record Entry(UUID id, String userName, String action, String recordType, String detail, Instant createdAt) {
	}

	private final JdbcTemplate jdbc;

	public AccessLog(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public void write(UserPrincipal who, String action, String recordType, UUID recordId, UUID referralId, UUID patientId, String detail) {
		try {
			jdbc.update("INSERT INTO crm_access_log (id, organization_id, user_id, user_name, action, record_type, record_id, referral_id, "
					+ "patient_id, detail, ip_address) VALUES (?, ?, ?, (SELECT full_name FROM users WHERE id = ?), ?, ?, ?, ?, ?, ?, ?)",
					UUID.randomUUID(), who.organizationId(), who.userId(), who.userId(), action, recordType, recordId, referralId, patientId,
					CrmSupport.truncate(detail, 255), ip());
		} catch (RuntimeException ex) {
			// Care goes on, but a missing line must be visible to whoever runs the server.
			log.error("ACCESS LOG LINE LOST: {} {} {} by {}", action, recordType, recordId, who.userId(), ex);
		}
	}

	/** Somebody from an outside office, who has no account: the name they gave and their office. */
	public void writeOutside(UUID orgId, String who, String action, String recordType, UUID recordId, UUID referralId, UUID patientId, String detail) {
		try {
			jdbc.update("INSERT INTO crm_access_log (id, organization_id, user_id, user_name, action, record_type, record_id, referral_id, "
					+ "patient_id, detail, ip_address) VALUES (?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), orgId,
					CrmSupport.truncate(who, 150), action, recordType, recordId, referralId, patientId, CrmSupport.truncate(detail, 255), ip());
		} catch (RuntimeException ex) {
			log.error("ACCESS LOG LINE LOST: {} {} {} by an outside office", action, recordType, recordId, ex);
		}
	}

	public List<Entry> forReferral(UUID orgId, UUID referralId) {
		return jdbc.query("SELECT id, user_name, action, record_type, detail, created_at FROM crm_access_log "
				+ "WHERE organization_id = ? AND referral_id = ? ORDER BY created_at DESC LIMIT 300",
				(rs, i) -> new Entry(rs.getObject("id", UUID.class), rs.getString("user_name"), rs.getString("action"),
						rs.getString("record_type"), rs.getString("detail"), rs.getTimestamp("created_at").toInstant()),
				orgId, referralId);
	}

	private static String ip() {
		return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes a
				? SessionService.ip(a.getRequest()) : null;
	}
}
