package com.crm.crm_backend.projects.application;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Component;

import com.crm.crm_backend.projects.domain.PmAudit;
import com.crm.crm_backend.projects.domain.PmProject;
import com.crm.crm_backend.projects.domain.PmTask;
import com.crm.crm_backend.projects.infrastructure.PmAuditRepository;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Writes the Projects audit trail. Rows are only added; the database refuses changes and deletes. */
@Component
public class PmAuditLog {

	private final PmAuditRepository repo;
	private final PmSupport support;

	public PmAuditLog(PmAuditRepository repo, PmSupport support) {
		this.repo = repo;
		this.support = support;
	}

	public void record(UserPrincipal p, String action, PmProject pr, PmTask t, String details) {
		record(p.organizationId(), p.userId(), action, pr, t, details);
	}

	/** For work done without a signed-in request, such as an accepted invite. */
	public void record(UUID org, UUID userId, String action, PmProject pr, PmTask t, String details) {
		PmAudit a = new PmAudit();
		a.setId(UUID.randomUUID());
		a.setOrganizationId(org);
		a.setUserId(userId);
		a.setUserName(PmSupport.clean(userId == null ? null : support.name(userId), 200));
		a.setAction(action);
		if (pr != null) {
			a.setProjectId(pr.getId());
			a.setProjectName(PmSupport.clean(pr.getName(), 200));
		}
		if (t != null) {
			a.setTaskId(t.getId());
			a.setTaskTitle(PmSupport.clean(t.getTitle(), 300));
			a.setPatientLinked(t.isPatientLinked());
			if (a.getProjectId() == null) {
				a.setProjectId(t.getProjectId());
			}
		}
		a.setDetails(PmSupport.clean(details, 1000));
		a.setCreatedAt(Instant.now());
		repo.save(a);
	}
}
