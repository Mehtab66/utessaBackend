package com.crm.crm_backend.crm.application;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import com.crm.crm_backend.organization.application.PracticeAddresses;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * The small page Google, Microsoft, Zoom and RingCentral return to. Their return address is fixed, so this page tells
 * the Utessa window on the practice's own address how it went, and closes itself. The practice comes from the signed
 * state, so the answer can only go to an address Utessa itself uses.
 */
@Component
public class ConnectReturnPage {

	private final TokenCipher cipher;
	private final PracticeAddresses addresses;
	private final ObjectMapper json = new ObjectMapper();

	public ConnectReturnPage(TokenCipher cipher, PracticeAddresses addresses) {
		this.cipher = cipher;
		this.addresses = addresses;
	}

	/** {@code mainAddress}: the provider's own frontend setting, for people who work on the main address. */
	public ResponseEntity<String> show(String title, String type, boolean ok, String message, String state, String mainAddress) {
		String home = addresses.of(practiceIn(state));
		Set<String> targets = new LinkedHashSet<>();
		targets.add(mainAddress);
		targets.add(home);
		String page = """
				<!doctype html><html><head><meta charset="utf-8"><title>%s</title>
				<meta name="viewport" content="width=device-width,initial-scale=1"></head>
				<body style="font-family:system-ui,sans-serif;padding:32px;color:#1B1F4B">
				<h1 style="font-size:18px">%s</h1><p style="color:#555">You can close this window.</p>
				<p><a href="%s" style="color:#03767E">Back to Utessa</a></p>
				<script>
				(function(){var p=%s,to=%s,home=%s,o=null;try{o=window.opener&&!window.opener.closed?window.opener:null;}catch(e){}
				if(o){to.forEach(function(t){try{o.postMessage(p,t);}catch(e){}});}
				setTimeout(function(){window.close();if(!o){setTimeout(function(){location.replace(home);},400);}},%d);})();
				</script></body></html>
				""".formatted(HtmlUtils.htmlEscape(title), HtmlUtils.htmlEscape(message), HtmlUtils.htmlEscape(home + "/app"),
				script(Map.of("type", type, "ok", ok, "message", message)), script(targets), script(home + "/app"), ok ? 600 : 6000);
		return ResponseEntity.ok()
				.header("Cache-Control", "no-store")
				.header("Referrer-Policy", "no-referrer")
				.header("Content-Security-Policy", "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'")
				.body(page);
	}

	/** The practice in the signed state (the first id in it), or null when the state is missing or not ours. */
	private UUID practiceIn(String state) {
		String payload = cipher.verify(state);
		if (payload != null) {
			for (String part : payload.split("\\|")) {
				if (part.matches("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")) {
					return UUID.fromString(part);
				}
			}
		}
		return null;
	}

	/** JSON that is safe inside a script tag: provider error text must not be able to end the script. */
	private String script(Object value) {
		try {
			return json.writeValueAsString(value).replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026");
		} catch (JsonProcessingException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
