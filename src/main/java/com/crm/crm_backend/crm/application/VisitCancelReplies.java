package com.crm.crm_backend.crm.application;

import java.time.Instant;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.billing.application.EntitlementService;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.crm.domain.Appointment;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Priority;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.shared.tenant.TenantContext;

/** CANCEL stops all texts. The patient may have meant their visit, so somebody has to call. */
@Component
public class VisitCancelReplies {

	private final PatientRepository patients;
	private final AppointmentRepository appointments;
	private final TaskService tasks;
	private final EntitlementService entitlements;

	public VisitCancelReplies(PatientRepository patients, AppointmentRepository appointments, TaskService tasks, EntitlementService entitlements) {
		this.patients = patients;
		this.appointments = appointments;
		this.tasks = tasks;
		this.entitlements = entitlements;
	}

	/** One task for each patient with this number who has a visit coming. {@code phone} has 10 digits. */
	@Transactional
	public void callBeforeVisit(UUID org, String phone) {
		if (!entitlements.forOrganization(org).allows(BillingModule.CRM)) {
			return;
		}
		Instant now = Instant.now();
		for (Patient p : patients.findByPhone(org, phone)) {
			// Newest first: the last one that is still to come is the next visit.
			Appointment next = appointments.findByOrganizationIdAndPatientIdOrderByStartsAtDesc(org, p.getId()).stream()
					.filter(a -> a.isActive() && a.getStartsAt().isAfter(now)).reduce((a, b) -> b).orElse(null);
			if (next != null) {
				TenantContext.callAs(org, () -> tasks.createSystemTask(null, p.getId(), null, null,
						p.getFullName() + " replied CANCEL before a visit, please call", "CALL", Priority.HIGH, now,
						next.getAssignedUserId() != null ? next.getAssignedUserId() : p.getOwnerUserId()));
			}
		}
	}
}
