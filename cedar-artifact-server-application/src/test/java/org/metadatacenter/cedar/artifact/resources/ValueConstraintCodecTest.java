package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Direct unit coverage of {@link ValueConstraintCodec}: JSON and YAML parsing/rendering,
 * malformed inputs, compact-form guards, boundary conditions, and exception translation.
 */
public class ValueConstraintCodecTest {

  private static final String FIXTURES = "value-constraints/definitions/";
  private static final String SAMPLE_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000002";

  private static String fixture(String name) throws IOException {
    try (InputStream in = ValueConstraintCodecTest.class.getClassLoader().getResourceAsStream(FIXTURES + name)) {
      Assertions.assertNotNull(in, "missing fixture " + name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static ObjectNode textJson() throws IOException {
    return (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(fixture("text.json"));
  }

  private static ValueConstraintCodec.InvalidValueConstraintException assertReadRejected(ObjectNode document) {
    ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.read(document));
    Assertions.assertNotNull(ex.getMessage());
    Assertions.assertFalse(ex.getMessage().isBlank());
    return ex;
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "datatype: xsd:duration\nminValue: -PT0.000000000000000001S\nmaxValue: P1M\ncoarsestGranularity: hour\nfinestGranularity: fractional-second",
      "datatype: xsd:boolean",
      "datatype: xsd:date\ngranularity: day",
      "datatype: xsd:time\ngranularity: minute\ntimezoneEnabled: false",
      "datatype: xsd:dateTime\ngranularity: second\ntimezoneEnabled: true",
      "datatype: xsd:time"
  })
  void scalarDefinitionsKeepExactlyTheirDeclaredRules(String rules) throws Exception {
    String yaml = "type: value-constraint\nname: Visit\ndescription: Record a visit.\n" + rules;
    ObjectNode document = ValueConstraintCodec.requestBodyToJson(yaml, true);
    Assertions.assertEquals("1.7.0", document.path("schema:schemaVersion").asText());
    JsonNode expected = JsonMapper.MAPPER.valueToTree(
        org.metadatacenter.artifacts.model.reader.ArtifactSourceParser.yaml(rules));
    JsonNode expectedJson = JsonMapper.MAPPER.valueToTree(
        org.metadatacenter.artifacts.model.reader.ArtifactSourceParser.yaml(rules.replace("fractional-second", "decimalSecond")));
    Assertions.assertEquals(expectedJson, document.path("_valueConstraints"));
    Assertions.assertEquals(document, ValueConstraintCodec.renderJson(ValueConstraintCodec.read(document)));
    for (boolean compact : List.of(false, true)) {
      String output = ValueConstraintCodec.jsonToYaml(document, compact);
      var parsed = org.metadatacenter.artifacts.model.reader.ArtifactSourceParser.yaml(output);
      expected.fields().forEachRemaining(entry ->
          Assertions.assertEquals(entry.getValue(), JsonMapper.MAPPER.valueToTree(parsed.get(entry.getKey()))));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"datatype: xsd:date\ngranularity: hour", "datatype: xsd:duration\ngranularity: day",
      "datatype: xsd:duration\nminValue: P1M\nmaxValue: P30D", "datatype: xsd:duration\nminValue: P6W",
      "datatype: xsd:duration\ncoarsestGranularity: minute\nfinestGranularity: hour",
      "datatype: xsd:duration\ntimezoneEnabled: false",
      "datatype: xsd:boolean\ndefault: false", "datatype: xsd:boolean\nrequired: true",
      "datatype: xsd:boolean\nminValue: 0", "datatype: xsd:boolean\nregex: .*",
      "datatype: xsd:boolean\ngranularity: day"})
  void incompatibleDefinitionRulesAreRefused(String rules) {
    Assertions.assertThrows(ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.requestBodyToJson("type: value-constraint\nname: Visit\n" + rules, true));
  }

  @Test
  public void jsonToYamlRejectsNonObjectDocuments() {
    List<JsonNode> nonObjects = List.of(
        JsonMapper.STRICT_MAPPER.createArrayNode(),
        NullNode.getInstance(),
        TextNode.valueOf("not an object"));

    for (JsonNode node : nonObjects) {
      for (boolean compact : List.of(false, true)) {
        ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
            ValueConstraintCodec.InvalidValueConstraintException.class,
            () -> ValueConstraintCodec.jsonToYaml(node, compact));
        Assertions.assertEquals("The stored document is not a JSON object", ex.getMessage());
        Assertions.assertNull(ex.reason());
        Assertions.assertNull(ex.path());
      }
    }

    ValueConstraintCodec.InvalidValueConstraintException nullEx = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.jsonToYaml(null, false));
    Assertions.assertEquals("The stored document is not a JSON object", nullEx.getMessage());
    Assertions.assertNull(nullEx.reason());
    Assertions.assertNull(nullEx.path());
  }

