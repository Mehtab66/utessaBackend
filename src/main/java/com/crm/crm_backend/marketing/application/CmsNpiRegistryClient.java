package com.crm.crm_backend.marketing.application;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiCompany;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiPerson;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiResult;
import com.crm.crm_backend.marketing.api.dto.MktDtos.NpiSpecialty;
import com.crm.crm_backend.shared.exception.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The CMS NPI Registry API (public, no key): https://npiregistry.cms.hhs.gov/api/?version=2.1
 * Only search words are sent; no patient data ever leaves Utessa here.
 */
@Component
public class CmsNpiRegistryClient implements NpiRegistryClient {

	private static final Pattern AFTER_MARK = Pattern.compile("-[a-z]|(?<=\\b[A-Z])'[a-z]");
	private static final Pattern SHORT_WORDS = Pattern.compile("\\b(Ne|Nw|Se|Sw|Po)\\b");

	private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
	private final ObjectMapper json;
	private final String baseUrl;

	public CmsNpiRegistryClient(ObjectMapper json,
			@Value("${marketing.npi-registry-url:https://npiregistry.cms.hhs.gov/api/}") String baseUrl) {
		this.json = json;
		this.baseUrl = baseUrl;
	}

	/** Most results a search returns. The registry gives 200 per page. */
	static final int MAX_RESULTS = 200;
	private static final int PAGE = 200;
	private static final int MAX_PAGES = 4;

	@Override
	public List<NpiResult> search(Query q) {
		Map<String, String> params = new LinkedHashMap<>();
		params.put("version", "2.1");
		params.put("limit", String.valueOf(PAGE));
		put(params, "number", q.npi());
		put(params, "first_name", wild(q.firstName()));
		put(params, "last_name", wild(q.lastName()));
		put(params, "organization_name", wild(q.organizationName()));
		put(params, "taxonomy_description", q.taxonomy());
		put(params, "city", q.city());
		put(params, "state", q.state());
		put(params, "postal_code", q.postalCode());
		if ("INDIVIDUAL".equals(q.kind())) {
			params.put("enumeration_type", "NPI-1");
		} else if ("ORGANIZATION".equals(q.kind())) {
			params.put("enumeration_type", "NPI-2");
		}
		// The registry matches a type against any specialty a provider lists (a counselor who also lists
		// "Family Medicine" comes back first). Keep only those whose main specialty is the type asked for,
		// and read a few pages so the list still fills up.
		String type = q.taxonomy() == null || q.taxonomy().isBlank() ? null
				: q.taxonomy().replace("*", "").trim().toLowerCase();
		List<NpiResult> out = new ArrayList<>();
		for (int page = 0; page < MAX_PAGES && out.size() < MAX_RESULTS; page++) {
			params.put("skip", String.valueOf(page * PAGE));
			JsonNode results = fetch(params).path("results");
			for (JsonNode r : results) {
				if (type == null || mainSpecialtyMatches(r, type)) {
					out.add(map(r));
				}
			}
			if (results.size() < PAGE || type == null) {
				break;
			}
		}
		return out.size() > MAX_RESULTS ? out.subList(0, MAX_RESULTS) : out;
	}

