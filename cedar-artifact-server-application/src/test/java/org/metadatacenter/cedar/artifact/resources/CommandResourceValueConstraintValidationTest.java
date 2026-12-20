package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.rest.AbstractRestTest;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.config.ValueConstraintFeaturesConfig;
import org.metadatacenter.constant.HttpConstants;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;

import java.io.IOException;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;

/**
 * End-to-end HTTP tests for nonpersisting validation through {@link CommandResource}:
 * internal {@code POST /artifact-validations/value-constraint} (canonical JSON only) and compatibility
 * with {@code /artifact-validations/{field,element,template}} for both 1.6.0 and bound 1.7.0 schemas.
 *
 * <p>Runs with the default deployment flags ({@code definitionWrites=true}, {@code bindingWrites=true},
 * {@code composition=true}) and verifies that no validation call persists, modifies or leaks store state. One case
 * turns composition off and restores it.
 */
public class CommandResourceValueConstraintValidationTest extends AbstractRestTest {

  private static final List<CedarResourceType> ARTIFACT_TYPES = List.of(
      CedarResourceType.VALUE_CONSTRAINT,
      CedarResourceType.FIELD,
      CedarResourceType.ELEMENT,
      CedarResourceType.TEMPLATE,
      CedarResourceType.INSTANCE);

  private MongoDatabase database;
  private MongoConfig mongoConfig;
  private ValueConstraintService<String, JsonNode> valueConstraintService;

