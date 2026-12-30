package com.crm.crm_backend.mail.infrastructure;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.crm.crm_backend.mail.domain.MailMessage;

public interface MailMessageRepository extends JpaRepository<MailMessage, UUID> {

	Optional<MailMessage> findByIdAndOrganizationIdAndUserId(UUID id, UUID organizationId, UUID userId);

	List<MailMessage> findByMailboxId(UUID mailboxId);

	/** Copied mail of one mailbox, removed when that mailbox is connected to a different account. */
	@Modifying(flushAutomatically = true)
	@Query("delete from MailMessage m where m.mailboxId = :box")
	int deleteByMailboxId(@Param("box") UUID mailboxId);

	/** Which of these provider ids this mailbox already has. */
	@Query("select m.providerMessageId from MailMessage m where m.mailboxId = :box and m.providerMessageId in :ids")
	Set<String> findKnownIds(@Param("box") UUID mailboxId, @Param("ids") Collection<String> ids);

	/**
	 * One person's mail in a folder. {@code q} (lower case, may be empty) searches subject, sender, recipients and
	 * the linked record's name. {@code linked}: null = all, true = linked only, false = not linked only.
	 */
	@Query("""
			select m from MailMessage m
			where m.organizationId = :org and m.userId = :user and m.folder = :folder
			  and (:unread = false or m.read = false)
			  and (:linked is null or (:linked = true and m.linkId is not null) or (:linked = false and m.linkId is null))
			  and (:q = '' or lower(coalesce(m.subject, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.fromEmail, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.fromName, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.toList, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.linkName, '')) like concat('%', :q, '%'))
			order by m.sentAt desc
			""")
	Page<MailMessage> search(@Param("org") UUID org, @Param("user") UUID user, @Param("folder") String folder,
			@Param("unread") boolean unread, @Param("linked") Boolean linked, @Param("q") String q, Pageable page);

	long countByOrganizationIdAndUserIdAndFolderAndReadFalse(UUID organizationId, UUID userId, String folder);

	Optional<MailMessage> findByIdAndOrganizationId(UUID id, UUID organizationId);

	/**
	 * One team mailbox's mail in a folder. {@code status}: '' all, OPEN or DONE. {@code assigned}: null = anyone;
	 * {@code unassigned} = true limits to emails nobody has taken.
	 */
	@Query("""
			select m from MailMessage m
			where m.organizationId = :org and m.mailboxId = :box and m.folder = :folder
			  and (:unread = false or m.read = false)
			  and (:status = '' or (:status = 'OPEN' and m.done = false) or (:status = 'DONE' and m.done = true))
			  and (:assigned is null or m.assignedUserId = :assigned)
			  and (:unassigned = false or m.assignedUserId is null)
			  and (:linked is null or (:linked = true and m.linkId is not null) or (:linked = false and m.linkId is null))
			  and (:q = '' or lower(coalesce(m.subject, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.fromEmail, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.fromName, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.toList, '')) like concat('%', :q, '%')
			       or lower(coalesce(m.linkName, '')) like concat('%', :q, '%'))
			order by m.sentAt desc
			""")
	Page<MailMessage> searchTeam(@Param("org") UUID org, @Param("box") UUID mailboxId, @Param("folder") String folder,
			@Param("unread") boolean unread, @Param("status") String status, @Param("assigned") UUID assigned,
			@Param("unassigned") boolean unassigned, @Param("linked") Boolean linked, @Param("q") String q, Pageable page);

	/** Open inbox emails in these team mailboxes that nobody has read yet. */
	@Query("select count(m) from MailMessage m where m.mailboxId in :boxes and m.folder = 'INBOX' and m.done = false and m.read = false")
	long countTeamUnread(@Param("boxes") Collection<UUID> mailboxIds);

	/** Open team emails given to one person. */
	@Query("select count(m) from MailMessage m where m.organizationId = :org and m.mailboxId in :boxes and m.assignedUserId = :user and m.done = false")
	long countAssigned(@Param("org") UUID org, @Param("boxes") Collection<UUID> mailboxIds, @Param("user") UUID userId);

	/** Not linked yet and not unlinked by hand, so automatic matching may still link them (a record added later). */
	List<MailMessage> findByMailboxIdAndLinkManualFalseAndLinkIdIsNullAndSentAtAfterOrderBySentAtDesc(UUID mailboxId,
			java.time.Instant after, Pageable page);

	/** Mail linked to one record, from every mailbox in the practice (newest first). */
	List<MailMessage> findByOrganizationIdAndLinkTypeAndLinkIdOrderBySentAtDesc(UUID organizationId, String linkType,
			UUID linkId, Pageable page);
}
