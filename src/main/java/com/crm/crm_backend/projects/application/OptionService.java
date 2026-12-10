package com.crm.crm_backend.projects.application;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.crm.crm_backend.projects.api.PmDtos.NewOptionRequest;
import com.crm.crm_backend.projects.api.PmDtos.OptionItem;
import com.crm.crm_backend.projects.api.PmDtos.OptionView;
import com.crm.crm_backend.projects.api.PmDtos.OptionsRequest;
import com.crm.crm_backend.projects.domain.PmOption;
import com.crm.crm_backend.projects.infrastructure.PmOptionRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** The practice's task categories, departments, locations and labels. */
@Service
public class OptionService {

	public static final String CATEGORY = "CATEGORY";
	public static final String DEPARTMENT = "DEPARTMENT";
	public static final String LOCATION = "LOCATION";
	public static final String LABEL = "LABEL";
	static final Set<String> KINDS = Set.of(CATEGORY, DEPARTMENT, LOCATION, LABEL);
	private static final int MAX_PER_KIND = 100;

	/** Healthcare categories every practice starts with. They can be renamed or removed. */
	static final String[][] DEFAULT_CATEGORIES = { { "Clinical", "red" }, { "Administrative", "gray" }, { "Billing", "green" },
			{ "Compliance", "amber" }, { "Inventory", "teal" }, { "Facility", "ink" }, { "IT", "blue" }, { "HR", "blue" } };

	private final PmOptionRepository repo;
	private final PmSupport support;

	public OptionService(PmOptionRepository repo, PmSupport support) {
		this.repo = repo;
		this.support = support;
	}

	/** Every list, with the default categories created on first use. */
	@Transactional
	public List<OptionView> all(UUID org) {
		List<PmOption> list = repo.findByOrganizationIdOrderByKindAscPositionAsc(org);
		if (list.stream().noneMatch(o -> CATEGORY.equals(o.getKind())) && !support.settings(org).isCategoriesSeeded()) {
			for (int i = 0; i < DEFAULT_CATEGORIES.length; i++) {
				PmOption o = new PmOption();
				o.setOrganizationId(org);
				o.setKind(CATEGORY);
				o.setName(DEFAULT_CATEGORIES[i][0]);
				o.setTone(DEFAULT_CATEGORIES[i][1]);
				o.setPosition(i);
				repo.save(o);
			}
			support.markCategoriesSeeded(org);
			list = repo.findByOrganizationIdOrderByKindAscPositionAsc(org);
		}
		return list.stream().map(OptionService::view).toList();
	}

	@Transactional
	public List<OptionView> list(UserPrincipal p) {
		support.require(p);
		return all(p.organizationId());
	}

	/** Saves one whole list in order. Items left out are removed (tasks keep working, just without that value). */
	@Transactional
	public List<OptionView> save(UserPrincipal p, String kindParam, OptionsRequest r) {
		support.requireAdmin(p);
		UUID org = p.organizationId();
		String kind = kind(kindParam);
		all(org);
		List<OptionItem> items = r == null || r.items() == null ? List.of() : r.items();
		if (items.size() > MAX_PER_KIND) {
			throw ApiException.badRequest("A list can have up to " + MAX_PER_KIND + " items.");
		}
		Set<String> seen = new HashSet<>();
		for (OptionItem i : items) {
			String name = PmSupport.required(i.name(), 80, "A name");
			if (!seen.add(name.toLowerCase(Locale.ROOT))) {
				throw ApiException.badRequest("\"" + name + "\" is in the list twice.");
			}
		}
		Map<UUID, PmOption> existing = repo.findByOrganizationIdAndKindOrderByPositionAsc(org, kind).stream()
				.collect(Collectors.toMap(PmOption::getId, Function.identity()));
		Set<UUID> kept = new HashSet<>();
		List<PmOption> toSave = new ArrayList<>();
		for (int i = 0; i < items.size(); i++) {
			OptionItem item = items.get(i);
			PmOption o;
			if (item.id() != null) {
				o = existing.get(item.id());
				if (o == null) {
					throw ApiException.badRequest("This list was changed by someone else. Reload the page and try again.");
				}
				kept.add(o.getId());
			} else {
				o = new PmOption();
				o.setOrganizationId(org);
				o.setKind(kind);
			}
			o.setName(PmSupport.clean(item.name(), 80));
			o.setTone(tone(item.tone()));
			o.setPosition(i);
			toSave.add(o);
		}
		// Remove first so a renamed item can take a removed item's name.
		existing.values().stream().filter(o -> !kept.contains(o.getId())).forEach(repo::delete);
		repo.flush();
		// Park names first so swapping two names doesn't trip the unique index.
		for (PmOption o : toSave) {
			if (o.getId() != null) {
				String name = o.getName();
				o.setName("~" + o.getId());
				repo.saveAndFlush(o);
				o.setName(name);
			}
		}
		repo.saveAll(toSave);
		repo.flush();
		if (CATEGORY.equals(kind)) {
			support.markCategoriesSeeded(org);
		}
		return all(org);
	}

	/** Adds one item. Anyone may add a label while tagging a task; the other lists are for managers. */
	@Transactional
	public OptionView add(UserPrincipal p, NewOptionRequest r) {
		support.require(p);
		String kind = kind(r == null ? null : r.kind());
		if (!LABEL.equals(kind)) {
			support.requireAdmin(p);
		}
		UUID org = p.organizationId();
		String name = PmSupport.required(r.name(), 80, "A name");
		List<PmOption> list = repo.findByOrganizationIdAndKindOrderByPositionAsc(org, kind);
		for (PmOption o : list) {
			if (o.getName().equalsIgnoreCase(name)) {
				return view(o);
			}
		}
		if (list.size() >= MAX_PER_KIND) {
			throw ApiException.badRequest("A list can have up to " + MAX_PER_KIND + " items.");
		}
		PmOption o = new PmOption();
		o.setOrganizationId(org);
		o.setKind(kind);
		o.setName(name);
		o.setTone(tone(r.tone()));
		o.setPosition(list.isEmpty() ? 0 : list.get(list.size() - 1).getPosition() + 1);
		return view(repo.save(o));
	}

	/** Checks that an option id belongs to this practice and list; null clears. */
	public UUID check(UUID org, String kind, UUID id) {
		if (id == null) {
			return null;
		}
		PmOption o = repo.findByIdAndOrganizationId(id, org)
				.orElseThrow(() -> ApiException.badRequest("That " + label(kind) + " doesn't exist any more. Reload the page."));
		if (!kind.equals(o.getKind())) {
			throw ApiException.badRequest("That isn't a " + label(kind) + ".");
		}
		return id;
	}

	/** Names of options by id. */
	public Map<UUID, String> names(UUID org) {
		return repo.findByOrganizationIdOrderByKindAscPositionAsc(org).stream()
				.collect(Collectors.toMap(PmOption::getId, PmOption::getName));
	}

	private static String label(String kind) {
		return kind.toLowerCase(Locale.ROOT);
	}

	private static String kind(String value) {
		String k = value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
		if (!KINDS.contains(k)) {
			throw ApiException.badRequest("The list must be categories, departments, locations or labels.");
		}
		return k;
	}

	private static String tone(String value) {
		String t = value == null ? "gray" : value.trim().toLowerCase(Locale.ROOT);
		return PmSupport.TONES.contains(t) ? t : "gray";
	}

	static OptionView view(PmOption o) {
		return new OptionView(o.getId(), o.getKind(), o.getName(), o.getTone(), o.getPosition());
	}
}
