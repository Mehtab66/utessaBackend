package com.crm.crm_backend.projects.application;

import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import com.crm.crm_backend.operations.domain.OpsFile;
import com.crm.crm_backend.operations.infrastructure.OpsFileRepository;
import com.crm.crm_backend.projects.api.PmDtos.LinkRequest;
import com.crm.crm_backend.projects.api.PmDtos.TaskDetail;
import com.crm.crm_backend.projects.application.TaskService.Found;
import com.crm.crm_backend.projects.domain.PmAttachment;
import com.crm.crm_backend.projects.domain.PmAttachmentBlob;
import com.crm.crm_backend.projects.infrastructure.PmAttachmentBlobRepository;
import com.crm.crm_backend.projects.infrastructure.PmAttachmentRepository;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.security.UserPrincipal;

/** Task attachments: uploaded files (up to 10 MB), web links and links to document vault files. */
@Service
public class AttachmentService {

	static final long MAX_BYTES = 10L * 1024 * 1024;
	private static final int MAX_PER_TASK = 30;

	private final PmAttachmentRepository attachments;
	private final PmAttachmentBlobRepository blobs;
	private final OpsFileRepository vaultFiles;
	private final TaskService taskService;
	private final PmSupport support;
	private final PmAuditLog audit;

	public AttachmentService(PmAttachmentRepository attachments, PmAttachmentBlobRepository blobs, OpsFileRepository vaultFiles,
			TaskService taskService, PmSupport support, PmAuditLog audit) {
		this.attachments = attachments;
		this.blobs = blobs;
		this.vaultFiles = vaultFiles;
		this.taskService = taskService;
		this.support = support;
		this.audit = audit;
	}

	public record Download(String name, String contentType, byte[] data) {
	}

	@Transactional
	public TaskDetail upload(UserPrincipal p, UUID taskId, MultipartFile file) {
		support.require(p);
		Found f = writable(p, taskId);
		if (file == null || file.isEmpty()) {
			throw ApiException.badRequest("Choose a file to attach.");
		}
		if (file.getSize() > MAX_BYTES) {
			throw ApiException.badRequest("Files can be up to 10 MB. For bigger files, add a link instead.");
		}
		byte[] data;
		try {
			data = file.getBytes();
		} catch (IOException e) {
			throw ApiException.badRequest("The file couldn't be read. Try again.");
		}
		String name = PmSupport.clean(file.getOriginalFilename() == null ? null : file.getOriginalFilename().replaceAll("[\\\\/]", "_"), 255);
		PmAttachment a = base(p, f, "FILE", name == null ? "file" : name);
		a.setContentType(PmSupport.clean(file.getContentType() == null ? "application/octet-stream" : file.getContentType(), 150));
		a.setSizeBytes((long) data.length);
		attachments.save(a);
		PmAttachmentBlob b = new PmAttachmentBlob();
		b.setAttachmentId(a.getId());
		b.setData(data);
		blobs.save(b);
		added(p, f, a);
		return taskService.detailOf(p, f);
	}

	/** Adds a web link (url) or a document vault file (vaultFileId). */
	@Transactional
	public TaskDetail addLink(UserPrincipal p, UUID taskId, LinkRequest r) {
		support.require(p);
		Found f = writable(p, taskId);
		if (r == null) {
			throw ApiException.badRequest("Add a web address or pick a vault file.");
		}
		PmAttachment a;
		if (r.vaultFileId() != null) {
			if (!support.canLinkVault(p)) {
				throw ApiException.forbidden("Linking vault files needs the Operations module and access to the document vault.");
			}
			OpsFile file = vaultFiles.findByIdAndOrganizationId(r.vaultFileId(), p.organizationId())
					.filter(x -> "VAULT".equals(x.getSpace()))
					.orElseThrow(() -> ApiException.badRequest("That vault file wasn't found."));
			a = base(p, f, "VAULT", PmSupport.clean(file.getName(), 255));
			a.setVaultFileId(file.getId());
			a.setContentType(PmSupport.clean(file.getContentType(), 150));
			a.setSizeBytes(file.getSizeBytes());
		} else {
			String url = url(r.url());
			String name = PmSupport.clean(r.name(), 255);
			a = base(p, f, "LINK", name == null ? PmSupport.clean(URI.create(url).getHost(), 255) : name);
			a.setUrl(url);
		}
		attachments.save(a);
		added(p, f, a);
		return taskService.detailOf(p, f);
	}

