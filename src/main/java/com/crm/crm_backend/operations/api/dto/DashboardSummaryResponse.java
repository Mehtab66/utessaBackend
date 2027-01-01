package com.crm.crm_backend.operations.api.dto;

import java.util.List;

/**
 * Home dashboard numbers. A number is null when the caller's role can't open the page it comes
 * from, so nobody sees counts from parts of the practice they have no access to.
 */
public record DashboardSummaryResponse(
		Long activePatientLeads,
		Long openLeadFollowUps,
		Long providerCount,
		Long staffOnboarding,
		Long expiringLicenses,
		Long expiredLicenses,
		Long vendorsNeedingBaa,
		Long inventoryItems,
		Long inventoryLowStock,
		Long inventoryOpenRequests,
		Long visitsWaitingApproval,
		List<AttentionItem> attention
) {
	public record AttentionItem(String title, String meta, String tone, String module) {
	}
}
