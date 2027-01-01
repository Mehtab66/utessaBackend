package com.crm.crm_backend.operations.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.operations.api.dto.OpsDtos.FileResponse;
import com.crm.crm_backend.operations.application.DocumentService.Download;
import com.crm.crm_backend.operations.domain.Facility;
import com.crm.crm_backend.operations.domain.Payer;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.operations.infrastructure.AssetRepository;
import com.crm.crm_backend.operations.infrastructure.FacilityRepository;
import com.crm.crm_backend.operations.infrastructure.PayerEnrollmentRepository;
import com.crm.crm_backend.operations.infrastructure.PayerRepository;
import com.crm.crm_backend.operations.infrastructure.PrivilegeRepository;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * "My profile": any signed-in person can read the staff or provider record linked to their own login,
 * and upload documents to it. They never see anyone else's record, and they cannot edit the record,
 * statuses or approvals (that stays with roles that have the staff / creds permission).
 */
@Service
public class MyProfileService {

	private final StaffMemberRepository staff;
	private final PayerEnrollmentRepository enrollments;
	private final PayerRepository payers;
	private final PrivilegeRepository privileges;
	private final FacilityRepository facilities;
	private final DocumentService documents;
	private final AssetRepository assets;
	private final org.springframework.jdbc.core.JdbcTemplate jdbc;
	private final OfficialChecks checks;

	public MyProfileService(StaffMemberRepository staff, PayerEnrollmentRepository enrollments, PayerRepository payers,
			PrivilegeRepository privileges, FacilityRepository facilities, DocumentService documents, AssetRepository assets,
			org.springframework.jdbc.core.JdbcTemplate jdbc, OfficialChecks checks) {
		this.checks = checks;
		this.assets = assets;
		this.jdbc = jdbc;
		this.staff = staff;
		this.enrollments = enrollments;
		this.payers = payers;
		this.privileges = privileges;
		this.facilities = facilities;
		this.documents = documents;
	}

	/** The person's own record. Pay, separation and internal HR notes are left out on purpose. */
	public record OwnRecord(UUID id, String firstName, String lastName, String preferredName, boolean provider,
			String jobTitle, String department, String designation, String category, String status, String email,
			String mobilePhone, String workPhone, String location, LocalDate startDate, String specialty,
			String subspecialty, String boardStatus, String boardName, LocalDate boardExpiresOn, String npi,
			String deaNumber, LocalDate deaExpiresOn, String taxonomyCode, String caqhId, LocalDate caqhAttestedOn, LocalDate caqhDueOn, int caqhCycleDays, String licenseType,
			String licenseNumber, LocalDate licenseExpiresOn, List<Map<String, Object>> credentials, Instant updatedAt,
			/** Document types this person should have on file. */
			List<String> requiredDocuments,
			// Personal details the person can change themself
			String homePhone, String personalEmail, String street, String apt, String city, String state, String zip,
			String emergencyName, String emergencyRelationship, String emergencyPhone, String languages,
			// Job details (read-only here)
			String managerName, String supervisorName, String employmentType, String fte, String hoursPerWeek, String shift,
			String workArrangement) {
	}

	/** What a person may change on their own record. Everything else stays with HR. */
	public record PersonalUpdate(String preferredName, String mobilePhone, String homePhone, String personalEmail, String street,
			String apt, String city, String state, String zip, String emergencyName, String emergencyRelationship,
			String emergencyPhone, String languages) {
	}

	/** Equipment the practice has assigned to the person. IT logins and prices are left out. */
	public record OwnAsset(UUID id, String tag, String assetType, String name, String manufacturer, String serial, String location,
			String room, String status, LocalDate warrantyEnds) {
	}

	public record OwnEnrollment(UUID id, String payerName, String status, String products, String state, LocalDate effectiveOn,
			LocalDate recredDue) {
	}

	public record OwnPrivilege(UUID id, String facilityName, String category, String privileges, String status,
			LocalDate approvedOn, LocalDate reappointDue) {
	}

	public record MyProfile(boolean linked, OwnRecord record, List<OwnEnrollment> enrollments,
			List<OwnPrivilege> privileges, List<FileResponse> files, List<OwnAsset> equipment) {
	}

