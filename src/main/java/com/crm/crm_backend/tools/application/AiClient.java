package com.crm.crm_backend.tools.application;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.Base64PdfSource;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.crm.crm_backend.calendar.application.CalendarSettingsService;
import com.crm.crm_backend.shared.exception.ApiException;
import com.crm.crm_backend.shared.net.SystemTrust;

/**
 * The AI tools' one way to reach Claude. Uses the same {@code assistant.api-key} / {@code assistant.model}
 * as the rest of Utessa. Every call checks that the practice confirmed a signed BAA with the AI provider,
 * because what people write and upload here is usually patient information.
 */
@Component
public class AiClient {

	public record Status(boolean configured, boolean baaConfirmed) {
		public boolean ready() {
			return configured && baaConfirmed;
		}
	}

	/** A file sent with the request: a PDF or an image. */
	public record Attachment(String mediaType, byte[] bytes) {
	}

	private final AnthropicClient client;
	private final String model;
	private final CalendarSettingsService settings;

	public AiClient(@Value("${assistant.api-key:}") String apiKey,
			@Value("${assistant.model:claude-opus-5-5}") String model, CalendarSettingsService settings) {
		this.model = model;
		this.settings = settings;
		this.client = apiKey == null || apiKey.isBlank() ? null
				: AnthropicOkHttpClient.builder()
						.apiKey(apiKey.trim())
						.sslSocketFactory(SystemTrust.sslContext().getSocketFactory())
						.trustManager(SystemTrust.trustManager())
						.timeout(Duration.ofSeconds(180))
						.build();
	}

	public Status status(UUID organizationId) {
		return new Status(client != null, settings.aiRules(organizationId).aiBaa());
	}

	public String model() {
		return model;
	}

	/** Sends one request and returns the text answer. */
	public String ask(UUID organizationId, String system, String prompt, Attachment file, long maxTokens) {
		Status s = status(organizationId);
		if (!s.configured()) {
			throw ApiException.badRequest("AI isn't set up on the server yet (no AI key).");
		}
		if (!s.baaConfirmed()) {
			throw ApiException.forbidden("Your practice owner or admin must first confirm the BAA with the AI provider is signed.");
		}
		List<ContentBlockParam> blocks = new ArrayList<>();
		if (file != null) {
			String b64 = Base64.getEncoder().encodeToString(file.bytes());
			if ("application/pdf".equals(file.mediaType())) {
				blocks.add(ContentBlockParam.ofDocument(Base64PdfSource.builder().data(b64).build()));
			} else {
				blocks.add(ContentBlockParam.ofImage(Base64ImageSource.builder().data(b64).mediaType(imageType(file.mediaType())).build()));
			}
		}
		blocks.add(ContentBlockParam.ofText(prompt));
		try {
			Message msg = client.messages().create(MessageCreateParams.builder()
					.model(model)
					.maxTokens(maxTokens)
					.system(system)
					.addUserMessageOfContentBlockParams(blocks)
					.build());
			String text = msg.content().stream().flatMap(b -> b.text().stream()).map(tb -> tb.text())
					.collect(Collectors.joining("\n")).trim();
			if (text.isEmpty()) {
				throw ApiException.badRequest("The AI gave an empty answer. Try again.");
			}
			return text;
		} catch (ApiException ex) {
			throw ex;
		} catch (Exception ex) {
			throw ApiException.badRequest("The AI could not be reached. Try again in a minute.");
		}
	}

	private static Base64ImageSource.MediaType imageType(String type) {
		return switch (type) {
			case "image/png" -> Base64ImageSource.MediaType.IMAGE_PNG;
			case "image/webp" -> Base64ImageSource.MediaType.IMAGE_WEBP;
			case "image/gif" -> Base64ImageSource.MediaType.IMAGE_GIF;
			default -> Base64ImageSource.MediaType.IMAGE_JPEG;
		};
	}
}
