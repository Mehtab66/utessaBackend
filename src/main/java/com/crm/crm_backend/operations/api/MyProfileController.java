package com.crm.crm_backend.operations.api;

import java.time.LocalDate;
import java.util.UUID;

import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.operations.api.dto.OpsDtos.FileResponse;
import com.crm.crm_backend.operations.application.DocumentService.Download;
import com.crm.crm_backend.operations.application.MyProfileService;
import com.crm.crm_backend.operations.application.MyProfileService.MyProfile;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** The signed-in person's own staff or provider record. */
@RestController
@RequestMapping("/api/v1/me/profile")
public class MyProfileController {

	private final MyProfileService service;

	public MyProfileController(MyProfileService service) {
		this.service = service;
	}

	@GetMapping
	public MyProfile profile(@AuthenticationPrincipal UserPrincipal p) {
		return service.profile(p);
	}

	@PutMapping("/personal")
	public MyProfile updatePersonal(@AuthenticationPrincipal UserPrincipal p, @RequestBody MyProfileService.PersonalUpdate body) {
		return service.updatePersonal(p, body);
	}

	@PostMapping("/caqh")
	public MyProfile attestCaqh(@AuthenticationPrincipal UserPrincipal p, @RequestBody com.crm.crm_backend.operations.application.OfficialChecks.CaqhRequest body) {
		return service.attestCaqh(p, body);
	}

	@PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
	@ResponseStatus(HttpStatus.CREATED)
	public FileResponse upload(@AuthenticationPrincipal UserPrincipal p,
			@RequestParam("file") MultipartFile file,
			@RequestParam(required = false) String category,
			@RequestParam(required = false) String docType,
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate expiresOn,
			@RequestParam(required = false) String notes) {
		return service.upload(p, file, category, docType, expiresOn, notes);
	}

	@GetMapping("/files/{id}/content")
	public ResponseEntity<byte[]> content(@AuthenticationPrincipal UserPrincipal p, @PathVariable UUID id,
			@RequestParam(defaultValue = "false") boolean download) {
		Download d = service.download(p, id);
		ContentDisposition disposition = (download ? ContentDisposition.attachment() : ContentDisposition.inline())
				.filename(d.name(), java.nio.charset.StandardCharsets.UTF_8).build();
		MediaType type;
		try {
			type = MediaType.parseMediaType(d.contentType());
		} catch (RuntimeException ex) {
			type = MediaType.APPLICATION_OCTET_STREAM;
		}
		return ResponseEntity.ok()
				.header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
				.header(HttpHeaders.CACHE_CONTROL, "no-store")
				.header("X-Content-Type-Options", "nosniff")
				.header("Content-Security-Policy", "sandbox")
				.contentType(type)
				.body(d.data());
	}
}