	@Transactional(readOnly = true)
	public MyProfile profile(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, "dash");
		StaffMember s = staff.findByOrganizationIdAndUserId(p.organizationId(), p.userId()).orElse(null);
		if (s == null) {
			return new MyProfile(false, null, List.of(), List.of(), List.of(), List.of());
		}
		UUID org = p.organizationId();
		List<OwnEnrollment> en = List.of();
		List<OwnPrivilege> pr = List.of();
		if (s.isProvider()) {
			Map<UUID, String> payerName = payers.findByOrganizationIdOrderBySortOrderAscNameAsc(org).stream()
					.collect(Collectors.toMap(Payer::getId, Payer::getName));
			en = enrollments.findByOrganizationIdAndStaffId(org, s.getId()).stream()
					.map(e -> new OwnEnrollment(e.getId(), payerName.get(e.getPayerId()), e.getStatus(), e.getProducts(), e.getState(),
							e.getEffectiveOn(), e.getRecredDue()))
					.sorted(Comparator.comparing(e -> e.payerName() == null ? "" : e.payerName()))
					.toList();
			Map<UUID, Facility> fac = facilities.findByOrganizationIdOrderByNameAsc(org).stream()
					.collect(Collectors.toMap(Facility::getId, Function.identity()));
			pr = privileges.findByOrganizationId(org).stream()
					.filter(x -> s.getId().equals(x.getStaffId()))
					.map(x -> new OwnPrivilege(x.getId(),
							fac.containsKey(x.getFacilityId()) ? fac.get(x.getFacilityId()).getName() : null,
							x.getCategory(), x.getPrivileges(), x.getStatus(), x.getApprovedOn(), x.getReappointDue()))
					.toList();
		}
		List<OwnAsset> gear = assets.findByOrganizationIdAndAssignedStaffIdOrderByAssetTypeAscNameAsc(org, s.getId()).stream()
				.map(a -> new OwnAsset(a.getId(), a.getTag(), a.getAssetType(), a.getName(), a.getManufacturer(), a.getSerial(),
						a.getLocation(), a.getRoom(), a.getStatus(), a.getWarrantyEnds()))
				.toList();
		return new MyProfile(true, toRecord(s), en, pr, documents.filesOfOwnRecord(s.getId()), gear);
	}

	/**
	 * The person updates their own contact details, address and emergency contact. It saves at once,
	 * and a line goes on the Team page's history so HR sees what changed.
	 */
	@Transactional
	public MyProfile updatePersonal(UserPrincipal p, PersonalUpdate r) {
		StaffMember s = ownRecord(p);
		if (r == null) {
			throw ApiException.badRequest("Nothing to save.");
		}
		String personalEmail = clean(r.personalEmail(), 255);
		if (personalEmail != null && !personalEmail.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
			throw ApiException.badRequest("Enter a valid personal email.");
		}
		List<String> problems = new ArrayList<>();
		addPhoneProblem(problems, r.mobilePhone(), "Mobile phone");
		addPhoneProblem(problems, r.homePhone(), "Home phone");
		addPhoneProblem(problems, r.emergencyPhone(), "Emergency phone");
		if (!problems.isEmpty()) {
			throw ApiException.badRequest(String.join(" ", problems));
		}
		List<String> changed = new ArrayList<>();
		set(changed, "Preferred name", s.getPreferredName(), clean(r.preferredName(), 100), s::setPreferredName);
		set(changed, "Mobile phone", s.getMobilePhone(), clean(r.mobilePhone(), 50), s::setMobilePhone);
		set(changed, "Home phone", s.getHomePhone(), clean(r.homePhone(), 50), s::setHomePhone);
		set(changed, "Personal email", s.getPersonalEmail(), personalEmail, s::setPersonalEmail);
		boolean address = false;
		address |= set(null, null, s.getStreet(), clean(r.street(), 200), s::setStreet);
		address |= set(null, null, s.getApt(), clean(r.apt(), 50), s::setApt);
		address |= set(null, null, s.getCity(), clean(r.city(), 100), s::setCity);
		address |= set(null, null, s.getState(), clean(r.state(), 50), s::setState);
		address |= set(null, null, s.getZip(), clean(r.zip(), 20), s::setZip);
		if (address) {
			changed.add("Home address");
		}
		boolean emergency = false;
		emergency |= set(null, null, s.getEmergencyName(), clean(r.emergencyName(), 150), s::setEmergencyName);
		emergency |= set(null, null, s.getEmergencyRelationship(), clean(r.emergencyRelationship(), 100), s::setEmergencyRelationship);
		emergency |= set(null, null, s.getEmergencyPhone(), clean(r.emergencyPhone(), 50), s::setEmergencyPhone);
		if (emergency) {
			changed.add("Emergency contact");
		}
		set(changed, "Languages", s.getLanguages(), clean(r.languages(), 200), s::setLanguages);
		if (!changed.isEmpty()) {
			staff.save(s);
			jdbc.update("INSERT INTO access_audit (id, organization_id, actor_user_id, actor_name, subject_user_id, subject_email, action, detail) "
					+ "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
					UUID.randomUUID(), p.organizationId(), p.userId(), OpsSupport.displayName(s), p.userId(), p.email(),
					"PROFILE_UPDATED", "Updated their own details: " + String.join(", ", changed));
		}
		return profile(p);
	}

	/** The provider confirms that they attested in CAQH. */
	@Transactional
	public MyProfile attestCaqh(UserPrincipal p, OfficialChecks.CaqhRequest r) {
		StaffMember s = ownRecord(p);
		checks.attest(s, r, OpsSupport.displayName(s));
		return profile(p);
	}

	private static boolean set(List<String> changed, String label, String before, String after,
			java.util.function.Consumer<String> setter) {
		if (java.util.Objects.equals(before == null || before.isBlank() ? null : before.trim(), after)) {
			return false;
		}
		setter.accept(after);
		if (changed != null) {
			changed.add(label);
		}
		return true;
	}

	private static void addPhoneProblem(List<String> problems, String value, String label) {
		String message = com.crm.crm_backend.shared.validation.ContactChecks.phoneError(value, false, label, false);
		if (message != null && !message.isBlank()) {
			problems.add(message);
		}
	}

	private static String clean(String v, int max) {
		if (v == null || v.isBlank()) {
			return null;
		}
		String t = v.trim();
		return t.length() > max ? t.substring(0, max) : t;
	}

	@Transactional
	public FileResponse upload(UserPrincipal p, MultipartFile file, String category, String docType, LocalDate expiresOn,
			String notes) {
		return documents.uploadToOwnRecord(p, ownRecord(p).getId(), file, category, docType, expiresOn, notes);
	}

	@Transactional(readOnly = true)
	public Download download(UserPrincipal p, UUID fileId) {
		return documents.downloadFromOwnRecord(ownRecord(p).getId(), fileId);
	}

	private StaffMember ownRecord(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, "dash");
		return staff.findByOrganizationIdAndUserId(p.organizationId(), p.userId())
				.orElseThrow(() -> ApiException.notFound(
						"Your login is not linked to a staff or provider record yet. Ask your practice admin to link it."));
	}

	private static OwnRecord toRecord(StaffMember m) {
		return new OwnRecord(m.getId(), m.getFirstName(), m.getLastName(), m.getPreferredName(), m.isProvider(),
				m.getJobTitle(), m.getDepartment(), m.getDesignation(), m.getCategory(),
				m.getStatus() == null ? null : m.getStatus().name(), m.getEmail(), m.getMobilePhone(), m.getWorkPhone(),
				m.getLocation(), m.getStartDate(), m.getSpecialty(), m.getSubspecialty(), m.getBoardStatus(),
				m.getBoardName(), m.getBoardExpiresOn(), m.getNpi(), m.getDeaNumber(), m.getDeaExpiresOn(),
				m.getTaxonomyCode(), m.getCaqhId(), m.getCaqhAttestedOn(), OfficialChecks.caqhDue(m), m.getCaqhCycleDays(), m.getLicenseType(), m.getLicenseNumber(), m.getLicenseExpiresOn(),
				m.getCredentialsJson() == null ? List.of() : m.getCredentialsJson(), m.getUpdatedAt(), RequiredDocuments.of(m),
				m.getHomePhone(), m.getPersonalEmail(), m.getStreet(), m.getApt(), m.getCity(), m.getState(), m.getZip(),
				m.getEmergencyName(), m.getEmergencyRelationship(), m.getEmergencyPhone(), m.getLanguages(),
				m.getManagerName(), m.getSupervisorName(), m.getEmploymentType(), m.getFte(), m.getHoursPerWeek(), m.getShift(),
				m.getWorkArrangement());
	}
}
