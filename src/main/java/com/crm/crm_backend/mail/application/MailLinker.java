package com.crm.crm_backend.mail.application;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.crm.application.CrmSupport;
import com.crm.crm_backend.crm.domain.Activity;
import com.crm.crm_backend.crm.domain.ActivityType;
import com.crm.crm_backend.crm.infrastructure.ActivityRepository;
import com.crm.crm_backend.mail.domain.MailMessage;

/**
 * Finds the CRM record an email belongs to, by email address, and keeps the patient timeline in step.
 *
 * <p>Order when one address matches several records: patient (lead or patient), referral partner, provider,
 * staff member, vendor, directory contact. A received email is matched on its sender; a sent email on its
 * recipients (To first, then Cc). The mailbox owner's own address is never matched.</p>
 */
@Component
public class MailLinker {

	public static final String PATIENT = "PATIENT";
	public static final String PARTNER = "PARTNER";
	public static final String PROVIDER = "PROVIDER";
	public static final String STAFF = "STAFF";
	public static final String VENDOR = "VENDOR";
	public static final String CONTACT = "CONTACT";
	public static final List<String> TYPES = List.of(PATIENT, PARTNER, PROVIDER, STAFF, VENDOR, CONTACT);

	/** Each source as (type, id, name, email, rank). */
	private static final String SOURCES = """
			select 'PATIENT' as type, id, full_name as name, email, 1 as rank from crm_patients where organization_id = :org
			union all
			select 'PARTNER', id, name, email, 2 from crm_referral_partners where organization_id = :org
			union all
			select case when is_provider then 'PROVIDER' else 'STAFF' end, id,
			       trim(coalesce(first_name, '') || ' ' || coalesce(last_name, '')), email, case when is_provider then 3 else 4 end
			  from staff_members where organization_id = :org
			union all
			select 'VENDOR', id, name, email, 5 from vendors where organization_id = :org
			union all
			select 'CONTACT', id, name, email, 6 from directory_contacts where organization_id = :org
			""";

	public record Match(String type, UUID id, String name, String email) {
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final ActivityRepository activities;

	public MailLinker(NamedParameterJdbcTemplate jdbc, ActivityRepository activities) {
		this.jdbc = jdbc;
		this.activities = activities;
	}

	/** The best record for each address (lower case) that matches one. */
	public Map<String, Match> match(UUID orgId, Collection<String> emails) {
		Set<String> wanted = new LinkedHashSet<>();
		for (String e : emails) {
			if (e != null && !e.isBlank()) {
				wanted.add(e.trim().toLowerCase(Locale.ROOT));
			}
		}
		Map<String, Match> out = new LinkedHashMap<>();
		if (wanted.isEmpty()) {
			return out;
		}
		String sql = "select type, id, name, lower(trim(email)) as email from (" + SOURCES + ") s "
				+ "where email is not null and lower(trim(email)) in (:emails) order by rank, name";
		jdbc.query(sql, new MapSqlParameterSource().addValue("org", orgId).addValue("emails", wanted), rs -> {
			String email = rs.getString("email");
			out.putIfAbsent(email, new Match(rs.getString("type"), rs.getObject("id", UUID.class), rs.getString("name"), email));
		});
		return out;
	}

	/** One record by type and id, or null. */
	public Match find(UUID orgId, String type, UUID id) {
		List<Match> found = jdbc.query("select type, id, name, lower(trim(email)) as email from (" + SOURCES + ") s "
				+ "where type = :type and id = :id",
				new MapSqlParameterSource().addValue("org", orgId).addValue("type", type).addValue("id", id),
				(rs, i) -> new Match(rs.getString("type"), rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("email")));
		return found.isEmpty() ? null : found.get(0);
	}

	/** Records whose name or email contains {@code q}, limited to the given types (what the person may open). */
	public List<Match> search(UUID orgId, String q, Collection<String> types) {
		if (types.isEmpty() || q == null || q.isBlank()) {
			return List.of();
		}
		String like = "%" + q.trim().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
		return jdbc.query("select type, id, name, lower(trim(email)) as email from (" + SOURCES + ") s "
				+ "where type in (:types) and (lower(name) like :q or lower(coalesce(email, '')) like :q) order by rank, name limit 20",
				new MapSqlParameterSource().addValue("org", orgId).addValue("types", types).addValue("q", like),
				(rs, i) -> new Match(rs.getString("type"), rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("email")));
	}

	/** The addresses to try for a message, in order, without the mailbox owner's own address. */
	public static List<String> candidates(MailMessage m, String ownEmail) {
		List<String> out = new ArrayList<>();
		if (MailMessage.SENT.equals(m.getFolder())) {
			out.addAll(MailAddresses.emailsOf(m.getToList()));
			out.addAll(MailAddresses.emailsOf(m.getCcList()));
		} else if (m.getFromEmail() != null) {
			out.add(m.getFromEmail());
		}
		String own = ownEmail == null ? "" : ownEmail.toLowerCase(Locale.ROOT);
		return out.stream().map(e -> e.toLowerCase(Locale.ROOT)).filter(e -> !e.equals(own)).distinct().toList();
	}

	/** Links the message to the first candidate that matches (automatic). Returns true when a link was set. */
	public boolean autoLink(MailMessage m, String ownEmail, Map<String, Match> matches, String actorName) {
		if (m.isLinkManual() || m.getLinkId() != null) {
			return false;
		}
		for (String e : candidates(m, ownEmail)) {
			Match hit = matches.get(e);
			if (hit != null) {
				setLink(m, hit, false, actorName);
				return true;
			}
		}
		return false;
	}

	/** Sets (or clears, with null) the link and keeps the patient timeline entry in step. Not saved here. */
	public void setLink(MailMessage m, Match hit, boolean manual, String actorName) {
		if (m.getActivityId() != null) {
			// The old timeline entry no longer applies.
			activities.findById(m.getActivityId()).ifPresent(activities::delete);
			m.setActivityId(null);
		}
		m.setLinkManual(manual);
		if (hit == null) {
			m.setLinkType(null);
			m.setLinkId(null);
			m.setLinkName(null);
			m.setLinkEmail(null);
			return;
		}
		m.setLinkType(hit.type());
		m.setLinkId(hit.id());
		m.setLinkName(CrmSupport.truncate(hit.name(), 255));
		m.setLinkEmail(hit.email());
		if (PATIENT.equals(hit.type())) {
			Activity a = new Activity();
			a.setOrganizationId(m.getOrganizationId());
			a.setActivityType(ActivityType.EMAIL);
			a.setPatientId(hit.id());
			boolean sent = MailMessage.SENT.equals(m.getFolder());
			String subject = m.getSubject() == null || m.getSubject().isBlank() ? "(no subject)" : m.getSubject();
			a.setSubject(CrmSupport.truncate((sent ? "Email sent: " : "Email received: ") + subject, 255));
			StringBuilder body = new StringBuilder();
			if (sent) {
				body.append("To: ").append(String.join(", ", MailAddresses.lines(m.getToList())));
			} else {
				body.append("From: ").append(MailAddresses.display(m.getFromName(), m.getFromEmail()));
			}
			if (m.getSnippet() != null && !m.getSnippet().isBlank()) {
				body.append("\n\n").append(m.getSnippet());
			}
			a.setBody(body.toString());
			a.setActorUserId(m.getUserId());
			a.setActorName(CrmSupport.truncate(actorName, 255));
			a.setOccurredAt(m.getSentAt());
			m.setActivityId(activities.save(a).getId());
		}
	}
}
