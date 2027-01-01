package org.metadatacenter.cedar.artifact.resources.rest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.json.JsonMapper;
import java.util.List;
import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;
import static org.junit.jupiter.api.Assertions.*;

/** Both validation forms examine the same document against a template present in the embedded store. */
class InstanceValidationWrapperTest extends AbstractRestTest {
  @Test
  void requiredBooleanDistinguishesNoFromIncompleteAndMalformed() throws Exception {
    JsonNode template = create(CedarResourceType.TEMPLATE, """
        type: template
        name: Storage
        children:
          - key: Frozen
            type: boolean-field
            name: Frozen
            datatype: xsd:boolean
            configuration:
              required: true
        """);
    ObjectNode instance = (ObjectNode) create(CedarResourceType.INSTANCE, """
        type: instance
        name: Specimen
        isBasedOn: %s
        children:
          Frozen:
            datatype: xsd:boolean
            value: false
        """.formatted(template.path("@id").textValue()));
    ObjectNode answer = (ObjectNode) instance.path("Frozen");
    assertEquals(JsonMapper.STRICT_MAPPER.readTree("false"), answer.path("@value"));
    for (String type : List.of("xsd:boolean", "http://www.w3.org/2001/XMLSchema#boolean")) {
      answer.put("@type", type);
      for (boolean value : List.of(false, true)) {
        answer.put("@value", value);
        assertParity(template, instance, true);
        assertEquals(JsonMapper.STRICT_MAPPER.readTree("true"), report(instance).path("isValid"));
      }
    }
    answer.put("@type", "xsd:boolean").putNull("@value");
    assertParity(template, instance, true);
    JsonNode blank = report(instance);
    assertEquals(JsonMapper.STRICT_MAPPER.readTree("false"), blank.path("isValid"));
    assertTrue(blank.path("findings").findValuesAsText("code").contains("required"), blank::toString);
    answer.put("@value", "false");
    assertParity(template, instance, false);
    answer.put("@value", false).putArray("@type").add("xsd:boolean").add("xsd:string");
    assertParity(template, instance, false);
    instance.remove("Frozen");
    assertParity(template, instance, false);
  }

