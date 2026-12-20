package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.model.trimmer.JsonLdDocument;
import org.metadatacenter.util.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

/** The JSON and N-Quads renderings used by TemplateInstancesResource, with a local context. */
class BooleanExportTest {
  private static JsonNode instance() throws Exception {
    return JsonMapper.STRICT_MAPPER.readTree("""
        {
          "@context": {
            "xsd": "http://www.w3.org/2001/XMLSchema#",
            "Frozen": "https://example.org/frozen",
            "Thawed": "https://example.org/thawed",
            "Unknown": "https://example.org/unknown",
            "Note": "https://example.org/note"
          },
          "@id": "https://example.org/sample",
          "Frozen": {"@type":"xsd:boolean","@value":false},
          "Thawed": {"@type":"xsd:boolean","@value":true},
          "Unknown": {"@type":"xsd:boolean","@value":null},
          "Note": {"@value":"false"}
        }
        """);
  }

  @Test
  void plainJsonPreservesNativeTypesAndExplicitBlank() throws Exception {
    JsonNode source = instance();
    JsonNode plain = new JsonLdDocument(source).asJson();
    assertEquals(BooleanNode.FALSE, plain.path("Frozen"));
    assertEquals(BooleanNode.TRUE, plain.path("Thawed"));
    assertTrue(plain.path("Unknown").isNull(), plain::toString);
    assertEquals("false", plain.path("Note").textValue());
    assertEquals(instance(), source);
  }

  @Test
  void onlyAnsweredBooleansAssertFacts() throws Exception {
    String nquads = new JsonLdDocument(instance()).asRdf();
    String type = "^^<http://www.w3.org/2001/XMLSchema#boolean>";
    assertTrue(nquads.contains("<https://example.org/frozen> \"false\"" + type), nquads);
    assertTrue(nquads.contains("<https://example.org/thawed> \"true\"" + type), nquads);
    assertFalse(nquads.contains("<https://example.org/unknown>"), nquads);
    assertEquals(2, nquads.lines().filter(line -> line.contains(type)).count(), nquads);
  }
}
