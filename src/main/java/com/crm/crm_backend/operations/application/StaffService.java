package com.crm.crm_backend.operations.application;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.EnumSet;

import com.crm.crm_backend.crm.domain.AppointmentStatus;
import com.crm.crm_backend.crm.infrastructure.AppointmentRepository;
import com.crm.crm_backend.operations.api.dto.StaffDtos.CredentialChangeResponse;
import com.crm.crm_backend.operations.api.dto.StaffDtos.InactiveImpact;
import com.crm.crm_backend.operations.api.dto.StaffDtos.StaffRequest;
import com.crm.crm_backend.operations.api.dto.StaffDtos.StaffResponse;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.PayerEnrollmentRepository;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;
import com.crm.crm_backend.shared.validation.ContactChecks;
import com.crm.crm_backend.shared.validation.PersonNames;

@Service
public class StaffService {

	private static final EnumSet<AppointmentStatus> BOOKED = EnumSet.of(
			AppointmentStatus.SCHEDULED, AppointmentStatus.CONFIRMED, AppointmentStatus.CHECKED_IN);

	private final StaffMemberRepository repository;
	private final CredentialHistory history;
	private final OpsSupport ops;
	private final AppointmentRepository appointments;
	private final PayerEnrollmentRepository enrollments;

	public StaffService(StaffMemberRepository repository, CredentialHistory history, OpsSupport ops,
			AppointmentRepository appointments, PayerEnrollmentRepository enrollments) {
		this.repository = repository;
		this.history = history;
		this.ops = ops;
		this.appointments = appointments;
		this.enrollments = enrollments;
	}

	@Transactional(readOnly = true)
	public StaffResponse get(UserPrincipal principal, UUID id, boolean provider) {
		RoleGuard.requireAny(principal, provider ? "creds" : "staff", "docvault");
		return toResponse(require(id, provider));
	}

	@Transactional(readOnly = true)
	public List<StaffResponse> list(UserPrincipal principal, boolean providersOnly) {
		// The document vault files papers by person, so vault users may read the names too.
		RoleGuard.requireAny(principal, providersOnly ? "creds" : "staff", "docvault");
		UUID orgId = TenantContext.requireOrganizationId();
		List<StaffMember> rows = repository.findByOrganizationIdAndProviderOrderByLastNameAscFirstNameAsc(
				orgId, providersOnly);
		return rows.stream().map(this::toResponse).toList();
	}

	@Transactional
	public StaffResponse create(UserPrincipal principal, StaffRequest request, boolean forceProvider) {
		RoleGuard.requireOrgAccess(principal, forceProvider ? "creds" : "staff");
		StaffMember member = new StaffMember();
		apply(member, request, forceProvider);
		return toResponse(repository.save(member));
	}

	@Transactional
	public StaffResponse update(UserPrincipal principal, UUID id, StaffRequest request, boolean forceProvider) {
		StaffMember member = require(id, forceProvider);
		RoleGuard.requireOrgAccess(principal, forceProvider ? "creds" : "staff");
		var before = CredentialHistory.snapshot(member);
		String deaBefore = member.getDeaNumber();
		apply(member, request, forceProvider);
		history.save(member, before, deaBefore, ops.actorName(principal));
		return toResponse(repository.save(member));
	}

	/** The signed-in provider's own record. */
	@Transactional(readOnly = true)
	public StaffResponse own(UserPrincipal principal) {
		RoleGuard.requireOrgAccess(principal, "dash");
		return repository.findByOrganizationIdAndUserId(principal.organizationId(), principal.userId())
				.filter(StaffMember::isProvider)
				.map(this::toResponse)
				.orElseThrow(() -> ApiException.notFound("No provider record is linked to your login."));
	}

	/** Booked visits and insurance enrollments that an Inactive change would affect. */
	@Transactional(readOnly = true)
	public InactiveImpact inactiveImpact(UserPrincipal principal, UUID id) {
		RoleGuard.requireOrgAccess(principal, "creds");
		StaffMember member = require(id, true);
		UUID orgId = TenantContext.requireOrganizationId();
		Instant now = Instant.now();
		long visits = appointments.findByOrganizationIdOrderByStartsAtAsc(orgId).stream()
				.filter(a -> member.getId().equals(a.getProviderId()))
				.filter(a -> BOOKED.contains(a.getStatus()))
				.filter(a -> a.getStartsAt() != null && !a.getStartsAt().isBefore(now))
				.count();
		long enrollmentCount = enrollments.findByOrganizationIdAndStaffId(orgId, member.getId()).size();
		return new InactiveImpact(visits, enrollmentCount);
	}