  @ParameterizedTest
  @ValueSource(strings = {"instance", "schema", "instance,schema"})
  void legalFieldNamesDoNotBecomeRequestWrappers(String names) throws Exception {
    List<String> fields = List.of(names.split(","));
    // Attribute-value fields can also carry the ordinary top-level key schema.
    StringBuilder templateYaml = new StringBuilder("type: template\nname: Wrapper parity\nchildren:\n");
    for (String field : fields) {
      if (field.equals("schema")) templateYaml.append("  - key: Extra\n    type: attribute-value-field\n    name: Extra\n");
      else templateYaml.append("  - key: ").append(field)
          .append("\n    type: text-field\n    name: ").append(field).append("\n");
    }
    JsonNode template = create(CedarResourceType.TEMPLATE, templateYaml.toString());
    StringBuilder instanceYaml = new StringBuilder("type: instance\nname: Wrapper answers\nisBasedOn: ")
        .append(template.path("@id").asText()).append("\n");
    if (fields.contains("instance")) instanceYaml.append("children:\n");
    for (String field : fields) if (!field.equals("schema")) instanceYaml.append("  ").append(field).append(":\n    value: answer\n");
    if (fields.contains("schema")) instanceYaml.append("attributeGroups:\n  Extra:\n    schema:\n")
        .append("      value: answer\n      propertyIri: http://schema.org/\n");
    ObjectNode instance = (ObjectNode) create(CedarResourceType.INSTANCE, instanceYaml.toString());
    assertParity(template, instance, true);
    for (boolean nullSchema : List.of(false, true)) {
      ObjectNode referenceWrapper = JsonMapper.STRICT_MAPPER.createObjectNode();
      referenceWrapper.set("instance", instance);
      if (nullSchema) referenceWrapper.putNull("schema");
      assertEquals(report(instance), report(referenceWrapper));
    }
    ObjectNode missingContext = instance.deepCopy();
    missingContext.remove("@context");
    assertParity(template, missingContext, false);
    ObjectNode invalid = instance.deepCopy();
    ((ObjectNode) invalid.path(fields.get(0))).set("@value", JsonMapper.STRICT_MAPPER.createObjectNode().put("bad", true));
    assertParity(template, invalid, false);
    ObjectNode unknownTemplate = instance.deepCopy();
    unknownTemplate.put("schema:isBasedOn", "https://repo.metadatacenter.org/templates/00000000-0000-0000-0000-000000000000");
    try (Response response = validate(unknownTemplate)) {
      assertEquals(400, response.getStatus());
      assertTrue(response.readEntity(String.class).contains("can not be found"));
    }
    ObjectNode missingReference = instance.deepCopy();
    missingReference.remove("schema:isBasedOn");
    try (Response response = validate(missingReference)) {
      assertEquals(400, response.getStatus());
      assertTrue(response.readEntity(String.class).contains("schema:isBasedOn"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"schema", "instance,schema", "schemaValue,pavilion,rdfsValue"})
  void declaredPrefixNamedFieldsCanBeStoredAndValidatedInBothForms(String names) throws Exception {
    List<String> fields = List.of(names.split(","));
    StringBuilder yaml = new StringBuilder("type: template\nname: Declared field names\nchildren:\n");
    for (String field : fields) {
      yaml.append("  - key: ").append(field).append("\n    type: text-field\n    name: ").append(field).append("\n");
    }
    JsonNode template = create(CedarResourceType.TEMPLATE, yaml.toString());
    StringBuilder answers = new StringBuilder("type: instance\nname: Declared answers\nisBasedOn: ")
        .append(template.path("@id").asText()).append("\nchildren:\n");
    for (String field : fields) answers.append("  ").append(field).append(":\n    value: answer\n");
    ObjectNode instance = (ObjectNode) create(CedarResourceType.INSTANCE, answers.toString());
    for (String field : fields) assertEquals("answer", instance.path(field).path("@value").asText());
    assertParity(template, instance, true);
    ObjectNode invalid = instance.deepCopy();
    ((ObjectNode) invalid.path(fields.get(0))).set("@value", JsonMapper.STRICT_MAPPER.createObjectNode().put("bad", true));
    assertParity(template, invalid, false);
    if (fields.contains("schema")) {
      assertEquals("http://schema.org/", instance.path("@context").path("schema").asText());
      assertEquals("http://schema.org/", template.at("/properties/@context/properties/schema/enum/0").asText());
    }
  }

  @Test
  void malformedCompositeRequestsHaveUsefulClientErrors() {
    for (String body : List.of("{\"schema\":{},\"instance\":null}",
        "{\"schema\":{},\"instance\":[]}", "{\"schema\":{}}")) {
      try (Response response = testClient.target(baseTestUrl + "/artifact-validations/instance").request()
          .header(AUTHORIZATION, authHeaderTestUser1).post(Entity.json(body))) {
        String error = response.readEntity(String.class);
        assertEquals(400, response.getStatus(), error);
        assertTrue(error.contains("instance"), error);
      }
    }
  }

  private void assertParity(JsonNode template, JsonNode instance, boolean canSave) throws Exception {
    ObjectNode wrapper = JsonMapper.STRICT_MAPPER.createObjectNode();
    wrapper.set("schema", template);
    wrapper.set("instance", instance);
    JsonNode composite = report(wrapper);
    assertEquals(canSave, composite.path("canSave").asBoolean(), composite.toString());
    JsonNode direct = report(instance);
    assertEquals(canSave, direct.path("canSave").asBoolean(), direct.toString());
    assertEquals(direct, composite, "raw and composite forms must validate exactly the same document");
  }

  private JsonNode report(JsonNode document) throws Exception {
    try (Response response = validate(document)) {
      String body = response.readEntity(String.class);
      assertEquals(200, response.getStatus(), body);
      return JsonMapper.STRICT_MAPPER.readTree(body);
    }
  }

  private Response validate(JsonNode document) {
    return testClient.target(baseTestUrl + "/artifact-validations/instance").request()
        .header(AUTHORIZATION, authHeaderTestUser1).post(Entity.json(document));
  }

  private JsonNode create(CedarResourceType type, String yaml) throws Exception {
    try (Response response = testClient.target(baseTestUrl + "/" + type.getPrefix()).request()
        .header(AUTHORIZATION, authHeaderTestUser1).post(Entity.entity(yaml, "application/yaml"))) {
      String body = response.readEntity(String.class);
      assertEquals(201, response.getStatus(), body);
      JsonNode document = JsonMapper.STRICT_MAPPER.readTree(body);
      createdResources.put(document.path("@id").asText(), type);
      return document;
    }
  }
}
