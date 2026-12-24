package com.crm.crm_backend.automations.api;

import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.automations.application.ModuleSuggestions;
import com.crm.crm_backend.automations.application.ModuleSuggestions.Setup;
import com.crm.crm_backend.automations.application.ModuleSuggestions.Unsubscribe;
import com.crm.crm_backend.automations.application.SuggestionTexts;
import com.crm.crm_backend.automations.application.SuggestionTexts.Text;
import com.crm.crm_backend.billing.domain.BillingModule;
import com.crm.crm_backend.identity.domain.User;
import com.crm.crm_backend.identity.infrastructure.UserRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.RoleGuard;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Suggestion emails: the owner's own switch, the unsubscribe link, and the page of the platform admins. */
@RestController
public class SuggestionController {

	private static final Logger log = LoggerFactory.getLogger(SuggestionController.class);
	private static final String APP = "/api/v1/suggestions";
	private static final String OPEN = "/api/v1/public/suggestions/{token}";
	private static final String PLATFORM = "/api/v1/platform/suggestions";

	public record OnBody(boolean on) {
	}

	/** {@code name} is the module's name for the five module emails. */
	public record Row(String kind, String name, boolean paused, boolean changed, Text text, Text standard, int sent, int clicked, int bought) {
	}

	public record PlatformView(String mailingAddress, boolean paused, int unsubscribed, List<Row> emails) {
	}

	public record TextBody(String subject, String body, Map<String, String> firstLines, boolean paused) {
	}

	private final ModuleSuggestions suggestions;
	private final UserRepository users;

	public SuggestionController(ModuleSuggestions suggestions, UserRepository users) {
		this.suggestions = suggestions;
		this.users = users;
	}

	/* ── In the app ─────────────────────────────────────────────────── */

	@GetMapping(APP + "/mine")
	public OnBody mine(@AuthenticationPrincipal UserPrincipal p) {
		return new OnBody(suggestions.on(owner(p).getEmail()));
	}

	@PutMapping(APP + "/mine")
	public OnBody setMine(@AuthenticationPrincipal UserPrincipal p, @RequestBody OnBody b) {
		String email = owner(p).getEmail();
		suggestions.set(email, b.on());
		return new OnBody(suggestions.on(email));
	}

	private User owner(UserPrincipal p) {
		RoleGuard.requireOrgAccess(p, "settings");
		if (!"OWNER".equals(p.role())) {
			throw ApiException.forbidden("Only the practice owner gets these emails.");
		}
		return users.findById(p.userId()).orElseThrow(() -> ApiException.notFound("Account not found."));
	}

	@PostMapping(APP + "/clicked")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void clicked(@AuthenticationPrincipal UserPrincipal p, @RequestParam String token) {
		RoleGuard.requireOrgAccess(p, "dash");
		suggestions.clicked(p.organizationId(), token);
	}

	@PostMapping(APP + "/looked")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void looked(@AuthenticationPrincipal UserPrincipal p, @RequestParam String module) {
		RoleGuard.requireOrgAccess(p, "dash");
		suggestions.looked(p.organizationId(), BillingModule.fromKey(module).orElseThrow(() -> ApiException.notFound("Module not found.")));
	}

	/* ── From the email, without signing in ─────────────────────────── */

	@GetMapping(OPEN)
	public Unsubscribe open(@PathVariable String token) {
		return find(token);
	}

	@PostMapping(OPEN)
	public Unsubscribe choose(@PathVariable String token, @RequestBody OnBody b) {
		suggestions.set(find(token).email(), b.on());
		return find(token);
	}

	/** The email program's own unsubscribe button. */
	@PostMapping(OPEN + "/unsubscribe")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void oneClick(@PathVariable String token) {
		suggestions.set(find(token).email(), false);
	}

	private Unsubscribe find(String token) {
		Unsubscribe u = suggestions.byToken(token);
		if (u == null) {
			throw ApiException.notFound("This link is not valid.");
		}
		return u;
	}

	/* ── Platform admins ────────────────────────────────────────────── */

	@GetMapping(PLATFORM)
	public PlatformView platform(@AuthenticationPrincipal UserPrincipal p) {
		requireAdmin(p);
		Setup s = suggestions.setup();
		Map<String, int[]> results = suggestions.results();
		return new PlatformView(s.mailingAddress(), s.paused(), suggestions.stops(), SuggestionTexts.KINDS.stream().map(kind -> {
			Text text = suggestions.text(kind);
			Text standard = SuggestionTexts.standard(kind);
			int[] r = results.getOrDefault(kind, new int[3]);
			String name = BillingModule.fromKey(kind).map(BillingModule::label).orElse(SuggestionTexts.OVERVIEW.equals(kind) ? "Overview of all modules" : "Free trial");
			return new Row(kind, name, suggestions.paused(kind), !text.equals(standard), text, standard, r[0], r[1], r[2]);
		}).toList());
	}

	@PutMapping(PLATFORM)
	public PlatformView saveSetup(@AuthenticationPrincipal UserPrincipal p, @RequestBody Setup b) {
		String who = requireAdmin(p);
		String address = b.mailingAddress() == null || b.mailingAddress().isBlank() ? null : b.mailingAddress().strip().replaceAll("\\s+", " ");
		if (address != null && (address.length() < 10 || address.length() > 300)) {
			throw ApiException.badRequest("Enter the full mailing address: street or PO box, city, state and ZIP code.");
		}
		suggestions.save(new Setup(address, b.paused()), who);
		log.info("Module suggestions setup saved by user {}: {}", p.userId(), b.paused() ? "paused" : "on");
		return platform(p);
	}

	@PutMapping(PLATFORM + "/{kind}")
	public PlatformView saveText(@AuthenticationPrincipal UserPrincipal p, @PathVariable String kind, @RequestBody TextBody b) {
		String who = requireAdmin(p);
		if (!SuggestionTexts.KINDS.contains(kind)) {
			throw ApiException.notFound("Email not found.");
		}
		suggestions.save(kind, new Text(b.subject(), b.body(), b.firstLines()), b.paused(), who);
		log.info("Module suggestion {} saved by user {}", kind, p.userId());
		return platform(p);
	}

	private String requireAdmin(UserPrincipal p) {
		if (p == null || !p.superAdmin()) {
			throw ApiException.forbidden("Platform console is for super admins only.");
		}
		return users.findById(p.userId()).map(User::getFullName).orElse("Platform admin");
	}
}