	/** Who changed this person's credentials, newest first. */
	@Transactional(readOnly = true)
	public List<CredentialChangeResponse> credentialHistory(UserPrincipal principal, UUID id, boolean provider) {
		RoleGuard.requireOrgAccess(principal, provider ? "creds" : "staff");
		return history.of(TenantContext.requireOrganizationId(), require(id, provider).getId());
	}

	@Transactional
	public void delete(UserPrincipal principal, UUID id, boolean forceProvider) {
		StaffMember member = require(id, forceProvider);
		RoleGuard.requireOrgAccess(principal, forceProvider ? "creds" : "staff");
		repository.delete(member);
	}

	private StaffMember require(UUID id, boolean provider) {
		StaffMember member = repository.findByIdAndOrganizationId(id, TenantContext.requireOrganizationId())
				.orElseThrow(() -> ApiException.notFound(provider ? "Provider not found." : "Staff member not found."));
		if (member.isProvider() != provider) {
			throw ApiException.notFound(provider ? "Provider not found." : "Staff member not found.");
		}
		return member;
	}

	private void apply(StaffMember m, StaffRequest r, boolean forceProvider) {
		m.setFirstName(PersonNames.require(r.firstName(), true, "First name"));
		m.setMiddleName(blankToNull(r.middleName()));
		m.setLastName(PersonNames.require(r.lastName(), true, "Last name"));
		List<String> problems = new ArrayList<>();
		addProblem(problems, ContactChecks.zipError(r.zip(), false, "ZIP"));
		addProblem(problems, ContactChecks.phoneError(r.homePhone(), false, "Home phone", false));
		addProblem(problems, ContactChecks.phoneError(r.mobilePhone(), false, "Mobile phone", false));
		addProblem(problems, ContactChecks.phoneError(r.workPhone(), false, "Work phone", true));
		addProblem(problems, ContactChecks.phoneError(r.emergencyPhone(), false, "Emergency phone", false));
		addProblem(problems, ContactChecks.emailError(r.personalEmail(), false, "Personal email"));
		addProblem(problems, ContactChecks.emailError(r.email(), false, "Work email"));
		addProblem(problems, ContactChecks.dateOfBirthError(r.dateOfBirth(), "Date of birth"));
		addProblem(problems, ContactChecks.joiningDateError(r.startDate(), false, forceProvider ? "Start date" : "Joining date"));
		addProblem(problems, ContactChecks.expiryDateError(r.licenseExpiresOn(), "License expiry"));
		addProblem(problems, ContactChecks.expiryDateError(r.deaExpiresOn(), "DEA expiry"));
		addProblem(problems, ContactChecks.expiryDateError(r.boardExpiresOn(), "Board certification expiry"));
		addProblem(problems, ContactChecks.fteError(r.fte(), "FTE"));
		addProblem(problems, ContactChecks.hoursError(r.hoursPerWeek(), "Scheduled hours / week"));
		addProblem(problems, ContactChecks.payError(r.payRate(), "Base pay / rate"));
		addProblem(problems, ContactChecks.npiError(r.npi(), forceProvider, "NPI"));
		addProblem(problems, ContactChecks.deaError(r.deaNumber(), false, "DEA number"));
		if (r.termDate() != null && r.startDate() != null && !r.termDate().isAfter(r.startDate())) {
			problems.add("Termination date must be after the start date.");
		}
		if (r.lastDayWorked() != null && r.termDate() != null && r.lastDayWorked().isAfter(r.termDate())) {
			problems.add("Last day worked cannot be after the termination date.");
		}
		if (forceProvider && r.licenseExpiresOn() != null && r.licenseExpiresOn().isBefore(java.time.LocalDate.now())) {
			problems.add("Primary license has expired.");
		}
		if (forceProvider && r.deaExpiresOn() != null && r.deaExpiresOn().isBefore(java.time.LocalDate.now())) {
			problems.add("DEA registration has expired.");
		}
		if (r.credentials() != null) {
			java.util.Map<String, java.time.LocalDate> previous = new java.util.HashMap<>();
			if (m.getCredentialsJson() != null) {
				for (java.util.Map<String, Object> old : m.getCredentialsJson()) {
					if (old.get("id") != null) {
						previous.put(String.valueOf(old.get("id")), parseDay(old.get("expiresOn")));
					}
				}
			}
			for (java.util.Map<String, Object> c : r.credentials()) {
				java.time.LocalDate issued = parseDay(c.get("issuedOn"));
				java.time.LocalDate expires = parseDay(c.get("expiresOn"));
				if (issued != null && expires != null && !expires.isAfter(issued)) {
					problems.add("Expiry must be after the issue date.");
					break;
				}
				java.time.LocalDate was = c.get("id") == null ? null : previous.get(String.valueOf(c.get("id")));
				if (was != null && expires != null && expires.isBefore(was)) {
					problems.add("The new expiry date is earlier than the current expiry date.");
					break;
				}
			}
		}
		String npi = blankToNull(r.npi());
		if (npi != null && ContactChecks.npiError(npi, false, "NPI").isEmpty()) {
			repository.findByOrganizationIdAndNpi(TenantContext.requireOrganizationId(), npi).ifPresent((other) -> {
				if (m.getId() == null || !other.getId().equals(m.getId())) {
					problems.add("This NPI is already registered.");
				}
			});
		}
		String workEmail = blankToNull(r.email());
		if (workEmail != null) {
			repository.findByOrganizationIdAndEmailIgnoreCase(TenantContext.requireOrganizationId(), workEmail).ifPresent((other) -> {
				if (m.getId() == null || !other.getId().equals(m.getId())) {
					problems.add("This work email is already used by " + other.getFirstName() + " " + other.getLastName() + ".");
				}
			});
		}
		if (r.notes() != null && r.notes().length() > 4000) {
			problems.add("Notes can be up to 4000 characters.");
		}
		if (!problems.isEmpty()) {
			throw ApiException.badRequest(String.join(" ", problems));
		}
		m.setPreferredName(blankToNull(r.preferredName()));
		m.setDateOfBirth(r.dateOfBirth());
		m.setLanguages(blankToNull(r.languages()));
		m.setStreet(blankToNull(r.street()));
		m.setApt(blankToNull(r.apt()));
		m.setCity(blankToNull(r.city()));
		m.setState(blankToNull(r.state()));
		m.setZip(blankToNull(r.zip()));
		m.setHomePhone(blankToNull(r.homePhone()));
		m.setMobilePhone(blankToNull(r.mobilePhone()));
		m.setWorkPhone(blankToNull(r.workPhone()));
		m.setPhone(blankToNull(r.mobilePhone() != null ? r.mobilePhone() : r.workPhone()));
		m.setPersonalEmail(blankToNull(r.personalEmail()));
		m.setEmail(blankToNull(r.email()));
		m.setEmergencyName(blankToNull(r.emergencyName()));
		m.setEmergencyRelationship(blankToNull(r.emergencyRelationship()));
		m.setEmergencyPhone(blankToNull(r.emergencyPhone()));
		m.setJobTitle(r.jobTitle().trim());
		m.setDepartment(blankToNull(r.department()));
		m.setDesignation(blankToNull(r.designation()));
		m.setManagerName(blankToNull(r.managerName()));
		m.setCategory(r.category().trim());
		m.setProvider(forceProvider);
		m.setStatus(r.status() == null ? EmploymentStatus.ONBOARDING : r.status());
		m.setEmploymentType(blankToNull(r.employmentType()));
		m.setFte(blankToNull(r.fte()));
		m.setHoursPerWeek(blankToNull(r.hoursPerWeek()));
		m.setShift(blankToNull(r.shift()));
		m.setWorkArrangement(blankToNull(r.workArrangement()));
		m.setPayType(blankToNull(r.payType()));
		m.setPayRate(blankToNull(r.payRate()));
		m.setPayFrequency(blankToNull(r.payFrequency()));
		m.setEvalPlan(blankToNull(r.evalPlan()));
		m.setAccessRole(blankToNull(r.accessRole()));
		m.setCreateLogin(Boolean.TRUE.equals(r.createLogin()));
		m.setSpecialty(blankToNull(r.specialty()));
		m.setSubspecialty(blankToNull(r.subspecialty()));
		m.setBoardStatus(blankToNull(r.boardStatus()));
		m.setBoardName(blankToNull(r.boardName()));
		m.setBoardExpiresOn(r.boardExpiresOn());
		m.setPopulationFocus(blankToNull(r.populationFocus()));
		m.setSupervisorName(blankToNull(r.supervisorName()));
		m.setNpi(blankToNull(r.npi()));
		m.setDeaNumber(blankToNull(r.deaNumber()));
		m.setDeaExpiresOn(r.deaExpiresOn());
		m.setTaxonomyCode(blankToNull(r.taxonomyCode()));
		m.setCaqhId(blankToNull(r.caqhId()));
		m.setLicenseType(blankToNull(r.licenseType()));
		m.setLicenseNumber(blankToNull(r.licenseNumber()));
		m.setLicenseState(blankToNull(r.licenseState()));
		m.setLicenseExpiresOn(r.licenseExpiresOn());
		m.setLocation(blankToNull(r.location()));
		m.setStartDate(r.startDate());
		m.setTermDate(r.termDate());
		m.setLastDayWorked(r.lastDayWorked());
		m.setSeparationType(blankToNull(r.separationType()));
		m.setRehireEligibility(blankToNull(r.rehireEligibility()));
		m.setSeparationNotes(blankToNull(r.separationNotes()));
		m.setNotes(blankToNull(r.notes()));
		m.setCredentialsJson(r.credentials() == null ? new ArrayList<>() : new ArrayList<>(r.credentials()));
		if (m.isProvider() && (m.getCategory() == null || m.getCategory().isBlank())) {
			m.setCategory("Provider");
		}
	}

