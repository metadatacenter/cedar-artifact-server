package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenApiContractTest {

  private static final String SCHEMA_ARTIFACT = "#/components/schemas/SchemaArtifactDocument";
  private static final String INSTANCE_ARTIFACT = "#/components/schemas/InstanceArtifactDocument";
  private static final String VALUE_CONSTRAINT = "#/components/schemas/ValueConstraintDocument";
  private static final String CEDAR_ERROR = "#/components/schemas/CedarError";

  @Test
  void artifactRoutesPublishTheSchemaSharedWithTheOtherArtifactServices() throws IOException {
    JsonNode spec = readSpec();
    for (String path : new String[]{"/templates", "/template-elements", "/template-fields"}) {
      assertArtifactRoutes(spec, path, SCHEMA_ARTIFACT);
    }
    assertArtifactRoutes(spec, "/template-instances", INSTANCE_ARTIFACT);
  }

  /**
   * A value constraint has a schema of its own: its type IRI and versioning keys, its rules under
   * {@code _valueConstraints}, and none of a schema artifact's JSON Schema keys. Every value-constraint route
   * publishes it in every representation.
   */
  @Test
  void valueConstraintRoutesPublishTheValueConstraintSchema() throws IOException {
    JsonNode spec = readSpec();
    assertArtifactRoutes(spec, "/value-constraints", VALUE_CONSTRAINT);
    JsonNode document = spec.at("/components/schemas/ValueConstraintDocument");
    assertTrue(document.path("additionalProperties").asBoolean(), "a value constraint stays open");
    assertEquals("[\"https://schema.metadatacenter.org/core/ValueConstraint\"]",
        document.at("/properties/@type/enum").toString());
    for (String key : new String[]{"@id", "@context", "schema:name", "pav:version", "bibo:status",
        "pav:previousVersion", "pav:derivedFrom", "schema:identifier", "_valueConstraints", "_annotations"}) {
      assertTrue(document.path("properties").has(key), "ValueConstraintDocument documents " + key);
    }
    for (String key : new String[]{"$schema", "properties", "required", "_ui"}) {
      assertFalse(document.path("properties").has(key), "a value constraint has no " + key);
    }
    assertFalse(document.has("required"), "no key is required of every value constraint body");
    assertEquals(VALUE_CONSTRAINT, spec.path("paths").path("/artifact-validations/value-constraint").path("post")
        .path("requestBody").path("content").path("application/json").path("schema").path("$ref").asText());
  }

  @Test
  void theArtifactSchemasStayOpenAndCarryTheModelKeys() throws IOException {
    JsonNode spec = readSpec();
    for (String name : new String[]{"ArtifactDocument", "SchemaArtifactDocument", "InstanceArtifactDocument"}) {
      JsonNode artifact = spec.at("/components/schemas/" + name);
      assertTrue(artifact.path("additionalProperties").asBoolean(), name + " stays open");
      assertTrue(artifact.path("properties").has("@id"), name + " documents @id");
      assertTrue(artifact.path("properties").has("schema:name"), name + " documents schema:name");
    }
    JsonNode schemaArtifact = spec.at("/components/schemas/SchemaArtifactDocument");
    assertTrue(schemaArtifact.path("properties").path("bibo:status").path("enum").isArray(),
        "a schema artifact publishes its publication statuses");
    assertTrue(schemaArtifact.path("properties").has("_ui"), "a schema artifact documents its UI directives");
    assertTrue(spec.at("/components/schemas/InstanceArtifactDocument").path("properties")
        .has("schema:isBasedOn"), "an instance documents the template it is based on");
  }

  @Test
  void validationReportsAndTheirRequestsAreDescribed() throws IOException {
    JsonNode spec = readSpec();
    JsonNode validate = spec.path("paths").path("/artifact-validations/{resource_type}").path("post");
    assertEquals("#/components/schemas/ValidationTarget",
        validate.path("requestBody").path("content").path("application/json").path("schema").path("$ref").asText());
    assertEquals("#/components/schemas/ArtifactDocument",
        validate.path("requestBody").path("content").path("application/x-yaml").path("schema").path("$ref").asText(),
        "a YAML body is read as the artifact itself");
    assertEquals("#/components/schemas/ValidationReport",
        validate.path("responses").path("200").path("content").path("application/json").path("schema").path("$ref").asText());

    JsonNode report = spec.at("/components/schemas/ValidationReport");
    assertTrue(report.path("properties").has("validates"),
        "the documented key is the one Jackson writes, which the interface's getter does not name");
    assertEquals("[\"true\",\"false\"]",
        report.path("properties").path("validates").path("enum").toString().replace(" ", ""));
    assertTrue(report.path("properties").path("errors").path("items").path("$ref").asText().endsWith("ErrorItem"));
    assertTrue(report.path("properties").path("warnings").path("items").path("$ref").asText().endsWith("WarningItem"));
  }

  @Test
  void conditionalWritePublishesTheCommonErrorSchema() throws IOException {
    JsonNode spec = readSpec();
    JsonNode response = spec.path("paths").path("/template-elements/{id}").path("put")
        .path("responses").path("412").path("content").path("application/json").path("schema");
    assertEquals(CEDAR_ERROR, response.path("$ref").asText());

    JsonNode error = spec.at("/components/schemas/CedarError");
    assertEquals("object", error.path("type").asText());
    assertTrue(error.path("required").toString().contains("status"));
    assertTrue(error.path("required").toString().contains("statusCode"));
    assertTrue(error.path("properties").path("errorKey").path("enum").isArray());
    assertTrue(error.path("properties").path("errorKey").path("enum").size() > 100);
    // The envelope carries only its declared fields: nothing emits an undeclared one.
    assertFalse(error.path("additionalProperties").asBoolean());
  }

  /**
   * Every representation the route negotiates carries the same schema: JSON and YAML are two
   * serializations of one artifact, so a client generated from either describes the same document.
   */
  @Test
  void everyTypedIdentifierPublishesTheFormsTheServerResolves() throws IOException {
    JsonNode spec = readSpec();
    for (String path : new String[]{"/templates/{id}", "/template-elements/{id}", "/template-fields/{id}",
        "/template-instances/{id}"}) {
      for (String method : new String[]{"get", "put", "delete"}) {
        JsonNode id = pathParameter(spec.path("paths").path(path).path(method), "id");
        assertEquals(ArtifactApiDocs.ID_PATTERN, id.path("schema").path("pattern").asText(), method + " " + path);
      }
    }
    Pattern pattern = Pattern.compile(ArtifactApiDocs.ID_PATTERN);
    for (String accepted : new String[]{"8b6b4c9e-8d6f-4e2a-9b1c-2f0e5d3a7c41",
        "https://repo.metadatacenter.org/templates/8b6b4c9e-8d6f-4e2a-9b1c-2f0e5d3a7c41",
        "http://repo.metadatacenter.orgx/template-instances/8B6B4C9E-8D6F-4E2A-9B1C-2F0E5D3A7C41"}) {
      assertTrue(pattern.matcher(accepted).matches(), accepted);
    }
    // Jetty answers a control character in the path with 400 before the request reaches a resource.
    for (String refused : new String[]{"0", "", "templates", "ftp://example.org/x", "https://", "\u007f\u00a2",
        "https://example.org/\u0007", "8b6b4c9e-8d6f-4e2a-9b1c-2f0e5d3a7c4"}) {
      assertFalse(pattern.matcher(refused).matches(), refused);
    }
  }

  @Test
  void schemaArtifactsOfferOnlyTheRepresentationsTheyCanServe() throws IOException {
    JsonNode spec = readSpec();
    for (String path : new String[]{"/templates/{id}", "/template-elements/{id}", "/template-fields/{id}"}) {
      JsonNode format = queryParameter(spec.path("paths").path(path).path("get"), "format");
      assertEquals(List.of("jsonld", "json", "yaml"), enumValues(format), path);
    }
    JsonNode instanceFormat = queryParameter(spec.path("paths").path("/template-instances/{id}").path("get"), "format");
    assertTrue(enumValues(instanceFormat).contains("rdf-nquad"), "an instance can be read as RDF N-Quads");
  }

  private static JsonNode pathParameter(JsonNode operation, String name) {
    return parameter(operation, "path", name);
  }

  private static JsonNode queryParameter(JsonNode operation, String name) {
    return parameter(operation, "query", name);
  }

  private static JsonNode parameter(JsonNode operation, String in, String name) {
    for (JsonNode parameter : operation.path("parameters")) {
      if (in.equals(parameter.path("in").asText()) && name.equals(parameter.path("name").asText())) {
        return parameter;
      }
    }
    throw new AssertionError("no " + in + " parameter " + name);
  }

  private static List<String> enumValues(JsonNode parameter) {
    List<String> values = new ArrayList<>();
    parameter.path("schema").path("enum").forEach(value -> values.add(value.asText()));
    return values;
  }

  private static void assertArtifactRoutes(JsonNode spec, String path, String schemaRef) {
    // The listing is a page in the body paging envelope, whose artifacts carry the same schema.
    String listingRef = spec.path("paths").path(path).path("get").path("responses").path("200")
        .path("content").path("application/json").path("schema").path("$ref").asText();
    JsonNode page = spec.at(listingRef.replace("#", ""));
    assertEquals("array", page.path("properties").path("artifacts").path("type").asText(), path);
    assertEquals(schemaRef, page.path("properties").path("artifacts").path("items").path("$ref").asText(), path);
    assertTrue(page.path("properties").has("totalCount"), path);
    assertTrue(page.path("properties").has("paging"), path);

    JsonNode created = spec.path("paths").path(path).path("post");
    assertRepresentations(created.path("requestBody"), schemaRef, "POST " + path + " request body");
    assertRepresentations(created.path("responses").path("201"), schemaRef, "POST " + path + " 201");

    String item = path + "/{id}";
    assertRepresentations(spec.path("paths").path(item).path("get").path("responses").path("200"),
        schemaRef, "GET " + item + " 200");
    JsonNode replaced = spec.path("paths").path(item).path("put");
    assertRepresentations(replaced.path("requestBody"), schemaRef, "PUT " + item + " request body");
    assertRepresentations(replaced.path("responses").path("200"), schemaRef, "PUT " + item + " 200");
    assertRepresentations(replaced.path("responses").path("201"), schemaRef, "PUT " + item + " 201");
  }

  private static void assertRepresentations(JsonNode payload, String schemaRef, String coordinate) {
    for (String mediaType : new String[]{"application/json", "application/x-yaml", "application/yaml"}) {
      assertEquals(schemaRef, payload.path("content").path(mediaType).path("schema").path("$ref").asText(),
          coordinate + " (" + mediaType + ")");
    }
  }

  private static JsonNode readSpec() throws IOException {
    try (InputStream input = readSpecStream()) {
      assertNotNull(input, "generated OpenAPI document");
      return JsonMapper.STRICT_MAPPER.readTree(input);
    }
  }

  private static InputStream readSpecStream() {
    return OpenApiContractTest.class.getResourceAsStream("/assets/swagger-api/swagger.json");
  }
}
