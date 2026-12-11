package com.crm.crm_backend.calendar.application;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import com.crm.crm_backend.team.application.MemberRemovedEvent;

/**
 * When someone is removed from the practice, their Google connection goes too: tokens are deleted and
 * the grant is ended at Google. Runs after the removal is committed; settings service opens its own transaction.
 */
@Component
public class CalendarMemberListener {

	private final CalendarSettingsService settings;

	public CalendarMemberListener(CalendarSettingsService settings) {
		this.settings = settings;
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	public void onMemberRemoved(MemberRemovedEvent e) {
		settings.removeForMember(e.organizationId(), e.userId(), e.removedBy());
	}
}
