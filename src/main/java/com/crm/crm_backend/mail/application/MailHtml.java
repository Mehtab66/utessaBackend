package com.crm.crm_backend.mail.application;

import java.util.Locale;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.safety.Cleaner;
import org.jsoup.safety.Safelist;

/**
 * Cleans an email's HTML so it can be shown like Gmail shows it: layout, tables, colours, links and pictures stay;
 * scripts, forms, frames, event handlers and javascript links are removed. The browser also shows the result in a
 * sandboxed frame with no scripts and no outside requests unless the person asks for pictures.
 */
public final class MailHtml {

	/** Longer emails are shown as plain text. */
	static final int MAX_HTML = 400_000;

	private static final String[] TAGS = { "a", "abbr", "b", "big", "blockquote", "br", "caption", "center", "cite",
			"code", "col", "colgroup", "dd", "del", "div", "dl", "dt", "em", "font", "h1", "h2", "h3", "h4", "h5", "h6",
			"hr", "i", "img", "ins", "kbd", "li", "mark", "ol", "p", "pre", "q", "s", "small", "span", "strike", "strong",
			"sub", "sup", "table", "tbody", "td", "tfoot", "th", "thead", "tr", "tt", "u", "ul", "style", "section",
			"article", "header", "footer", "main", "figure", "figcaption", "address", "time" };

	private static final String[] COMMON = { "style", "class", "id", "align", "valign", "dir", "title", "lang",
			"width", "height", "bgcolor", "background", "color", "border" };

	private static final Safelist SAFE = build();

	private MailHtml() {
	}

	private static Safelist build() {
		Safelist s = new Safelist().addTags(TAGS);
		s.addAttributes(":all", COMMON);
		s.addAttributes("a", "href", "name", "target");
		s.addAttributes("img", "src", "alt");
		s.addAttributes("table", "cellpadding", "cellspacing", "summary", "frame", "rules");
		s.addAttributes("td", "colspan", "rowspan", "nowrap", "abbr", "axis", "headers", "scope");
		s.addAttributes("th", "colspan", "rowspan", "nowrap", "abbr", "axis", "headers", "scope");
		s.addAttributes("col", "span");
		s.addAttributes("colgroup", "span");
		s.addAttributes("font", "face", "size");
		s.addAttributes("ol", "start", "type");
		s.addAttributes("ul", "type");
		s.addAttributes("blockquote", "cite", "type");
		s.addAttributes("time", "datetime");
		s.addProtocols("a", "href", "http", "https", "mailto", "tel", "#");
		s.addProtocols("img", "src", "http", "https", "cid", "data");
		s.addProtocols(":all", "background", "http", "https", "cid");
		return s;
	}

	/** The cleaned HTML, or "" when there is none (or it is too long to show). Never null. */
	public static String clean(String html) {
		if (html == null || html.isBlank() || html.length() > MAX_HTML * 2) {
			return "";
		}
		Document dirty = Jsoup.parse(html);
		// <style> blocks usually sit in <head>, which the cleaner drops: keep them at the top of the body.
		StringBuilder styles = new StringBuilder();
		for (Element st : dirty.select("head style")) {
			styles.append("<style>").append(safeCss(st.data())).append("</style>");
		}
		Document clean = new Cleaner(SAFE).clean(dirty);
		for (Element st : clean.select("style")) {
			String css = st.data();
			st.empty();
			st.appendChild(new org.jsoup.nodes.DataNode(safeCss(css)));
		}
		for (Element a : clean.select("a[href]")) {
			a.attr("target", "_blank");
			a.attr("rel", "noopener noreferrer");
		}
		for (Element el : clean.select("[style]")) {
			el.attr("style", safeCss(el.attr("style")));
		}
		clean.outputSettings().prettyPrint(false);
		String out = styles + clean.body().html();
		return out.length() > MAX_HTML ? "" : out;
	}

	/** True when the email loads pictures from the internet (shown only when the person asks). */
	public static boolean hasRemoteImages(String cleanHtml) {
		if (cleanHtml == null || cleanHtml.isEmpty()) {
			return false;
		}
		String low = cleanHtml.toLowerCase(Locale.ROOT);
		return low.contains("src=\"http") || low.contains("url(http") || low.contains("url('http") || low.contains("url(\"http")
				|| low.contains("background=\"http");
	}

	/** Removes CSS that could run code or reach outside except through url(), which the frame's rules control. */
	static String safeCss(String css) {
		if (css == null) {
			return "";
		}
		return css.replaceAll("(?i)expression\\s*\\(", "x(")
				.replaceAll("(?i)javascript:", "")
				.replaceAll("(?i)-moz-binding", "x-binding")
				.replaceAll("(?i)behavior\\s*:", "x:")
				.replaceAll("(?i)@import[^;]*;?", "");
	}
}
