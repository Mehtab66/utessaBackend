package com.crm.crm_backend.mail.application;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.mail.domain.MailMailbox;
import com.crm.crm_backend.mail.domain.MailMessage;
import com.crm.crm_backend.mail.infrastructure.MailMailboxRepository;
import com.crm.crm_backend.mail.infrastructure.MailMessageRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Who may use which mailbox and email. A personal mailbox: only its owner. A team mailbox: only the people on its
 * member list (an owner or admin who is not on the list cannot read it either; they manage the list).
 */
@Component
public class MailAccess {

	public record Person(UUID id, String name, String email) {
	}

	private final NamedParameterJdbcTemplate jdbc;
	private final MailMailboxRepository mailboxes;
	private final MailMessageRepository messages;

	public MailAccess(NamedParameterJdbcTemplate jdbc, MailMailboxRepository mailboxes, MailMessageRepository messages) {
		this.jdbc = jdbc;
		this.mailboxes = mailboxes;
		this.messages = messages;
	}

	public boolean isMember(UUID mailboxId, UUID userId) {
		Integer n = jdbc.queryForObject("select count(*) from mail_mailbox_members where mailbox_id = :box and user_id = :user",
				new MapSqlParameterSource().addValue("box", mailboxId).addValue("user", userId), Integer.class);
		return n != null && n > 0;
	}

	/** The team mailboxes this person is a member of. */
	public List<MailMailbox> teamBoxes(UUID orgId, UUID userId) {
		List<UUID> ids = jdbc.queryForList("""
				select mailbox_id from mail_mailbox_members where organization_id = :org and user_id = :user
				""", new MapSqlParameterSource().addValue("org", orgId).addValue("user", userId), UUID.class);
		return mailboxes.findAllById(ids).stream().filter(MailMailbox::isTeam)
				.sorted((a, b) -> String.valueOf(a.getName()).compareToIgnoreCase(String.valueOf(b.getName()))).toList();
	}

	public boolean canUse(UserPrincipal p, MailMailbox b) {
		if (b == null || !b.getOrganizationId().equals(p.organizationId())) {
			return false;
		}
		return b.isTeam() ? isMember(b.getId(), p.userId()) : p.userId().equals(b.getUserId());
	}

	public MailMailbox box(UserPrincipal p, UUID id) {
		MailMailbox b = id == null ? null : mailboxes.findById(id).orElse(null);
		if (!canUse(p, b)) {
			throw ApiException.notFound("Mailbox not found.");
		}
		return b;
	}

	/** An email the person may open: in their own mailbox, or in a team mailbox they are a member of. */
	public MailMessage message(UserPrincipal p, UUID id) {
		MailMessage m = messages.findByIdAndOrganizationId(id, p.organizationId()).orElse(null);
		if (m == null) {
			throw ApiException.notFound("Email not found.");
		}
		boolean ok = m.getUserId() != null ? m.getUserId().equals(p.userId()) : isMember(m.getMailboxId(), p.userId());
		if (!ok) {
			throw ApiException.notFound("Email not found.");
		}
		return m;
	}

	// ── member lists ─────────────────────────────────────────────────────

	public List<Person> members(UUID mailboxId) {
		return jdbc.query("""
				select u.id, u.full_name, u.email from mail_mailbox_members mm join users u on u.id = mm.user_id
				where mm.mailbox_id = :box order by lower(u.full_name)
				""", new MapSqlParameterSource("box", mailboxId),
				(rs, i) -> new Person(rs.getObject("id", UUID.class), rs.getString("full_name"), rs.getString("email")));
	}

	/** Everyone in the practice (to choose team mailbox members). */
	public List<Person> practicePeople(UUID orgId) {
		return jdbc.query("""
				select u.id, u.full_name, u.email from memberships ms join users u on u.id = ms.user_id
				where ms.organization_id = :org order by lower(u.full_name)
				""", new MapSqlParameterSource("org", orgId),
				(rs, i) -> new Person(rs.getObject("id", UUID.class), rs.getString("full_name"), rs.getString("email")));
	}

	public boolean inPractice(UUID orgId, UUID userId) {
		Integer n = jdbc.queryForObject("select count(*) from memberships where organization_id = :org and user_id = :user",
				new MapSqlParameterSource().addValue("org", orgId).addValue("user", userId), Integer.class);
		return n != null && n > 0;
	}

	/** Replaces a team mailbox's member list. Emails given to someone who leaves the list become unassigned. */
	@Transactional
	public void setMembers(UUID orgId, UUID mailboxId, Collection<UUID> userIds) {
		Set<UUID> keep = Set.copyOf(userIds);
		MapSqlParameterSource args = new MapSqlParameterSource().addValue("box", mailboxId).addValue("org", orgId);
		if (keep.isEmpty()) {
			jdbc.update("delete from mail_mailbox_members where mailbox_id = :box", args);
			jdbc.update("update mail_messages set assigned_user_id = null, assigned_at = null where mailbox_id = :box", args);
			return;
		}
		args.addValue("keep", keep);
		jdbc.update("delete from mail_mailbox_members where mailbox_id = :box and user_id not in (:keep)", args);
		jdbc.update("""
				update mail_messages set assigned_user_id = null, assigned_at = null
				where mailbox_id = :box and assigned_user_id is not null and assigned_user_id not in (:keep)
				""", args);
		for (UUID u : keep) {
			jdbc.update("""
					insert into mail_mailbox_members (mailbox_id, user_id, organization_id) values (:box, :user, :org)
					on conflict do nothing
					""", new MapSqlParameterSource().addValue("box", mailboxId).addValue("user", u).addValue("org", orgId));
		}
	}

	public void addMember(UUID orgId, UUID mailboxId, UUID userId) {
		jdbc.update("""
				insert into mail_mailbox_members (mailbox_id, user_id, organization_id) values (:box, :user, :org)
				on conflict do nothing
				""", new MapSqlParameterSource().addValue("box", mailboxId).addValue("user", userId).addValue("org", orgId));
	}
}
