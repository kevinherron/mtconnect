package com.kevinherron.ignition.mtconnect;

import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.DefaultValue;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Description;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.FormCategory;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.FormField;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Label;
import com.inductiveautomation.ignition.gateway.dataroutes.openapi.annotations.Required;
import com.inductiveautomation.ignition.gateway.secrets.SecretConfig;
import com.inductiveautomation.ignition.gateway.web.nav.FormFieldType;
import com.kevinherron.mtconnect.core.AgentConfiguration;
import java.net.URI;
import java.time.Duration;

/** Settings persisted in the Ignition device resource. Both durations are in milliseconds. */
public record MtConnectDeviceConfig(
    @FormCategory("CONNECTIVITY")
        @FormField(FormFieldType.TEXT)
        @Label("Agent URL")
        @Description(
            "HTTP(S) base URL as seen from the Gateway. Omit credentials, /probe, query and fragment.")
        @Required
        @DefaultValue("http://localhost:5000/")
        String url,
    @FormCategory("CONNECTIVITY")
        @FormField(FormFieldType.SECRET)
        @Label("Authorization")
        @Description(
            "Optional complete HTTP Authorization header, including the scheme. Requires HTTPS.")
        @DefaultValue("null")
        SecretConfig authorization,
    @FormCategory("CONNECTIVITY")
        @FormField(FormFieldType.NUMBER)
        @Label("Poll Interval (ms)")
        @Description("Delay between sample requests when caught up.")
        @Required
        @DefaultValue("1000")
        int interval,
    @FormCategory("CONNECTIVITY")
        @FormField(FormFieldType.NUMBER)
        @Label("Timeout (ms)")
        @Description(
            "Time to receive headers, including connection setup. Applies separately to the response body.")
        @Required
        @DefaultValue("15000")
        int timeout,
    @FormCategory("CONNECTIVITY")
        @FormField(FormFieldType.NUMBER)
        @Label("Maximum Document Size (bytes)")
        @Description(
            "Limit for each decompressed XML document, including probes and asset inventories.")
        @Required
        @DefaultValue("33554432")
        int maxDocumentBytes) {

  static final MtConnectDeviceConfig DEFAULT =
      new MtConnectDeviceConfig(
          "http://localhost:5000/",
          null,
          (int) AgentConfiguration.DEFAULT_INTERVAL.toMillis(),
          (int) AgentConfiguration.DEFAULT_TIMEOUT.toMillis(),
          AgentConfiguration.DEFAULT_MAX_DOCUMENT_BYTES);

  MtConnectDeviceConfig withAuthorization(SecretConfig secret) {
    return new MtConnectDeviceConfig(url, secret, interval, timeout, maxDocumentBytes);
  }

  URI endpoint() {
    return AgentConfiguration.parseUrl(url, authorization != null);
  }

  AgentConfiguration toAgent(String name) {
    return new AgentConfiguration(
        name,
        endpoint(),
        Duration.ofMillis(interval),
        Duration.ofMillis(timeout),
        maxDocumentBytes);
  }
}
