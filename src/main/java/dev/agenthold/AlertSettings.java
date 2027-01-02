package dev.agenthold;

import java.net.URI;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Where each tenant hears about requests that wait for a person, for example agenthold.alerts.acme.email. */
@ConfigurationProperties("agenthold")
record AlertSettings(URI url, String alertsFrom, @DefaultValue Map<String, Channels> alerts) {

	/** The Slack address is a secret: anyone who has it can post to the channel. */
	record Channels(URI slack, @DefaultValue List<String> email) {
	}

}