  @BeforeAll
  public void setUpStore() throws Exception {
    CedarConfig config = TestUtil.getCedarConfig();
    ValueConstraintFeaturesConfig features = config.getValueConstraintFeatures();
    Assertions.assertTrue(features.isDefinitionWrites(), "definition writes are enabled by default");
    Assertions.assertTrue(features.isBindingWrites(), "binding writes are enabled by default");
    Assertions.assertTrue(features.isComposition(), "composition is enabled by default");

    mongoConfig = config.getArtifactServerConfig();
    MongoClient client = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    database = client.getDatabase(mongoConfig.getDatabaseName());
    String vcCollection = mongoConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT);
    clearValueConstraints(vcCollection);
    valueConstraintService = new ValueConstraintServiceMongoDB(client, mongoConfig.getDatabaseName(), vcCollection);
  }

  @AfterAll
  public void cleanUpStore() {
    if (database != null && mongoConfig != null) {
      clearValueConstraints(mongoConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT));
    }
  }

  private void clearValueConstraints(String collectionName) {
    database.getCollection(collectionName).deleteMany(new org.bson.Document());
    database.getCollection(collectionName + "_revision_history").deleteMany(new org.bson.Document());
  }

  private String validationUrl(String resourceType) {
    return baseTestUrl + "/artifact-validations/" + resourceType;
  }

  private Invocation.Builder asAuthenticatedCaller(String resourceType) {
    return testClient.target(validationUrl(resourceType))
        .request(MediaType.APPLICATION_JSON)
        .header(AUTHORIZATION, authHeaderTestUser1);
  }

  private Response postJson(String resourceType, String body) {
    return asAuthenticatedCaller(resourceType).post(Entity.entity(body, MediaType.APPLICATION_JSON));
  }

  private static JsonNode readJson(Response response) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class));
  }

  private Map<CedarResourceType, Long> snapshotCollectionCounts() {
    Map<CedarResourceType, Long> counts = new EnumMap<>(CedarResourceType.class);
    for (CedarResourceType type : ARTIFACT_TYPES) {
      counts.put(type, database.getCollection(mongoConfig.getMongoCollectionName(type)).countDocuments());
    }
    return counts;
  }

  private void assertCountsUnchanged(Map<CedarResourceType, Long> before) {
    Assertions.assertEquals(before, snapshotCollectionCounts(),
        "validation must not persist or delete documents in any artifact collection");
  }

  private static void assertValidReport(JsonNode report) {
    Assertions.assertEquals(CedarValidationReport.IS_VALID, report.path("validates").asText(), report.toString());
    Assertions.assertTrue(report.path("canSave").asBoolean(), report.toString());
    Assertions.assertTrue(report.path("isValid").asBoolean(), report.toString());
    Assertions.assertEquals(0, report.path("errors").size(), report.toString());
    Assertions.assertEquals(0, report.path("warnings").size(), report.toString());
    Assertions.assertEquals(0, report.path("findings").size(), report.toString());
  }

  private static void assertInvalidReport(JsonNode report) {
    Assertions.assertEquals(CedarValidationReport.IS_INVALID, report.path("validates").asText(), report.toString());
    Assertions.assertFalse(report.path("canSave").asBoolean(), report.toString());
    Assertions.assertFalse(report.path("isValid").asBoolean(), report.toString());
    Assertions.assertTrue(report.path("errors").size() > 0, report.toString());
    Assertions.assertTrue(report.path("findings").size() > 0, report.toString());
  }

  // ------------------------------------------------------------------------------- auth & media type boundary

  @Test
  public void internalServiceKeyAndUserAuthorizationAreRequired() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();
    String body = ValueConstraintValidationFixtures.definitionJson("text.json").toString();

    Client withoutServiceKey = ClientBuilder.newClient();
    try (Response noServiceKey = withoutServiceKey.target(validationUrl(CedarResourceType.Types.VALUE_CONSTRAINT))
        .request(MediaType.APPLICATION_JSON)
        .header(AUTHORIZATION, authHeaderTestUser1)
        .post(Entity.json(body))) {
      Assertions.assertEquals(401, noServiceKey.getStatus());
      String entity = noServiceKey.readEntity(String.class);
      Assertions.assertFalse(entity.contains(TestUtil.getCedarConfig().getArtifactService().requireApiKey()),
          "401 response must not leak the service key");
    } finally {
      withoutServiceKey.close();
    }

    try (Response noUser = testClient.target(validationUrl(CedarResourceType.Types.VALUE_CONSTRAINT))
        .request(MediaType.APPLICATION_JSON)
        .post(Entity.json(body))) {
      Assertions.assertEquals(401, noUser.getStatus());
    }

    assertCountsUnchanged(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {"application/yaml", HttpConstants.CONTENT_TYPE_APPLICATION_YAML, MediaType.TEXT_PLAIN})
  public void nonJsonContentTypesAreRefusedWith415OnValueConstraintValidation(String mediaType) throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();
    String yaml = ValueConstraintValidationFixtures.resourceText("value-constraints/definitions/text.minimal.yaml");

    try (Response response = asAuthenticatedCaller(CedarResourceType.Types.VALUE_CONSTRAINT)
        .post(Entity.entity(yaml, mediaType))) {
      Assertions.assertEquals(415, response.getStatus(),
          "internal value-constraint validation accepts canonical JSON only; YAML is transcoded by resource server");
    }

    assertCountsUnchanged(before);
  }

  @Test
  public void jsonWithCharsetParameterIsAccepted() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();
    String body = ValueConstraintValidationFixtures.definitionJson("text.json").toString();

    try (Response response = asAuthenticatedCaller(CedarResourceType.Types.VALUE_CONSTRAINT)
        .post(Entity.entity(body, MediaType.APPLICATION_JSON + "; charset=utf-8"))) {
      Assertions.assertEquals(200, response.getStatus());
      assertValidReport(readJson(response));
    }

    assertCountsUnchanged(before);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "   ", "{not json", "[]", "{\"a\":1,\"a\":2}"})
  public void emptyMalformedNonObjectOrDuplicateKeyBodyReturns400WithoutLeaks(String body) throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();

    try (Response response = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, body)) {
      String raw = response.readEntity(String.class);
      Assertions.assertEquals(400, response.getStatus(), raw);
      Assertions.assertFalse(raw.contains("Exception"), "400 body must not leak Java exception names: " + raw);
      Assertions.assertFalse(raw.contains("org.metadatacenter"), "400 body must not leak internal class names: " + raw);
    }

    assertCountsUnchanged(before);
  }

  // --------------------------------------------------------------------------- value-constraint validation

  @Test
  public void validCanonicalValueConstraintsValidateWithWritesDisabledAndNoPersistence() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();

    for (ObjectNode doc : List.of(
        ValueConstraintValidationFixtures.definitionJson("text.json"),
        ValueConstraintValidationFixtures.definitionJson("numeric.json"),
        ValueConstraintValidationFixtures.definitionJson("branch.json"),
        ValueConstraintValidationFixtures.draftTextDefinitionJson(),
        ValueConstraintValidationFixtures.floatingBranchDraftJson(),
        ValueConstraintValidationFixtures.codedMixedOperandsDefinitionJson())) {
      try (Response response = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, doc.toString())) {
        Assertions.assertEquals(200, response.getStatus());
        assertValidReport(readJson(response));
      }
    }

    assertCountsUnchanged(before);
  }

  /**
   * With composition disabled, a definition stating a reference operand, an intersection or an exclusion is refused
   * with 403 compositionDisabled, as its write would be, while a flat definition is still validated. Nothing is
   * persisted either way.
   */
  @Test
  public void withCompositionDisabledACompositeDefinitionIsRefusedAndAFlatOneValidated() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();
    ObjectNode referencing = ValueConstraintValidationFixtures.definitionJson("branch.json");
    ((ObjectNode) referencing.get("_valueConstraints")).putArray("exclude").addObject()
        .put("type", "reference")
        .put("id", "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000099")
        .put("version", "1.0.0");
    ObjectNode intersecting = ValueConstraintValidationFixtures.definitionJson("branch.json");
    com.fasterxml.jackson.databind.node.ArrayNode values =
        (com.fasterxml.jackson.databind.node.ArrayNode) intersecting.at("/_valueConstraints/values");
    ObjectNode intersection = JsonMapper.MAPPER.createObjectNode().put("type", "intersection");
    intersection.putArray("of").add(values.get(0).deepCopy()).add(values.get(0).deepCopy());
    values.removeAll().add(intersection);

    ValueConstraintFeaturesConfig features = TestUtil.getCedarConfig().getValueConstraintFeatures();
    JsonMapper.MAPPER.updateValue(features, Map.of("composition", false));
    try {
      for (ObjectNode composite : List.of(referencing, intersecting)) {
        try (Response response = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, composite.toString())) {
          JsonNode error = readJson(response);
          Assertions.assertEquals(403, response.getStatus(), error.toString());
          Assertions.assertEquals("compositionDisabled", error.path("errorReasonKey").asText(), error.toString());
        }
      }
      for (ObjectNode flat : List.of(ValueConstraintValidationFixtures.definitionJson("text.json"),
          ValueConstraintValidationFixtures.definitionJson("branch.json"))) {
        try (Response response = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, flat.toString())) {
          Assertions.assertEquals(200, response.getStatus());
          assertValidReport(readJson(response));
        }
      }
    } finally {
      JsonMapper.MAPPER.updateValue(features, Map.of("composition", true));
    }
    // With composition enabled again, the same definitions are judged on their merits rather than refused.
    try (Response response = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, intersecting.toString())) {
      Assertions.assertEquals(200, response.getStatus());
    }
    assertCountsUnchanged(before);
  }

  @Test
  public void invalidCanonicalValueConstraintsReturn200ReportAndNeverMutateStore() throws Exception {
    // Seed one stored value constraint to confirm validation leaves existing stored documents & revisions untouched.
    ObjectNode seeded = ValueConstraintValidationFixtures.definitionJson("text.json");
    ArtifactWithRevision<JsonNode> created = valueConstraintService.createValueConstraintWithRevision(seeded.deepCopy());
    long revisionBefore = created.revision();
    JsonNode storedBefore = created.content().deepCopy();
    MongoUtils.removeIdField(storedBefore);
    Map<CedarResourceType, Long> countsBefore = snapshotCollectionCounts();

    try {
      ObjectNode wrongVersion = ValueConstraintValidationFixtures.draftTextDefinitionJson();
      wrongVersion.put("schema:schemaVersion", "1.6.0");

      ObjectNode forbiddenFieldKey = ValueConstraintValidationFixtures.draftTextDefinitionJson();
      forbiddenFieldKey.putObject("_ui").put("inputType", "textfield");

      ObjectNode forbiddenNest = ValueConstraintValidationFixtures.definitionJson("text.json");
      forbiddenNest.putObject("@nest");

      ObjectNode selfReference = ValueConstraintValidationFixtures.definitionJson("branch.json");
      ((ObjectNode) selfReference.get("_valueConstraints")).putArray("exclude").addObject()
          .put("type", "reference")
          .put("id", ValueConstraintValidationFixtures.BRANCH_ID)
          .put("version", "1.0.0");

      try (Response r1 = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, wrongVersion.toString())) {
        Assertions.assertEquals(200, r1.getStatus());
        JsonNode report = readJson(r1);
        assertInvalidReport(report);
        Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "schemaVersion"),
            report.toString());
      }

      try (Response r2 = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, forbiddenFieldKey.toString())) {
        Assertions.assertEquals(200, r2.getStatus());
        assertInvalidReport(readJson(r2));
      }

      try (Response r3 = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, forbiddenNest.toString())) {
        Assertions.assertEquals(200, r3.getStatus());
        JsonNode report = readJson(r3);
        assertInvalidReport(report);
        JsonNode finding = report.at("/findings/0");
        Assertions.assertEquals("valueShape", finding.path("code").asText(), report.toString());
        Assertions.assertEquals("/@nest", finding.path("path").asText(), report.toString());
        Assertions.assertEquals("value-constraint-meta-schema.json",
            report.at("/errors/0/additionalInfo/schemaFile").asText(), report.toString());
      }

      try (Response r4 = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, selfReference.toString())) {
        Assertions.assertEquals(200, r4.getStatus());
        JsonNode report = readJson(r4);
        assertInvalidReport(report);
        Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "dependency-cycle"),
            report.toString());
      }

      assertCountsUnchanged(countsBefore);
      ArtifactWithRevision<JsonNode> after = valueConstraintService
          .findValueConstraintWithRevision(ValueConstraintValidationFixtures.TEXT_ID);
      Assertions.assertNotNull(after);
      Assertions.assertEquals(revisionBefore, after.revision());
      JsonNode storedAfter = after.content().deepCopy();
      MongoUtils.removeIdField(storedAfter);
      Assertions.assertEquals(storedBefore, storedAfter);
    } finally {
      clearValueConstraints(mongoConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT));
    }
  }

  // ------------------------------------------------------------------------------- type discrimination

  @ParameterizedTest
  @ValueSource(strings = {"value-domain", "valueDomain", "value-constraints", "folder"})
  public void unknownOrExperimentalResourceTypePathIsRefusedWith400(String badType) throws Exception {
    String body = ValueConstraintValidationFixtures.definitionJson("text.json").toString();

    try (Response response = postJson(badType, body)) {
      Assertions.assertEquals(400, response.getStatus());
      JsonNode error = readJson(response);
      Assertions.assertEquals(CedarErrorKey.UNKNOWN_RESOURCE_TYPE.getValue(), error.path("errorKey").asText());
    }
  }

  @Test
  public void typeDiscriminationRejectsMismatchedArtifactPayloadsAcrossRoutes() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();

    // Non-value-constraint artifacts sent to /artifact-validations/value-constraint
    for (ObjectNode nonVc : List.of(
        ValueConstraintValidationFixtures.sampleCrudJson("SampleTemplateField.json"),
        ValueConstraintValidationFixtures.sampleCrudJson("SampleTemplateElement.json"),
        ValueConstraintValidationFixtures.sampleCrudJson("SampleTemplate.json"),
        ValueConstraintValidationFixtures.boundTextFieldJson())) {
      try (Response response = postJson(CedarResourceType.Types.VALUE_CONSTRAINT, nonVc.toString())) {
        Assertions.assertEquals(200, response.getStatus());
        assertInvalidReport(readJson(response));
      }
    }

    // Standalone value constraint sent to field, element and template validation routes
    String vcBody = ValueConstraintValidationFixtures.definitionJson("text.json").toString();
    for (String route : List.of(
        CedarResourceType.Types.FIELD,
        CedarResourceType.Types.ELEMENT,
        CedarResourceType.Types.TEMPLATE)) {
      try (Response response = postJson(route, vcBody)) {
        Assertions.assertEquals(200, response.getStatus());
        assertInvalidReport(readJson(response));
      }
    }

    assertCountsUnchanged(before);
  }

  // --------------------------------------------------- field / element / template compatibility & structural vs executable

  @Test
  public void ordinary160FieldElementAndTemplateRemainCompatible() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();

    for (Map.Entry<String, String> entry : List.of(
        Map.entry(CedarResourceType.Types.FIELD, "SampleTemplateField.json"),
        Map.entry(CedarResourceType.Types.ELEMENT, "SampleTemplateElement.json"),
        Map.entry(CedarResourceType.Types.TEMPLATE, "SampleTemplate.json"))) {
      ObjectNode doc = ValueConstraintValidationFixtures.sampleCrudJson(entry.getValue());
      try (Response response = postJson(entry.getKey(), doc.toString())) {
        Assertions.assertEquals(200, response.getStatus());
        assertValidReport(readJson(response));
      }
    }

    assertCountsUnchanged(before);
  }

  @Test
  public void boundFieldValidationIsPurelyStructuralAndDoesNotLeakSourceExistence() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();
    ObjectNode boundText = ValueConstraintValidationFixtures.boundTextFieldJson();
    ObjectNode boundNumeric = ValueConstraintValidationFixtures.boundNumericFieldJson();
    ObjectNode boundCoded = ValueConstraintValidationFixtures.boundControlledTermFieldJson();

    // Validate bound text field when referenced source is ABSENT from MongoDB
    JsonNode reportWhenSourceAbsent;
    try (Response response = postJson(CedarResourceType.Types.FIELD, boundText.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      reportWhenSourceAbsent = readJson(response);
      assertValidReport(reportWhenSourceAbsent);
    }

    // Seed the referenced source and validate again: reports must be identical (no existence/metadata leak)
    valueConstraintService.createValueConstraintWithRevision(
        ValueConstraintValidationFixtures.definitionJson("text.json"));
    try {
      try (Response response = postJson(CedarResourceType.Types.FIELD, boundText.toString())) {
        Assertions.assertEquals(200, response.getStatus());
        JsonNode reportWhenSourcePresent = readJson(response);
        Assertions.assertEquals(reportWhenSourceAbsent, reportWhenSourcePresent,
            "structural validation must produce the same report regardless of store presence");
      }
    } finally {
      clearValueConstraints(mongoConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT));
    }

    // Bound numeric and bound controlled-term fields also validate structurally
    for (ObjectNode doc : List.of(boundNumeric, boundCoded)) {
      try (Response response = postJson(CedarResourceType.Types.FIELD, doc.toString())) {
        Assertions.assertEquals(200, response.getStatus());
        assertValidReport(readJson(response));
      }
    }

    assertCountsUnchanged(before);
  }

  @Test
  public void boundFieldDifferentiatesStructuralFailureFromUnverifiedExecutableDefault() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();

    // 1. Structural failure: bound field claiming 1.6.0
    ObjectNode boundAt160 = ValueConstraintValidationFixtures.boundTextFieldJson();
    boundAt160.put("schema:schemaVersion", "1.6.0");
    try (Response response = postJson(CedarResourceType.Types.FIELD, boundAt160.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode report = readJson(response);
      assertInvalidReport(report);
      Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "schemaVersion"),
          report.toString());
    }

    // 2. Structural failure: unbound field claiming 1.7.0
    ObjectNode unboundAt170 = ValueConstraintValidationFixtures.sampleCrudJson("SampleTemplateField.json");
    unboundAt170.put("schema:schemaVersion", "1.7.0");
    try (Response response = postJson(CedarResourceType.Types.FIELD, unboundAt170.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode report = readJson(response);
      assertInvalidReport(report);
      Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "schemaVersion"),
          report.toString());
    }

    // 3. Structural failure: unresolved bound controlled-term field (no projected coded operands)
    ObjectNode unresolvedCoded = ValueConstraintValidationFixtures.boundControlledTermFieldJson();
    ObjectNode unresolvedConstraints = (ObjectNode) unresolvedCoded.get("_valueConstraints");
    unresolvedConstraints.remove(List.of("ontologies", "branches", "classes", "valueSets"));
    try (Response response = postJson(CedarResourceType.Types.FIELD, unresolvedCoded.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode report = readJson(response);
      assertInvalidReport(report);
      Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "valueConstraintBinding"),
          report.toString());
    }

    // 4. Structurally valid (canSave=true) but executable default verification unavailable (isValid=false):
    // AbstractResourceTest points terminology to dead port 1, so semantic default verification reports unavailable.
    ObjectNode codedWithDefault = ValueConstraintValidationFixtures.boundControlledTermFieldWithDefaultJson();
    try (Response response = postJson(CedarResourceType.Types.FIELD, codedWithDefault.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode report = readJson(response);
      Assertions.assertEquals(CedarValidationReport.IS_VALID, report.path("validates").asText(), report.toString());
      Assertions.assertTrue(report.path("canSave").asBoolean(),
          "unavailable semantic check must remain saveable: " + report);
      Assertions.assertFalse(report.path("isValid").asBoolean(),
          "unavailable semantic check must distinguish isValid from canSave: " + report);
      Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "semanticUnavailable"),
          report.toString());
    }

    assertCountsUnchanged(before);
  }

  @Test
  public void elementAndTemplateContainingBoundFieldEnforce170VersionPropagation() throws Exception {
    Map<CedarResourceType, Long> before = snapshotCollectionCounts();

    ObjectNode boundElement = ValueConstraintValidationFixtures.elementWithBoundFieldJson();
    Assertions.assertEquals("1.7.0", boundElement.path("schema:schemaVersion").asText());
    try (Response response = postJson(CedarResourceType.Types.ELEMENT, boundElement.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      assertValidReport(readJson(response));
    }

    ObjectNode elementWrongVersion = boundElement.deepCopy();
    elementWrongVersion.put("schema:schemaVersion", "1.6.0");
    try (Response response = postJson(CedarResourceType.Types.ELEMENT, elementWrongVersion.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode report = readJson(response);
      assertInvalidReport(report);
      Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "schemaVersion"),
          report.toString());
    }

    ObjectNode boundTemplate = ValueConstraintValidationFixtures.templateWithBoundFieldJson();
    Assertions.assertEquals("1.7.0", boundTemplate.path("schema:schemaVersion").asText());
    try (Response response = postJson(CedarResourceType.Types.TEMPLATE, boundTemplate.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      assertValidReport(readJson(response));
    }

    ObjectNode templateWrongVersion = boundTemplate.deepCopy();
    templateWrongVersion.put("schema:schemaVersion", "1.6.0");
    try (Response response = postJson(CedarResourceType.Types.TEMPLATE, templateWrongVersion.toString())) {
      Assertions.assertEquals(200, response.getStatus());
      JsonNode report = readJson(response);
      assertInvalidReport(report);
      Assertions.assertTrue(ValueConstraintValidationFixtures.hasFindingCode(report, "schemaVersion"),
          report.toString());
    }

    assertCountsUnchanged(before);
  }
}
