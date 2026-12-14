package com.crm.crm_backend.identity.application;

import java.util.Locale;

/** Turns a browser's User-Agent into plain words, such as "Windows" and "Chrome". */
final class Devices {

	private Devices() {
	}

	/** [device, browser]; "Unknown device" / "Unknown browser" when it can't tell. */
	static String[] describe(String ua) {
		if (ua == null || ua.isBlank()) {
			return new String[] { "Unknown device", "Unknown browser" };
		}
		String s = ua.toLowerCase(Locale.ROOT);
		String device;
		if (s.contains("iphone")) {
			device = "iPhone";
		} else if (s.contains("ipad")) {
			device = "iPad";
		} else if (s.contains("android")) {
			device = s.contains("mobile") ? "Android phone" : "Android tablet";
		} else if (s.contains("windows")) {
			device = "Windows";
		} else if (s.contains("mac os x") || s.contains("macintosh")) {
			device = "Mac";
		} else if (s.contains("cros")) {
			device = "Chromebook";
		} else if (s.contains("linux")) {
			device = "Linux";
		} else {
			device = "Unknown device";
		}
		String browser;
		if (s.contains("edg/") || s.contains("edga/") || s.contains("edgios/")) {
			browser = "Edge";
		} else if (s.contains("opr/") || s.contains("opera")) {
			browser = "Opera";
		} else if (s.contains("firefox/") || s.contains("fxios/")) {
			browser = "Firefox";
		} else if (s.contains("chrome/") || s.contains("crios/")) {
			browser = "Chrome";
		} else if (s.contains("safari/")) {
			browser = "Safari";
		} else {
			browser = "Unknown browser";
		}
		return new String[] { device, browser };
	}
}
