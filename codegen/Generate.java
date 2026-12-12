import com.digitalpetri.opcua.uanodeset.codegen.PackageMap;
import com.digitalpetri.opcua.uanodeset.codegen.model.server.ServerObjectNodeGenerator;
import com.digitalpetri.opcua.uanodeset.codegen.model.server.ServerObjectTypeGenerator;
import com.digitalpetri.opcua.uanodeset.codegen.model.server.ServerVariableNodeGenerator;
import com.digitalpetri.opcua.uanodeset.codegen.model.server.ServerVariableTypeGenerator;
import com.digitalpetri.opcua.uanodeset.codegen.stack.NodeIdGenerator;
import com.digitalpetri.opcua.uanodeset.codegen.stack.types.DataTypeGenerator;
import com.digitalpetri.opcua.uanodeset.parser.UANodeSetParser;
import com.palantir.javapoet.JavaFile;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.opcfoundation.ua.UAInstance;
import org.opcfoundation.ua.UANode;
import org.opcfoundation.ua.UANodeSet;

/** Adapts the companion NodeSet to the pinned opc-ua-codegen2 generators. */
public final class Generate {
  private static final String URI = "http://opcfoundation.org/UA/MTConnect/v2/";
  private static final String ROOT = "com.kevinherron.opcua.mtconnect";
  private static final String MODEL = ROOT + ".model";

  public static void main(String[] args) throws Exception {
    UANodeSet model;
    try (var xml = Files.newInputStream(Path.of(args[0]))) {
      model = UANodeSetParser.parse(xml);
    }
    if (!model.getNamespaceUris().getUri().equals(List.of(URI))) {
      throw new IllegalArgumentException("Expected the sole model namespace " + URI);
    }

    // Extract identifiers before the generators merge namespace zero into the model.
    var files = new ArrayList<JavaFile>();
    var ids = new NodeIdGenerator(URI, ROOT, "MtConnectNodeIds");
    files.addAll(ids.generate(declarations(model)));

    var packages = PackageMap.create(URI, MODEL, MODEL + ".client", MODEL + ".server");
    files.addAll(new DataTypeGenerator(model, packages).generateStrict(URI));
    files.addAll(new ServerObjectNodeGenerator(model, packages).generate(URI));
    files.addAll(new ServerObjectTypeGenerator(model, packages).generate(URI));
    files.addAll(new ServerVariableNodeGenerator(model, packages).generate(URI));
    files.addAll(new ServerVariableTypeGenerator(model, packages).generate(URI));

    // The static codecs are registered directly. Skip the legacy BSD initializer.
    files.removeIf(file -> file.typeSpec().name().equals("BinaryDataTypeDictionaryInitializer"));
    for (var file : files) {
      file.writeTo(Path.of(args[1]));
    }
  }

  /** Build the generator's CSV in memory from the same document the server loads. */
  private static ByteArrayInputStream declarations(UANodeSet model) {
    var nodes =
        model.getUAObjectOrUAVariableOrUAMethod().stream()
            .collect(Collectors.toMap(UANode::getNodeId, node -> node));
    var declarations = new TreeMap<String, String>();
    for (UANode node : nodes.values()) {
      if (!node.getNodeId().matches("ns=1;i=[0-9]+")) {
        throw new IllegalArgumentException(
            "Expected a numeric MTConnect NodeId: " + node.getNodeId());
      }

      String path = path(nodes, node);
      if (path == null) continue;

      String kind = node.getClass().getSimpleName().substring(2);
      String numericId = node.getNodeId().substring("ns=1;i=".length());
      if (declarations.put(path, path + "," + numericId + "," + kind + "\n") != null) {
        throw new IllegalStateException("Duplicate declaration " + path);
      }
    }
    String csv = String.join("", declarations.values());
    return new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8));
  }

  private static String path(Map<String, UANode> nodes, UANode node) {
    String name = node.getBrowseName().replaceFirst("^1:", "");
    if (!(node instanceof UAInstance instance)) return name;
    if (instance.getParentNodeId() != null) {
      String parent = path(nodes, nodes.get(instance.getParentNodeId()));
      return parent == null ? null : parent + "_" + name;
    }
    // Keep the original dictionary constant names, distinguishing the two identically
    // named dictionaries by their namespace-zero parents.
    if ("Opc.Ua.MTConnect".equals(name)) {
      for (var ref : node.getReferences().getReference()) {
        if (!ref.isIsForward() && "i=93".equals(ref.getValue())) return name + "_Binary_";
        if (!ref.isIsForward() && "i=92".equals(ref.getValue())) return name + "_XML_";
      }
    }
    // Encoding objects and namespace metadata have no declaration path.
    return null;
  }
}
