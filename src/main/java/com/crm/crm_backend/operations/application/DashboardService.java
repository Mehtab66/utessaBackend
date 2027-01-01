package com.crm.crm_backend.operations.application;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.crm.domain.LeadStatus;
import com.crm.crm_backend.crm.domain.Lifecycle;
import com.crm.crm_backend.crm.infrastructure.PatientRepository;
import com.crm.crm_backend.operations.api.dto.DashboardSummaryResponse;
import com.crm.crm_backend.operations.api.dto.DashboardSummaryResponse.AttentionItem;
import com.crm.crm_backend.operations.domain.EmploymentStatus;
import com.crm.crm_backend.operations.domain.InventoryItem;
import com.crm.crm_backend.operations.domain.VendorBaaStatus;
import com.crm.crm_backend.operations.infrastructure.InventoryItemRepository;
import com.crm.crm_backend.operations.infrastructure.InventoryRequestRepository;
import com.crm.crm_backend.operations.infrastructure.StaffMemberRepository;
import com.crm.crm_backend.operations.infrastructure.VendorRepository;
import com.crm.crm_backend.organization.infrastructure.OrganizationRepository;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.shared.tenant.TenantContext;

@Service
public class DashboardService {

	/** Inventory requests that still need someone to act. */
	private static final Set<String> OPEN_REQUESTS = Set.of("Requested", "Approved", "Ordered");

	private final PatientRepository leadRepository;
	private final StaffMemberRepository staffRepository;
	private final VendorRepository vendorRepository;
	private final OrganizationRepository organizationRepository;
	private final InventoryItemRepository inventoryItems;
	private final InventoryRequestRepository inventoryRequests;
	private final com.crm.crm_backend.projects.infrastructure.PmTaskRepository pmTasks;
	private final com.crm.crm_backend.projects.application.PmSupport pmSupport;
	private final BillingCheck billing;

	public DashboardService(
			PatientRepository leadRepository,
			StaffMemberRepository staffRepository,
			VendorRepository vendorRepository,
			OrganizationRepository organizationRepository,
			InventoryItemRepository inventoryItems,
			InventoryRequestRepository inventoryRequests,
			com.crm.crm_backend.projects.infrastructure.PmTaskRepository pmTasks,
			com.crm.crm_backend.projects.application.PmSupport pmSupport,
			BillingCheck billing
	) {
		this.billing = billing;
		this.pmTasks = pmTasks;
		this.pmSupport = pmSupport;
		this.leadRepository = leadRepository;
		this.staffRepository = staffRepository;
		this.vendorRepository = vendorRepository;
		this.organizationRepository = organizationRepository;
		this.inventoryItems = inventoryItems;
		this.inventoryRequests = inventoryRequests;
	}