	/** An uploaded file's bytes. Opening a file on a patient-linked task goes in the audit trail. */
	@Transactional
	public Download content(UserPrincipal p, UUID id) {
		support.require(p);
		PmAttachment a = attachments.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Attachment not found. It may have been removed."));
		Found f = taskService.find(p, a.getTaskId());
		if (!"FILE".equals(a.getKind())) {
			throw ApiException.badRequest("This attachment is a link, not a file.");
		}
		PmAttachmentBlob b = blobs.findById(a.getId()).orElseThrow(() -> ApiException.notFound("The file is missing."));
		if (f.task().isPatientLinked()) {
			audit.record(p, "ATTACHMENT_OPENED", f.project(), f.task(), a.getName());
		}
		return new Download(a.getName(), a.getContentType(), b.getData());
	}

	@Transactional
	public TaskDetail delete(UserPrincipal p, UUID id) {
		support.require(p);
		PmAttachment a = attachments.findByIdAndOrganizationId(id, p.organizationId())
				.orElseThrow(() -> ApiException.notFound("Attachment not found. It may have been removed."));
		Found f = writable(p, a.getTaskId());
		if (!PmAccess.atLeast(f.role(), PmAccess.EDITOR) && !p.userId().equals(a.getUploadedByUserId())) {
			throw ApiException.forbidden("Only the person who added this, an editor or the project lead can remove it.");
		}
		attachments.delete(a);
		taskService.log(p, f.task(), "removed the attachment \"" + a.getName() + "\"");
		audit.record(p, "ATTACHMENT_REMOVED", f.project(), f.task(), a.getName());
		taskService.touch(f.task());
		return taskService.detailOf(p, f);
	}

	private Found writable(UserPrincipal p, UUID taskId) {
		Found f = taskService.find(p, taskId);
		TaskService.requireCanWork(f);
		TaskService.requireNotArchived(f.project());
		return f;
	}

	private PmAttachment base(UserPrincipal p, Found f, String kind, String name) {
		if (attachments.countByTaskId(f.task().getId()) >= MAX_PER_TASK) {
			throw ApiException.badRequest("A task can have up to " + MAX_PER_TASK + " attachments.");
		}
		PmAttachment a = new PmAttachment();
		a.setOrganizationId(p.organizationId());
		a.setTaskId(f.task().getId());
		a.setKind(kind);
		a.setName(name == null ? "Attachment" : name);
		a.setUploadedByUserId(p.userId());
		return a;
	}

	private void added(UserPrincipal p, Found f, PmAttachment a) {
		taskService.log(p, f.task(), "attached \"" + a.getName() + "\"");
		audit.record(p, "ATTACHMENT_ADDED", f.project(), f.task(), a.getName());
		taskService.touch(f.task());
	}

	static String url(String value) {
		String u = PmSupport.clean(value, 2000);
		if (u == null) {
			throw ApiException.badRequest("Add a web address.");
		}
		if (!u.toLowerCase(Locale.ROOT).matches("^https?://.+")) {
			u = "https://" + u;
		}
		try {
			URI uri = URI.create(u);
			if (uri.getHost() == null || !uri.getHost().contains(".")) {
				throw new IllegalArgumentException();
			}
		} catch (IllegalArgumentException e) {
			throw ApiException.badRequest("That web address doesn't look right.");
		}
		return u;
	}
}
