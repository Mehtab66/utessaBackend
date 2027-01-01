package com.crm.crm_backend.automations.api;

import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.automations.application.Automation;
import com.crm.crm_backend.automations.application.AutomationMessages;
import com.crm.crm_backend.automations.application.AutomationMessages.Alert;
import com.crm.crm_backend.automations.application.AutomationStore;
import com.crm.crm_backend.automations.application.AutomationStore.Person;
import com.crm.crm_backend.automations.application.AutomationStore.Practice;
import com.crm.crm_backend.automations.application.AutomationStore.Settings;
import com.crm.crm_backend.automations.application.JoinedJobs;
import com.crm.crm_backend.automations.application.ReminderTexts;
import com.crm.crm_backend.crm.application.RingCentralService;
import com.crm.crm_backend.marketing.application.MktSupport;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;
import com.crm.crm_backend.tools.application.AiClient;

/** The Automations page (owner and admins) and everyone's automation messages under the bell. */
@RestController
@RequestMapping("/api/v1/automations")
public class AutomationController {

	private static final Logger log = LoggerFactory.getLogger(AutomationController.class);
	private static final String MANAGE = "settings";

	public record PersonView(UUID id, String name) {
	}

	/** {@code recipients} is null while the default people hear. {@code hears} is who gets it now. */
	public record AutomationView(String key, String label, String about, String module, boolean enabled, String defaultPeople, List<UUID> recipients,
			List<PersonView> people, List<String> hears, String note, Map<String, String> texts, Map<String, String> standardTexts,
			java.time.LocalDate lastRunOn, int lastRunMessages) {
	}

	public record PageView(String practiceName, String timeZone, boolean timeZoneChosen, String phone, String address, boolean canText,
			List<AutomationView> automations) {
	}

	public record PracticeBody(String timeZone, String phone, String address) {
	}

	public record SettingsBody(boolean enabled, List<UUID> recipients, Map<String, String> texts) {
	}

	private final AutomationStore store;
	private final AutomationMessages messages;
	private final RingCentralService ringCentral;
	private final MktSupport names;
	private final JoinedJobs joined;
	private final AiClient ai;

	public AutomationController(AutomationStore store, AutomationMessages messages, RingCentralService ringCentral, MktSupport names, JoinedJobs joined,
			AiClient ai) {
		this.store = store;
		this.messages = messages;
		this.ringCentral = ringCentral;
		this.names = names;
		this.joined = joined;
		this.ai = ai;
	}

