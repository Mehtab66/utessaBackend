package com.crm.crm_backend.shared.net;

import java.util.Properties;

import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mail.javamail.JavaMailSenderImpl;

/**
 * The mail server must prove who it is: its certificate is checked against the trusted roots of Java and
 * of the computer (see {@link SystemTrust}), and its name must match.
 */
@Configuration
public class MailTlsConfig {

	@Bean
	static BeanPostProcessor mailTls() {
		return new BeanPostProcessor() {
			@Override
			public Object postProcessAfterInitialization(Object bean, String name) {
				if (bean instanceof JavaMailSenderImpl mail) {
					Properties p = mail.getJavaMailProperties();
					p.remove("mail.smtp.ssl.trust");
					p.put("mail.smtp.ssl.socketFactory", SystemTrust.sslContext().getSocketFactory());
					p.put("mail.smtp.ssl.checkserveridentity", "true");
				}
				return bean;
			}
		};
	}
}