	/**
	 * Counts and alerts for the caller's Home page. Each one is worked out only when the practice has
	 * the module on and the caller's role can open the page it belongs to; the rest stay null.
	 */
	@Transactional(readOnly = true)
	public DashboardSummaryResponse summary(UserPrincipal principal, String tz) {
		RoleGuard.requireOrgAccess(principal, "dash");
		var orgId = TenantContext.requireOrganizationId();
		Set<String> enabled = organizationRepository.findById(orgId)
				.map(o -> o.getEnabledServices() == null ? Set.<String>of() : Set.copyOf(o.getEnabledServices()))
				.orElse(Set.of());
		boolean crm = enabled.contains("crm");
		boolean ops = enabled.contains("ops");
		boolean seesLeads = crm && RoleGuard.has(principal, "patients");
		boolean seesFollowUps = crm && (RoleGuard.has(principal, "patients") || RoleGuard.has(principal, "crmtasks"));
		boolean seesProviders = ops && RoleGuard.has(principal, "creds");
		boolean seesStaff = ops && RoleGuard.has(principal, "staff");
		boolean seesVendors = ops && RoleGuard.has(principal, "vendors");
		boolean seesInventory = ops && RoleGuard.has(principal, "inventory");

		List<LeadStatus> active = List.of(LeadStatus.NEW, LeadStatus.ATTEMPTING_CONTACT, LeadStatus.CONTACTED,
				LeadStatus.QUALIFIED, LeadStatus.APPOINTMENT_SCHEDULED, LeadStatus.SHOWED);
		List<LeadStatus> waiting = List.of(LeadStatus.NEW, LeadStatus.ATTEMPTING_CONTACT, LeadStatus.CONTACTED,
				LeadStatus.QUALIFIED);
		Long leads = seesLeads
				? leadRepository.countByOrganizationIdAndLifecycleStageAndLeadStatusIn(orgId, Lifecycle.LEAD, active)
				: null;
		Long openFollowUps = seesFollowUps
				? leadRepository.countByOrganizationIdAndLifecycleStageAndLeadStatusIn(orgId, Lifecycle.LEAD, waiting)
				: null;
		Long providers = seesProviders ? staffRepository.countByOrganizationIdAndProvider(orgId, true) : null;
		Long expiring = seesProviders ? staffRepository.countExpiringLicenses(orgId, LocalDate.now(), LocalDate.now().plusDays(60)) : null;
		Long expired = seesProviders ? staffRepository.countExpiredLicenses(orgId, LocalDate.now()) : null;
		Long onboarding = seesStaff ? staffRepository.countByOrganizationIdAndProviderAndStatus(orgId, false, EmploymentStatus.ONBOARDING) : null;
		Long baaGaps = seesVendors
				? vendorRepository.countByOrganizationIdAndActiveTrueAndBaaStatusIn(orgId, List.of(VendorBaaStatus.PENDING, VendorBaaStatus.MISSING))
				: null;

		Long itemCount = null;
		Long lowStock = null;
		Long openRequests = null;
		if (seesInventory) {
			List<InventoryItem> items = inventoryItems.findByOrganizationIdOrderByNameAsc(orgId);
			itemCount = (long) items.size();
			lowStock = items.stream()
					.filter(i -> i.getReorderLevel() != null && i.getQty() <= i.getReorderLevel())
					.count();
			boolean inventoryAdmin = RoleGuard.has(principal, "vendors");
			openRequests = inventoryRequests.findByOrganizationIdOrderByCreatedAtDesc(orgId).stream()
					.filter(r -> OPEN_REQUESTS.contains(r.getStatus()))
					.filter(r -> inventoryAdmin || principal.userId().equals(r.getRequestedBy()))
					.count();
		}

		// Null without Patient Access or without recorded approvals: then there is nothing to count
		BillingCheck.WaitingList waitingVisits = seesProviders ? billing.waiting(orgId, OpsSupport.zone(tz)) : null;
		Long visitsWaiting = waitingVisits != null && waitingVisits.on() ? (long) waitingVisits.visits() : null;

		List<AttentionItem> attention = new ArrayList<>();
		if (openFollowUps != null && openFollowUps > 0) {
			attention.add(new AttentionItem(plural(openFollowUps, "patient lead") + " need follow-up",
					"Patient leads & calls", "amber", "crm"));
		}
		if (visitsWaiting != null && visitsWaiting > 0) {
			attention.add(new AttentionItem(plural(visitsWaiting, "booked visit") + (visitsWaiting == 1 ? " waits" : " wait") + " for a payer approval",
					"Insurance credentialing · Start with " + waitingVisits.start(), "amber", "ops"));
		}
		if (expired != null && expired > 0) {
			attention.add(new AttentionItem(plural(expired, "provider license") + " expired",
					"Credentials", "red", "ops"));
		}
		if (expiring != null && expiring > 0) {
			attention.add(new AttentionItem(plural(expiring, "provider license") + " due in 60 days",
					"Credentials", "red", "ops"));
		}
		if (baaGaps != null && baaGaps > 0) {
			attention.add(new AttentionItem(plural(baaGaps, "vendor BAA") + " still open", "Vendors", "amber", "ops"));
		}
		if (onboarding != null && onboarding > 0) {
			attention.add(new AttentionItem(plural(onboarding, "staff member") + " still onboarding", "Staff", "ink", "ops"));
		}
		if (lowStock != null && lowStock > 0) {
			attention.add(new AttentionItem(plural(lowStock, "inventory item") + " at or below reorder level",
					"Inventory", "red", "ops"));
		}
		if (openRequests != null && openRequests > 0) {
			attention.add(new AttentionItem(plural(openRequests, "supply request") + " waiting",
					"Inventory", "amber", "ops"));
		}
		if (enabled.contains("pm") && RoleGuard.has(principal, "projects")) {
			LocalDate pmToday = pmSupport.today(orgId);
			long lateTasks = pmTasks.findAssigned(orgId, principal.userId()).stream()
					.filter(t -> t.getCompletedAt() == null && t.getDueDate() != null && t.getDueDate().isBefore(pmToday))
					.count();
			if (lateTasks > 0) {
				attention.add(0, new AttentionItem(plural(lateTasks, "project task") + " of yours overdue", "Projects", "red", "pm"));
			}
		}
		if (attention.isEmpty()) {
			attention.add(new AttentionItem("You're caught up", "No urgent items right now", "teal", null));
		}

		return new DashboardSummaryResponse(leads, openFollowUps, providers, onboarding, expiring, expired, baaGaps,
				itemCount, lowStock, openRequests, visitsWaiting, attention.stream().limit(4).toList());
	}

	private static String plural(long n, String noun) {
		return n + " " + noun + (n == 1 ? "" : "s");
	}
}
