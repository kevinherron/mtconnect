package com.kevinherron.mtconnect.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarInputStream;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class DistributionIT {

  @Test
  void distributionIncludesOperatorGuideAndNotices() throws Exception {
    try (var archive = FileSystems.newFileSystem(Path.of("target", "mtconnect-server-dist.zip"))) {
      Path root = archive.getPath("/mtconnect-server");
      assertEquals(
          Files.readString(Path.of("..", "docs", "server.md")),
          Files.readString(root.resolve("README.md")));
      for (String file : Set.of("LICENSE", "NOTICE")) {
        assertEquals(Files.readString(Path.of("..", file)), Files.readString(root.resolve(file)));
      }
      try (var jar = FileSystems.newFileSystem(root.resolve("mtconnect-server.jar"))) {
        for (String file : Set.of("LICENSE-istack-commons.txt", "NOTICE-netty.txt")) {
          assertEquals(
              Files.readString(Path.of("src/main/resources/META-INF", file)),
              Files.readString(jar.getPath("/META-INF", file)));
        }
      }
    }
  }

  // A stale manifest after a parent BOM change once passed tests on Maven's class path but
  // left the extracted server unable to load OpcUaXmlDecoder.
  @Test
  void executableClassPathMatchesDistributedLibraries() throws Exception {
    var distribution = Path.of("target", "mtconnect-server-dist.zip");
    try (var archive = FileSystems.newFileSystem(distribution)) {
      Path root = archive.getPath("/mtconnect-server");
      try (var jar =
              new JarInputStream(Files.newInputStream(root.resolve("mtconnect-server.jar")));
          var libraries = Files.list(root.resolve("lib"))) {
        Attributes attributes = jar.getManifest().getMainAttributes();
        assertEquals(
            MtConnectServer.class.getName(), attributes.getValue(Attributes.Name.MAIN_CLASS));
        String classPath = attributes.getValue(Attributes.Name.CLASS_PATH);
        assertNotNull(classPath);

        var actual =
            libraries.map(path -> root.relativize(path).toString()).collect(Collectors.toSet());
        assertEquals(actual, Set.of(classPath.split(" ")));
      }
    }
  }
}