	@GetMapping
	public PageView page(@AuthenticationPrincipal UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, MANAGE);
		UUID org = p.organizationId();
		Practice practice = store.practice(org);
		return new PageView(practice.name(), practice.zone().getId(), practice.zoneChosen(), practice.phone(), practice.address(), ringCentral.canText(org),
				Arrays.stream(Automation.values()).filter(a -> store.moduleOn(org, a)).map(a -> view(org, a)).toList());
	}

	private AutomationView view(UUID org, Automation a) {
		Settings s = store.settings(org, a);
		boolean toPatients = a.defaultPeople() == null;
		AutomationStore.LastRun ran = store.lastRun(org, a);
		if (a.module() == null) {
			return new AutomationView(a.key(), a.label(), a.about(), a.modules(), s.enabled(), a.defaultPeople(), null, null,
					store.recipients(org, a).stream().map(Person::name).toList(), ai.status(org).ready() ? null : a == Automation.WEEKLY_REVIEW
							? "Not working yet: AI is not set up for your practice." : "AI is not set up for your practice, so the email comes without the “Start with” line.",
					null, null, ran.day(), ran.messages());
		}
		if (a.fixedPeople()) {
			String owner = joined.taskProjectOwner(org);
			return new AutomationView(a.key(), a.label(), a.about(), a.modules(), s.enabled(), a.defaultPeople(), null, null,
					owner == null ? List.of() : List.of(owner),
					owner == null ? "Not working yet: turn on Operations tasks and choose a project in Projects settings." : null, null, null,
					ran.day(), ran.messages());
		}
		return new AutomationView(a.key(), a.label(), a.about(), a.modules(), s.enabled(), a.defaultPeople(), s.recipients(),
				toPatients ? List.of() : store.people(org, a).stream().map(x -> new PersonView(x.userId(), x.name())).toList(),
				toPatients ? List.of() : store.recipients(org, a).stream().map(Person::name).toList(), null,
				toPatients ? ReminderTexts.all(s.texts()) : null, toPatients ? ReminderTexts.all(null) : null,
				ran.day(), ran.messages());
	}

	@PutMapping("/practice")
	public PageView savePractice(@AuthenticationPrincipal UserPrincipal p, @RequestBody PracticeBody b) {
		RoleGuard.requireOrgAccess(p, MANAGE);
		if (b.timeZone() == null || !ZoneId.getAvailableZoneIds().contains(b.timeZone())) {
			throw ApiException.badRequest("Choose a time zone from the list.");
		}
		String phone = MktSupport.clean(b.phone());
		if (phone != null && (MktSupport.normalizePhone(phone) == null || phone.length() > 40)) {
			throw ApiException.badRequest("Enter a phone number with 10 digits.");
		}
		if (phone == null && store.settings(p.organizationId(), Automation.VISIT_REMINDERS).enabled()) {
			throw ApiException.badRequest("Visit reminders are on and tell patients which number to call. Turn them off before you remove the phone number.");
		}
		String address = MktSupport.clean(b.address());
		if (address != null && address.length() > 300) {
			throw ApiException.badRequest("Keep the address under 300 characters.");
		}
		store.savePractice(p.organizationId(), b.timeZone(), phone, address, names.actorName(p));
		return page(p);
	}

	@PutMapping("/{key}")
	public PageView save(@AuthenticationPrincipal UserPrincipal p, @PathVariable String key, @RequestBody SettingsBody b) {
		RoleGuard.requireOrgAccess(p, MANAGE);
		UUID org = p.organizationId();
		Automation a = Automation.of(key).filter(x -> store.moduleOn(org, x)).orElseThrow(() -> ApiException.notFound("Automation not found."));
		boolean toPatients = a.defaultPeople() == null;
		if (toPatients && b.enabled() && store.practice(org).phone() == null) {
			throw ApiException.badRequest("Add the practice phone number first. Every reminder tells patients which number to call.");
		}
		List<UUID> people = toPatients || a.fixedPeople() || b.recipients() == null ? null : b.recipients().stream().distinct().toList();
		if (people != null) {
			Set<UUID> allowed = store.people(org, a).stream().map(Person::userId).collect(Collectors.toSet());
			if (people.isEmpty() || !allowed.containsAll(people)) {
				throw ApiException.badRequest(people.isEmpty() ? "Choose at least one person, or turn it off." : "One of these people can't open this page any more. Choose again.");
			}
		}
		store.save(org, a, new Settings(b.enabled(), people, toPatients ? ReminderTexts.check(b.texts()) : null), names.actorName(p));
		log.info("Automation {} of practice {} saved by {}: {}", key, org, p.userId(), b.enabled() ? "on" : "off");
		return page(p);
	}

	/* ── My own morning summary ─────────────────────────────────────── */

	/** {@code available}: this person may have it, and the practice did not turn it off. */
	public record Mine(boolean available, boolean on) {
	}

	public record MineBody(boolean on) {
	}

	@GetMapping("/mine")
	public Mine mine(@AuthenticationPrincipal UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, "dash");
		UUID org = p.organizationId();
		Automation a = Automation.MORNING_SUMMARY;
		return new Mine(store.moduleOn(org, a) && store.settings(org, a).enabled() && store.mayChoose(org, p.userId(), a),
				store.recipients(org, a).stream().anyMatch(x -> x.userId().equals(p.userId())));
	}

	@PutMapping("/mine")
	public Mine mine(@AuthenticationPrincipal UserPrincipal p, @RequestBody MineBody b) {
		if (!mine(p).available()) {
			throw ApiException.forbidden("The morning summary is for managers, while the practice has it on.");
		}
		store.choose(p.organizationId(), p.userId(), Automation.MORNING_SUMMARY, b.on());
		return mine(p);
	}

	/* ── Bell ───────────────────────────────────────────────────────── */

	@GetMapping("/alerts")
	public List<Alert> alerts(@AuthenticationPrincipal UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, "dash");
		return messages.unread(p.organizationId(), p.userId());
	}

	/** Without an id: all of them. */
	@PostMapping("/alerts/read")
	public List<Alert> read(@AuthenticationPrincipal UserPrincipal p, @RequestParam(required = false) UUID id) {
		RoleGuard.requireOrgAccess(p, "dash");
		messages.read(p.organizationId(), p.userId(), id);
		return messages.unread(p.organizationId(), p.userId());
	}
}
