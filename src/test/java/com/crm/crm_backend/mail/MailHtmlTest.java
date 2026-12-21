package com.crm.crm_backend.mail;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.crm.crm_backend.mail.application.MailHtml;

/** Email HTML keeps its look but loses anything that could run code or send data. */
class MailHtmlTest {

	@Test
	void keepsLayoutAndRemovesCode() {
		String dirty = """
				<html><head><style>.btn{color:red} @import url(http://evil.example/x.css); td{width:expression(alert(1))}</style>
				<script>alert('head')</script></head>
				<body onload="steal()">
				<table width="600" bgcolor="#ffffff" cellpadding="4"><tr><td style="color:#333;font-size:14px">Hello <b>Jane</b></td></tr></table>
				<a href="https://practice.example/book">Book</a> <a href="javascript:alert(1)">Bad</a>
				<img src="cid:logo123" alt="Logo"> <img src="https://tracker.example/p.gif" onerror="x()">
				<form action="https://evil.example"><input name="pw"></form>
				<iframe src="https://evil.example"></iframe><script>alert(2)</script>
				<div class="gmail_quote">On Monday you wrote…</div>
				</body></html>""";
		String clean = MailHtml.clean(dirty);
		assertThat(clean).contains("<table", "bgcolor=\"#ffffff\"", "style=\"color:#333;font-size:14px\"", "<b>Jane</b>",
				"href=\"https://practice.example/book\"", "target=\"_blank\"", "rel=\"noopener noreferrer\"",
				"src=\"cid:logo123\"", ".btn{color:red}", "class=\"gmail_quote\"");
		assertThat(clean.toLowerCase()).doesNotContain("<script", "alert(2)", "onload", "onerror", "javascript:", "<form",
				"<input", "<iframe", "@import", "expression(");
		assertThat(MailHtml.hasRemoteImages(clean)).isTrue();
		assertThat(MailHtml.hasRemoteImages(MailHtml.clean("<p>Hi <img src=\"cid:a\"></p>"))).isFalse();
	}

	@Test
	void emptyOrMissingHtmlGivesEmptyString() {
		assertThat(MailHtml.clean(null)).isEmpty();
		assertThat(MailHtml.clean("   ")).isEmpty();
	}
}
