package com.kevinherron.ignition.mtconnect;

import static com.inductiveautomation.ignition.common.model.ApplicationScope.GATEWAY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.inductiveautomation.ignition.common.modules.ModuleInfo.JarInfo;
import com.inductiveautomation.ignition.common.modules.ModuleInfo.ModuleDependency;
import com.inductiveautomation.ignition.common.modules.ModuleInfoParser;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class ModuleIT {

  @Test
  void gatewayCanParseDescriptorAndFindHookWithoutBundlingHostLibraries() throws Exception {
    var module = Path.of("target", "MTConnect-Driver-unsigned.modl");
    try (var archive = FileSystems.newFileSystem(module);
        var xml = Files.newInputStream(archive.getPath("/module.xml"))) {
      var descriptor = ModuleInfoParser.fromXML(xml);
      assertEquals("com.kevinherron.mtconnect-driver", descriptor.getId());
      assertNotNull(descriptor.getVersion());
      assertNotNull(descriptor.getRequiredIgnitionVersion());
      assertEquals(
          List.of("com.inductiveautomation.opcua"),
          descriptor.getDependencies(GATEWAY).stream().map(ModuleDependency::getModuleId).toList());
      assertEquals(Set.of(GATEWAY), descriptor.getHooks().keySet());

      var jars = descriptor.getJars();
      assertTrue(jars.stream().allMatch(jar -> jar.getScope() == GATEWAY));
      var paths = jars.stream().map(JarInfo::getPath).collect(Collectors.toSet());
      try (var files = Files.list(archive.getPath("/"))) {
        assertEquals(
            paths,
            files
                .map(path -> path.getFileName().toString())
                .filter(name -> name.endsWith(".jar"))
                .collect(Collectors.toSet()));
      }
      assertEquals(
          Set.of(
              "mtconnect-client",
              "mtconnect-opc-ua",
              "mtconnect-core",
              "mtconnect-ignition-gateway",
              "uanodeset-core",
              "uanodeset-namespace"),
          paths.stream().map(name -> name.replaceFirst("-\\d.*", "")).collect(Collectors.toSet()));

      String gateway =
          paths.stream()
              .filter(name -> name.startsWith("mtconnect-ignition-gateway-"))
              .findFirst()
              .orElseThrow();
      String hook = descriptor.getHooks().get(GATEWAY).replace('.', '/') + ".class";
      try (var jar = FileSystems.newFileSystem(archive.getPath(gateway))) {
        assertTrue(Files.isRegularFile(jar.getPath(hook)), hook);
        for (String file : Set.of("LICENSE", "NOTICE")) {
          assertEquals(
              Files.readString(Path.of("..", "..", file)),
              Files.readString(jar.getPath("/META-INF", file)));
        }
      }
    }
  }
}
