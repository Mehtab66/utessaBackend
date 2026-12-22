package com.crm.crm_backend.crm.application;

import java.time.Instant;

import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.crm.application.ReferralService.StatusMoved;
import com.crm.crm_backend.crm.domain.LeadStatus;
import com.crm.crm_backend.crm.domain.Patient;
import com.crm.crm_backend.crm.domain.Referral;
import com.crm.crm_backend.crm.domain.ReferralStatus;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.crm.infrastructure.ReferralRepository;

/**
 * The person behind an incoming referral is a lead until they are seen. This keeps the lead in step with the referral,
 * so staff update only the referral. A patient never becomes a lead again, and a lead never moves back.
 */
@Component
public class ReferralLeads {

	private final PatientRepository patients;
	private final ReferralRepository referrals;
	private final AppointmentRepository appointments;
	private final PatientService service;

	public ReferralLeads(PatientRepository patients, ReferralRepository referrals, AppointmentRepository appointments, PatientService service) {
		this.patients = patients;
		this.referrals = referrals;
		this.appointments = appointments;
		this.service = service;
	}

	@EventListener
	public void statusMoved(StatusMoved e) {
		Referral r = e.referral();
		if (r.isOutbound() || e.before() == r.getStatus()) {
			return;
		}
		Patient p = patients.findByIdAndOrganizationId(r.getPatientId(), r.getOrganizationId()).orElse(null);
		if (p == null || !p.isLead()) {
			return;
		}
		switch (r.getStatus()) {
			case CONTACTING_PATIENT -> service.advanceLead(e.principal(), p, LeadStatus.ATTEMPTING_CONTACT, "The referral moved to: contacting patient");
			case SCHEDULED -> service.advanceLead(e.principal(), p, LeadStatus.APPOINTMENT_SCHEDULED, "The referral visit is booked");
			case SEEN -> service.leadWasSeen(e.principal(), p);
			case DECLINED, CANCELLED -> {
				if (nothingElse(p, r) && !visitToCheck(e)) {
					service.closeLead(e.principal(), p, r.getClosedReason(),
							r.getStatus() == ReferralStatus.DECLINED ? "The referral was declined" : "The referral was cancelled");
				}
			}
			default -> {
			}
		}
	}

	/** Only a lead that came by referral closes with it, and only when no other referral or visit is waiting. */
	private boolean nothingElse(Patient p, Referral closed) {
		return "Referral".equals(p.getSource())
				&& referrals.findByOrganizationIdAndPatientIdOrderByReceivedOnDesc(p.getOrganizationId(), p.getId()).stream()
						.noneMatch(r -> !r.getId().equals(closed.getId()) && r.isOpen())
				&& appointments.findByOrganizationIdAndPatientIdOrderByStartsAtDesc(p.getOrganizationId(), p.getId()).stream()
						.noneMatch(a -> a.isActive() && a.getStartsAt() != null && a.getStartsAt().isAfter(Instant.now()));
	}

	/** The sender cancelled after we booked: staff get a task to check the visit first. */
	private static boolean visitToCheck(StatusMoved e) {
		return e.before() == ReferralStatus.SCHEDULED && "NETWORK".equals(e.source());
	}
}