	private StaffResponse toResponse(StaffMember m) {
		return new StaffResponse(
				m.getId(), m.getFirstName(), m.getMiddleName(), m.getLastName(), m.getPreferredName(),
				m.getDateOfBirth(), m.getLanguages(), m.getStreet(), m.getApt(), m.getCity(), m.getState(), m.getZip(),
				m.getHomePhone(), m.getMobilePhone(), m.getWorkPhone(), m.getPersonalEmail(), m.getEmail(),
				m.getEmergencyName(), m.getEmergencyRelationship(), m.getEmergencyPhone(),
				m.getJobTitle(), m.getDepartment(), m.getDesignation(), m.getManagerName(), m.getCategory(),
				m.isProvider(), m.getStatus(), m.getEmploymentType(), m.getFte(), m.getHoursPerWeek(), m.getShift(),
				m.getWorkArrangement(), m.getPayType(), m.getPayRate(), m.getPayFrequency(), m.getEvalPlan(),
				m.getAccessRole(), m.isCreateLogin(), m.getSpecialty(), m.getSubspecialty(), m.getBoardStatus(),
				m.getBoardName(), m.getBoardExpiresOn(), m.getPopulationFocus(), m.getSupervisorName(),
				m.getNpi(), m.getDeaNumber(), m.getDeaExpiresOn(), m.getTaxonomyCode(), m.getCaqhId(),
				m.getLicenseType(), m.getLicenseNumber(), m.getLicenseState(), m.getLicenseExpiresOn(), m.getLocation(), m.getStartDate(),
				m.getTermDate(), m.getLastDayWorked(), m.getSeparationType(), m.getRehireEligibility(),
				m.getSeparationNotes(), m.getNotes(),
				m.getCredentialsJson() == null ? List.of() : m.getCredentialsJson(),
				m.getCreatedAt(), m.getUpdatedAt(), RequiredDocuments.of(m)
		);
	}

	private static void addProblem(List<String> problems, String message) {
		if (message != null && !message.isEmpty()) {
			problems.add(message);
		}
	}

	private String blankToNull(String value) {
		if (value == null || value.isBlank()) {
			return null;
		}
		return value.trim();
	}

	private static java.time.LocalDate parseDay(Object v) {
		if (v == null || v.toString().isBlank()) {
			return null;
		}
		try {
			return java.time.LocalDate.parse(v.toString().trim().substring(0, Math.min(10, v.toString().trim().length())));
		} catch (RuntimeException ex) {
			return null;
		}
	}
}
