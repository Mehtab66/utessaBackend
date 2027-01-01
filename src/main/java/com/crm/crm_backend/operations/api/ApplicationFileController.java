package com.crm.crm_backend.operations.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.crm.crm_backend.operations.application.ApplicationFile;
import com.crm.crm_backend.operations.application.ApplicationFile.EntryRequest;
import com.crm.crm_backend.operations.application.ApplicationFile.LocationsRequest;
import com.crm.crm_backend.operations.application.ApplicationFile.RowRequest;
import com.crm.crm_backend.operations.application.ApplicationFile.View;
import com.crm.crm_backend.operations.application.Disclosures;
import com.crm.crm_backend.operations.application.OpsSupport;
import com.crm.crm_backend.operations.application.PracticeGroups;
import com.crm.crm_backend.operations.domain.StaffMember;
import com.crm.crm_backend.shared.security.UserPrincipal;

/**
 * Practice groups, locations and the providers' application files. "/me/application" is the signed-in provider's own file;
 * "/operations/application/{id}" is the same file opened by the office.
 */
@RestController
public class ApplicationFileController {

	private static final String OPS = "/api/v1/operations";
	private static final String ME = "/api/v1/me/application";
	private static final String FILE = OPS + "/application/{staffId}";

	private final PracticeGroups groups;
	private final ApplicationFile file;
	private final Disclosures disclosures;
	private final OpsSupport ops;

	public ApplicationFileController(PracticeGroups groups, ApplicationFile file, Disclosures disclosures, OpsSupport ops) {
		this.groups = groups;
		this.file = file;
		this.disclosures = disclosures;
		this.ops = ops;
	}

	/* ── Groups and locations ───────────────────────────────────────── */

	@GetMapping(OPS + "/groups")
	public List<PracticeGroups.GroupResponse> groups(@AuthenticationPrincipal UserPrincipal p) {
		return groups.groups(p);
	}

	@PostMapping(OPS + "/groups")
	@ResponseStatus(HttpStatus.CREATED)
	public PracticeGroups.GroupResponse createGroup(@AuthenticationPrincipal UserPrincipal p, @RequestBody PracticeGroups.GroupRequest body) {
		return groups.saveGroup(p, null, body);
	}

	@PutMapping(OPS + "/groups/{id}")
	public PracticeGroups.GroupResponse updateGroup(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody PracticeGroups.GroupRequest body) {
		return groups.saveGroup(p, id, body);
	}

	@DeleteMapping(OPS + "/groups/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteGroup(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		groups.deleteGroup(p, id);
	}

	@GetMapping(OPS + "/locations")
	public List<PracticeGroups.LocationResponse> locations(@AuthenticationPrincipal UserPrincipal p) {
		return groups.locations(p);
	}

	@PostMapping(OPS + "/locations")
	@ResponseStatus(HttpStatus.CREATED)
	public PracticeGroups.LocationResponse createLocation(@AuthenticationPrincipal UserPrincipal p, @RequestBody PracticeGroups.LocationRequest body) {
		return groups.saveLocation(p, null, body);
	}

	@PutMapping(OPS + "/locations/{id}")
	public PracticeGroups.LocationResponse updateLocation(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id, @RequestBody PracticeGroups.LocationRequest body) {
		return groups.saveLocation(p, id, body);
	}

	@DeleteMapping(OPS + "/locations/{id}")
	@ResponseStatus(HttpStatus.NO_CONTENT)
	public void deleteLocation(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id) {
		groups.deleteLocation(p, id);
	}

	/* ── The file, for the office ───────────────────────────────────── */

	@GetMapping(OPS + "/application")
	public List<ApplicationFile.Summary> all(@AuthenticationPrincipal UserPrincipal p) {
		return file.all(p);
	}

	@PostMapping(FILE + "/remind")
	public ApplicationFile.Reminded remind(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID staffId) {
		return file.remind(p, file.provider(p, staffId));
	}

	/** Reading the answers is recorded. */
	@PostMapping(FILE + "/disclosures/open")
	public Disclosures.Office openDisclosures(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID staffId) {
		return disclosures.office(p, staffId);
	}

	/* ── The file, for the provider and the office ──────────────────── */

	/** The provider's own file without an id, or the one the office opened. */
	private StaffMember whose(UserPrincipal p, UUID staffId) {
		return staffId == null ? file.own(p) : file.provider(p, staffId);
	}

	@GetMapping({ ME, FILE })
	public View view(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId) {
		return file.view(p, whose(p, staffId));
	}

	@PutMapping({ ME + "/basics", FILE + "/basics" })
	public View basics(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @RequestBody Map<String, String> body) {
		file.basics(whose(p, staffId), body, ops.actorName(p));
		return view(p, staffId);
	}

	@PutMapping({ ME + "/details", FILE + "/details" })
	public View details(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @RequestBody Map<String, Object> body) {
		file.details(whose(p, staffId), body, ops.actorName(p));
		return view(p, staffId);
	}

	@PutMapping({ ME + "/locations", FILE + "/locations" })
	public View chooseLocations(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @RequestBody LocationsRequest body) {
		file.locations(whose(p, staffId), body, ops.actorName(p));
		return view(p, staffId);
	}

	@PostMapping({ ME + "/entries", FILE + "/entries" })
	public View addEntry(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @RequestBody EntryRequest body) {
		file.entry(whose(p, staffId), null, body, ops.actorName(p));
		return view(p, staffId);
	}

	@PutMapping({ ME + "/entries/{id}", FILE + "/entries/{id}" })
	public View updateEntry(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @PathVariable UUID id, @RequestBody EntryRequest body) {
		file.entry(whose(p, staffId), id, body, ops.actorName(p));
		return view(p, staffId);
	}

	@DeleteMapping({ ME + "/entries/{id}", FILE + "/entries/{id}" })
	public View deleteEntry(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @PathVariable UUID id) {
		file.deleteEntry(whose(p, staffId), id, ops.actorName(p));
		return view(p, staffId);
	}

	@PostMapping({ ME + "/records", FILE + "/records" })
	public View addRecord(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @RequestBody RowRequest body) {
		file.row(whose(p, staffId), null, body, ops.actorName(p));
		return view(p, staffId);
	}

	@PutMapping({ ME + "/records/{id}", FILE + "/records/{id}" })
	public View updateRecord(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @PathVariable UUID id, @RequestBody RowRequest body) {
		file.row(whose(p, staffId), id, body, ops.actorName(p));
		return view(p, staffId);
	}

	@DeleteMapping({ ME + "/records/{id}", FILE + "/records/{id}" })
	public View deleteRecord(@AuthenticationPrincipal UserPrincipal p, @PathVariable(required = false) UUID staffId, @PathVariable UUID id) {
		file.deleteRow(whose(p, staffId), id, ops.actorName(p));
		return view(p, staffId);
	}

	/* ── Disclosure answers: the provider only ──────────────────────── */

	@GetMapping(ME + "/disclosures")
	public Disclosures.Own ownDisclosures(@AuthenticationPrincipal UserPrincipal p) {
		return disclosures.own(file.own(p));
	}

	@PutMapping(ME + "/disclosures")
	public Disclosures.Own saveDisclosures(@AuthenticationPrincipal UserPrincipal p, @RequestBody Disclosures.SaveRequest body) {
		return disclosures.save(file.own(p), body);
	}

	@PostMapping(ME + "/disclosures/confirm")
	public Disclosures.Own confirmDisclosures(@AuthenticationPrincipal UserPrincipal p, @RequestBody Disclosures.SaveRequest body) {
		return disclosures.confirm(p, file.own(p), body);
	}
}