  @Test
  public void jsonToYamlAndReadFullYamlRoundTripAndProtectCallerState() throws Exception {
    ObjectNode input = textJson();
    ObjectNode snapshot = input.deepCopy();

    ValueConstraintArtifact model = ValueConstraintCodec.read(input);
    Assertions.assertEquals(snapshot, input, "read must not mutate the caller's ObjectNode");
    Assertions.assertEquals(snapshot, ValueConstraintCodec.renderJson(model));

    String fullYaml = ValueConstraintCodec.jsonToYaml(input, false);
    ValueConstraintArtifact fromFullYaml = ValueConstraintCodec.readFullYaml(fullYaml);
    Assertions.assertEquals(snapshot, ValueConstraintCodec.renderJson(fromFullYaml));

    String compactYaml = ValueConstraintCodec.jsonToYaml(input, true);
    ValueConstraintCodec.InvalidValueConstraintException compactRefusal = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.requestBodyToJson(compactYaml, true));
    Assertions.assertEquals("compactBody", compactRefusal.reason());
    Assertions.assertEquals("/id", compactRefusal.path());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "name: [unclosed",
      "- item1\n- item2\n",
      "name: a\nname: b\n",
      "",
      "   "
  })
  public void readFullYamlRejectsUnparseableYaml(String yaml) {
    ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.readFullYaml(yaml));
    Assertions.assertNotNull(ex.getMessage());
    Assertions.assertTrue(ex.getMessage().startsWith("The YAML rendering can not be parsed: "), ex.getMessage());
    Assertions.assertNull(ex.reason());
    Assertions.assertNull(ex.path());
  }

  @Test
  public void readFullYamlRejectsMinimalYamlMissingModelVersion() throws Exception {
    ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.readFullYaml(fixture("text.minimal.yaml")));
    Assertions.assertNotNull(ex.getMessage());
    Assertions.assertFalse(ex.getMessage().isBlank());
  }

  @ParameterizedTest
  @ValueSource(strings = {"{not json", "[]", "\"scalar\"", ""})
  public void requestBodyToJsonRejectsMalformedJson(String body) {
    ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.requestBodyToJson(body, false));
    Assertions.assertEquals("malformedJson", ex.reason());
    Assertions.assertNull(ex.path());
    Assertions.assertTrue(ex.getMessage().startsWith("The request body is not a single JSON object: "), ex.getMessage());
  }

  @ParameterizedTest
  @ValueSource(strings = {"name: [unclosed", "- not-a-mapping\n", "name: a\nname: b\n", ""})
  public void requestBodyToJsonRejectsMalformedYaml(String body) {
    ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.requestBodyToJson(body, true));
    Assertions.assertEquals("malformedYaml", ex.reason());
    Assertions.assertNull(ex.path());
    Assertions.assertTrue(ex.getMessage().startsWith("The request body is not a single YAML mapping: "), ex.getMessage());
  }

  @Test
  public void requestBodyToJsonDistinguishesCompactMinimalAndFullYaml() throws Exception {
    ValueConstraintCodec.InvalidValueConstraintException compactEx = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.requestBodyToJson(fixture("text.compact.yaml"), true));
    Assertions.assertEquals("compactBody", compactEx.reason());
    Assertions.assertEquals("/id", compactEx.path());

    // Including a system-recorded key exits the compact-form guard and delegates to the full YAML reader.
    String compactWithStatus = fixture("text.compact.yaml") + "status: published\n";
    ValueConstraintCodec.InvalidValueConstraintException fullReaderEx = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.requestBodyToJson(compactWithStatus, true));
    Assertions.assertNotEquals("compactBody", fullReaderEx.reason());

    ObjectNode fromFull = ValueConstraintCodec.requestBodyToJson(fixture("text.yaml"), true);
    Assertions.assertEquals(textJson(), ValueConstraintCodec.renderJson(ValueConstraintCodec.read(fromFull)));

    for (String minimalFixture : List.of("text.minimal.yaml", "numeric.minimal.yaml", "branch.minimal.yaml")) {
      ObjectNode fromMinimal = ValueConstraintCodec.requestBodyToJson(fixture(minimalFixture), true);
      Assertions.assertTrue(fromMinimal.has("schema:name"), minimalFixture);
      Assertions.assertTrue(fromMinimal.has("_valueConstraints"), minimalFixture);
    }
  }

  @Test
  public void readRejectsNullDocumentViaRuntimeExceptionGuard() {
    ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
        ValueConstraintCodec.InvalidValueConstraintException.class,
        () -> ValueConstraintCodec.read(null));
    Assertions.assertNotNull(ex.getMessage());
    Assertions.assertNull(ex.reason());
    Assertions.assertNull(ex.path());
  }

  @Test
  public void readRejectsMalformedTopLevelAndNestedJsonFields() throws Exception {
    assertReadRejected(JsonMapper.STRICT_MAPPER.createObjectNode());

    ObjectNode wrongNameType = textJson();
    wrongNameType.put("schema:name", 123);
    assertReadRejected(wrongNameType);

    ObjectNode wrongType = textJson();
    wrongType.put("@type", "https://schema.metadatacenter.org/core/TemplateField");
    assertReadRejected(wrongType);

    ObjectNode wrongContextType = textJson();
    wrongContextType.put("@context", "not-an-object");
    assertReadRejected(wrongContextType);

    ObjectNode invalidVersion = textJson();
    invalidVersion.put("pav:version", "not-a-version");
    assertReadRejected(invalidVersion);

    ObjectNode invalidStatus = textJson();
    invalidStatus.put("bibo:status", "bibo:unknown");
    assertReadRejected(invalidStatus);

    ObjectNode invalidCreatedOn = textJson();
    invalidCreatedOn.put("pav:createdOn", "not-a-timestamp");
    assertReadRejected(invalidCreatedOn);

    ObjectNode invalidCreatedBy = textJson();
    invalidCreatedBy.put("pav:createdBy", "not a valid uri");
    assertReadRejected(invalidCreatedBy);

    ObjectNode nonObjectConstraints = textJson();
    nonObjectConstraints.put("_valueConstraints", "not-an-object");
    assertReadRejected(nonObjectConstraints);

    ObjectNode wrongMinLengthType = textJson();
    ((ObjectNode) wrongMinLengthType.get("_valueConstraints")).put("minLength", "six");
    assertReadRejected(wrongMinLengthType);

    ObjectNode branchJson = ValueConstraintCodec.requestBodyToJson(fixture("branch.minimal.yaml"), true);
    branchJson.put("@id", SAMPLE_ID);
    branchJson.put("pav:version", "0.0.1");
    branchJson.put("bibo:status", "bibo:draft");
    Assertions.assertNotNull(ValueConstraintCodec.read(branchJson));

    ObjectNode badBranchVersion = branchJson.deepCopy();
    ((ObjectNode) badBranchVersion.at("/_valueConstraints/values/0")).put("version", "not-an-object");
    assertReadRejected(badBranchVersion);

    ObjectNode badBranchVersionId = branchJson.deepCopy();
    ((ObjectNode) badBranchVersionId.at("/_valueConstraints/values/0/version")).put("id", 123);
    assertReadRejected(badBranchVersionId);
  }

  @Test
  public void requestBodyToJsonRejectsMalformedYamlFieldsAndTypes() throws Exception {
    List<String> invalidYamls = List.of(
        fixture("text.minimal.yaml").replace("name: Specimen identifier", "name:\n  - a\n  - b"),
        fixture("text.minimal.yaml").replace("minLength: 6", "minLength: \"six\""),
        fixture("text.yaml").replace("status: published", "status: bogus"),
        fixture("text.yaml").replace("version: 1.2.2", "version: not-a-version"),
        fixture("text.yaml") + "createdOn: not-a-timestamp\n",
        fixture("numeric.minimal.yaml").replace("minValue: 0", "minValue: \"zero\""),
        fixture("numeric.minimal.yaml").replace("decimalPlaces: 1", "decimalPlaces: \"one\""),
        fixture("branch.minimal.yaml").replace("termMaxDepth: 0", "termMaxDepth: \"deep\""),
        fixture("branch.minimal.yaml").replaceAll("(?s)values:.*$", "values: not-a-list\n"));

    for (String yaml : invalidYamls) {
      ValueConstraintCodec.InvalidValueConstraintException ex = Assertions.assertThrows(
          ValueConstraintCodec.InvalidValueConstraintException.class,
          () -> ValueConstraintCodec.requestBodyToJson(yaml, true),
          "expected YAML to be rejected:\n" + yaml);
      Assertions.assertNotNull(ex.getMessage());
      Assertions.assertFalse(ex.getMessage().isBlank());
    }
  }
}