	private JsonNode fetch(Map<String, String> params) {
		StringBuilder url = new StringBuilder(baseUrl).append('?');
		params.forEach((k, v) -> url.append(k).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)).append('&'));
		try {
			HttpResponse<String> res = http.send(HttpRequest.newBuilder(URI.create(url.toString()))
					.timeout(Duration.ofSeconds(20)).header("Accept", "application/json").GET().build(),
					HttpResponse.BodyHandlers.ofString());
			if (res.statusCode() != 200) {
				throw ApiException.badRequest("The NPI Registry did not answer (" + res.statusCode() + "). Try again shortly.");
			}
			JsonNode root = json.readTree(res.body());
			if (root.has("Errors")) {
				throw ApiException.badRequest(root.path("Errors").path(0).path("description").asText("Search was not accepted."));
			}
			return root;
		} catch (ApiException e) {
			throw e;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw ApiException.badRequest("The NPI Registry search was interrupted.");
		} catch (javax.net.ssl.SSLException e) {
			throw ApiException.badRequest("The secure connection to the NPI Registry was blocked. Antivirus web scanning on this "
					+ "computer can cause this; ask your IT team to allow npiregistry.cms.hhs.gov.");
		} catch (Exception e) {
			throw ApiException.badRequest("Could not reach the NPI Registry. Check the internet connection and try again.");
		}
	}

	public static boolean mainSpecialtyMatches(JsonNode r, String type) {
		JsonNode first = null;
		for (JsonNode t : r.path("taxonomies")) {
			if (first == null) {
				first = t;
			}
			if (t.path("primary").asBoolean(false)) {
				return t.path("desc").asText("").toLowerCase().contains(type);
			}
		}
		return first != null && first.path("desc").asText("").toLowerCase().contains(type);
	}

	public static NpiResult map(JsonNode r) {
		JsonNode b = r.path("basic");
		boolean org = "NPI-2".equals(r.path("enumeration_type").asText());
		String name = org ? b.path("organization_name").asText("")
				: (b.path("first_name").asText("") + " " + b.path("last_name").asText("")).trim();
		String credential = org ? null : text(b.path("credential"));
		String specialty = null;
		List<NpiSpecialty> specialties = new ArrayList<>();
		for (JsonNode t : r.path("taxonomies")) {
			boolean primary = t.path("primary").asBoolean(false);
			if (primary || specialty == null) {
				specialty = text(t.path("desc"));
			}
			if (text(t.path("desc")) != null) {
				specialties.add(new NpiSpecialty(text(t.path("desc")), primary, text(t.path("license")), text(t.path("state")), text(t.path("code"))));
			}
		}
		specialties.sort((x, y) -> Boolean.compare(y.primary(), x.primary()));
		JsonNode loc = null;
		JsonNode mail = null;
		for (JsonNode a : r.path("addresses")) {
			if ("LOCATION".equals(a.path("address_purpose").asText())) {
				loc = a;
			} else if ("MAILING".equals(a.path("address_purpose").asText())) {
				mail = a;
			}
		}
		if (loc == null) {
			loc = r.path("addresses").path(0);
		}
		String mailing = mail == null ? null : String.join(", ", java.util.stream.Stream.of(
				title(text(mail.path("address_1"))), title(text(mail.path("address_2"))), title(text(mail.path("city"))),
				text(mail.path("state")), zip(text(mail.path("postal_code")))).filter(x -> x != null).toList());
		List<String> otherNames = new ArrayList<>();
		for (JsonNode n : r.path("other_names")) {
			String o = text(n.path("organization_name"));
			if (o == null) {
				o = ((n.path("first_name").asText("") + " " + n.path("last_name").asText("")).trim());
			}
			if (o != null && !o.isBlank()) {
				otherNames.add(title(o));
			}
		}
		String contact = org ? title((b.path("authorized_official_first_name").asText("") + " "
				+ b.path("authorized_official_last_name").asText("")).trim()) : null;
		String contactCred = org ? text(b.path("authorized_official_credential")) : null;
		return new NpiResult(r.path("number").asText(), title(name), credential, specialty,
				org ? null : title(text(b.path("organization_name"))), text(loc.path("telephone_number")),
				text(loc.path("fax_number")), street(text(loc.path("address_1"))), title(text(loc.path("city"))),
				text(loc.path("state")), zip(text(loc.path("postal_code"))), org ? "Organization" : "Individual", false,
				street(text(loc.path("address_2"))), specialties, mailing,
				contact == null || contact.isBlank() ? null : contactCred == null ? contact : contact + ", " + contactCred,
				org ? title(text(b.path("authorized_official_title_or_position"))) : null,
				org ? phone(text(b.path("authorized_official_telephone_number"))) : null, otherNames,
				text(b.path("enumeration_date")), text(b.path("last_updated")),
				"A".equals(b.path("status").asText("A")) ? "Active" : "Inactive",
				org ? company(b, mail == null ? loc : mail, specialties) : null,
				org ? null : new NpiPerson(name(b.path("first_name")), name(b.path("middle_name")), name(b.path("last_name"))));
	}

	/** "SMITH-JONES" becomes "Smith-Jones", and "O'NEIL" becomes "O'Neil". */
	private static String name(JsonNode n) {
		String s = title(text(n));
		return s == null ? null : AFTER_MARK.matcher(s).replaceAll(m -> m.group().toUpperCase());
	}

	private static NpiCompany company(JsonNode basic, JsonNode address, List<NpiSpecialty> specialties) {
		String code = specialties.isEmpty() ? null : specialties.get(0).code();
		String name = text(basic.path("organization_name"));
		if (!"US".equals(address.path("country_code").asText("US"))) {
			return new NpiCompany(name, code, null, null, null, null, null, null);
		}
		return new NpiCompany(name, code, street(text(address.path("address_1"))), street(text(address.path("address_2"))),
				title(text(address.path("city"))), text(address.path("state")), zip(text(address.path("postal_code"))), phone(text(address.path("telephone_number"))));
	}

	/** "200 1ST ST SW" becomes "200 1st St SW", and "PO BOX 5" becomes "PO Box 5". */
	private static String street(String s) {
		return s == null ? null : SHORT_WORDS.matcher(title(s)).replaceAll(m -> m.group().toUpperCase());
	}

	private static String zip(String z) {
		return z != null && z.length() > 5 ? z.substring(0, 5) + "-" + z.substring(5) : z;
	}

	/** "7736451000" → "773-645-1000". */
	private static String phone(String p) {
		return p != null && p.matches("\\d{10}") ? p.substring(0, 3) + "-" + p.substring(3, 6) + "-" + p.substring(6) : p;
	}

	private static String text(JsonNode n) {
		String s = n == null || n.isMissingNode() || n.isNull() ? null : n.asText();
		return s == null || s.isBlank() ? null : s.trim();
	}

	/** "JANE DOE" → "Jane Doe" for display. */
	static String title(String s) {
		if (s == null) {
			return null;
		}
		StringBuilder out = new StringBuilder();
		for (String w : s.toLowerCase().split(" ")) {
			if (w.isEmpty()) {
				continue;
			}
			out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1)).append(' ');
		}
		return out.toString().trim();
	}

	private static void put(Map<String, String> m, String k, String v) {
		if (v != null && !v.isBlank()) {
			m.put(k, v.trim());
		}
	}

	private static String wild(String v) {
		if (v == null || v.isBlank()) {
			return null;
		}
		String t = v.trim();
		return t.length() >= 2 && !t.endsWith("*") ? t + "*" : t;
	}
}
