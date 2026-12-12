package com.kevinherron.ignition.mtconnect;

import static org.junit.jupiter.api.Assertions.*;

import com.inductiveautomation.ignition.gateway.config.ExtensionPoint.ComponentType;
import com.inductiveautomation.ignition.gateway.config.ValidationErrors.FieldValidationErrors;
import com.inductiveautomation.ignition.gateway.secrets.SecretConfig;
import com.inductiveautomation.ignition.gateway.web.nav.ExtensionPointResourceForm;
import com.kevinherron.mtconnect.core.AgentConfiguration;
import com.kevinherron.mtconnect.core.MtConnectRuntime;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class MtConnectDeviceConfigTest {
  private final MtConnectDeviceExtensionPoint extension =
      new MtConnectDeviceExtensionPoint(new MtConnectRuntime(), List::of);

  @Test
  void registersFormsAndMapsDefaults() {
    for (var type : ComponentType.values()) {
      assertInstanceOf(
          ExtensionPointResourceForm.class, extension.getWebUiComponent(type).orElseThrow());
    }

    var defaults = extension.defaultSettings().orElseThrow();
    assertEquals(
        new AgentConfiguration("Mill A", URI.create("http://localhost:5000/")),
        defaults.toAgent("Mill A"));
    assertTrue(extension.getSettingsValidator().orElseThrow().validate(defaults).isEmpty());
  }

  @Test
  void roundTripsTheSecretReferenceAndSamplingSettings() throws Exception {
    var config =
        new MtConnectDeviceConfig(
            "https://factory.example/agents/east",
            SecretConfig.referenced("factory", "east"),
            250,
            5000,
            4096);
    var json = extension.encode(config);
    var restored = extension.decode(json);
    assertEquals(json, extension.encode(restored));
    assertEquals("east", restored.authorization().getAsReferenced().getSecretName());
    assertEquals(1, extension.getReferenceProperties().size());
    assertEquals(
        new AgentConfiguration(
            "Mill", URI.create(config.url()), Duration.ofMillis(250), Duration.ofSeconds(5), 4096),
        restored.toAgent("Mill"));
  }

  @Test
  void rejectsInvalidPersistedSettingsBeforeStartingADevice() {
    var validator = extension.getSettingsValidator().orElseThrow();
    assertTrue(validator.validate(null).isPresent());

    var invalid = new MtConnectDeviceConfig("http://a/", null, 0, -1, 0);
    assertEquals(
        List.of("interval", "maxDocumentBytes", "timeout"),
        validator.validate(invalid).orElseThrow().fieldMessages().stream()
            .map(FieldValidationErrors::fieldName)
            .sorted()
            .toList());

    for (var config :
        List.of(
            new MtConnectDeviceConfig("http://a/?secret", null, 1, 10, 100),
            new MtConnectDeviceConfig("https://user:secret@host", null, 1, 10, 100),
            new MtConnectDeviceConfig("http://bad url/secret", null, 1, 10, 100),
            new MtConnectDeviceConfig(null, null, 1, 10, 100),
            MtConnectDeviceConfig.DEFAULT.withAuthorization(
                SecretConfig.referenced("a", "secret")))) {
      var error = validator.validate(config).orElseThrow().fieldMessages().get(0);
      assertEquals("url", error.fieldName());
      assertFalse(error.messages().toString().contains("secret"));
    }
  }
}
