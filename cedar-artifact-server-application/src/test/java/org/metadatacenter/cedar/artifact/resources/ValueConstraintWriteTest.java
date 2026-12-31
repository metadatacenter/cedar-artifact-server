package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoDatabase;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.reader.YamlValueConstraintReader;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.rest.AbstractRestTest;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.validation.CedarValidator;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;
import org.metadatacenter.util.test.TestAuthUtil;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;

/**
 * Value-constraint draft persistence against the embedded store, with definition writes enabled on the running
 * server: creation from minimal and full YAML and JSON, conditional replacement, and every refusal of a body, a
 * lifecycle change or a published revision. Each refusal is checked to leave the store unchanged, and each stored
 * document is checked to be the response, to read back through the artifact library and to pass the validator.
 */
public class ValueConstraintWriteTest extends AbstractRestTest {

  private static final String FIXTURES = "value-constraints/definitions/";
  private static final String YAML = "application/yaml";
  private static final String PUBLISHED_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";

  private MongoDatabase database;
  private String collectionName;
  private ValueConstraintService<String, JsonNode> service;

  @BeforeAll
  public void provision() throws Exception {
    CedarConfig config = TestUtil.getCedarConfig();
    Assertions.assertTrue(config.getValueConstraintFeatures().isDefinitionWrites(),
        "definition writes are enabled by default");
    MongoConfig mongoConfig = config.getArtifactServerConfig();
    MongoClient client = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    database = client.getDatabase(mongoConfig.getDatabaseName());
    collectionName = mongoConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT);
    clearTestDocuments();
    service = new ValueConstraintServiceMongoDB(client, mongoConfig.getDatabaseName(), collectionName);
    service.createValueConstraintWithRevision(JsonMapper.STRICT_MAPPER.readTree(fixture("text.json")));

    CedarUser author = TestAuthUtil.getTestUser1(config);
    for (CedarPermission permission : List.of(CedarPermission.VALUE_CONSTRAINT_READ,
        CedarPermission.VALUE_CONSTRAINT_CREATE, CedarPermission.VALUE_CONSTRAINT_UPDATE,
        CedarPermission.VALUE_CONSTRAINT_DELETE)) {
      Assertions.assertTrue(author.getPermissions().contains(permission.getPermissionName()),
          "test user 1 lacks " + permission.getPermissionName());
    }
  }

  @AfterAll
  public void unprovision() {
    if (database != null) {
      clearTestDocuments();
    }
  }

  @BeforeEach
  public void enableDefinitionWrites() throws IOException {
    definitionWrites(true);
  }

  private static void definitionWrites(boolean enabled) {
    try {
      JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
          java.util.Map.of("definitionWrites", enabled));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  @AfterEach
  public void restoreConfiguredFeatures() {
    definitionWrites(true);
  }

  private void clearTestDocuments() {
    database.getCollection(collectionName).deleteMany(new org.bson.Document());
    database.getCollection(collectionName + "_revision_history").deleteMany(new org.bson.Document());
  }

  // ------------------------------------------------------------------------------------------------- helpers

  private static String fixture(String name) throws IOException {
    try (InputStream in = ValueConstraintWriteTest.class.getClassLoader().getResourceAsStream(FIXTURES + name)) {
      Assertions.assertNotNull(in, "missing fixture " + name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The published text fixture as the JSON body of a new draft: no identifier, no lifecycle. */
  private static ObjectNode newDraftJson() throws IOException {
    ObjectNode body = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(fixture("text.json"));
    body.putNull(LinkedData.ID);
    body.remove("pav:version");
    body.remove("bibo:status");
    return body;
  }

  private String route() {
    return baseTestUrl + "/value-constraints";
  }

  private String route(String id) {
    return route() + "/" + URLEncoder.encode(id, StandardCharsets.UTF_8);
  }

  private Invocation.Builder asAuthor(String url) {
    return testClient.target(url).request().header(AUTHORIZATION, authHeaderTestUser1);
  }

  private static JsonNode json(Response response) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class));
  }

  private long storedCount() {
    return database.getCollection(collectionName).countDocuments();
  }

  private JsonNode stored(String id) throws IOException {
    ArtifactWithRevision<JsonNode> snapshot = service.findValueConstraintWithRevision(id);
    Assertions.assertNotNull(snapshot, "nothing is stored under " + id);
    JsonNode content = snapshot.content();
    MongoUtils.removeIdField(content);
    return content;
  }

  private Response post(String body, String contentType) {
    return asAuthor(route()).accept(MediaType.APPLICATION_JSON).post(Entity.entity(body, contentType));
  }

  /** Creates a draft from the JSON body and answers the created document. */
  private JsonNode createDraft() throws IOException {
    Response response = post(newDraftJson().toString(), MediaType.APPLICATION_JSON);
    assertStatus(201, response);
    return json(response);
  }

  /** The checks every stored value constraint must pass: it reads, renders back to itself and validates. */
  private static void assertModelAndValidity(JsonNode stored) throws Exception {
    ValueConstraintArtifact model = new JsonValueConstraintReader()
        .readValueConstraintArtifact((ObjectNode) stored.deepCopy());
    Assertions.assertEquals(stored, new JsonValueConstraintRenderer().renderValueConstraintArtifact(model),
        "the stored document must be the artifact library's own rendering");
    Assertions.assertTrue(new CedarValidator().validateValueConstraint(stored).canSave(),
        "the stored document must pass the validator");
  }

  /** The status, or a failure that carries the response body. */
  private static void assertStatus(int expected, Response response) {
    response.bufferEntity();
    if (response.getStatus() != expected) {
      Assertions.fail("expected " + expected + " but was " + response.getStatus() + ": "
          + response.readEntity(String.class));
    }
  }

  private void assertNewDraft(Response response, String expectedName) throws Exception {
    assertStatus(201, response);
    String etag = response.getHeaderString(HttpHeaders.ETAG);
    Assertions.assertNotNull(etag);
    Assertions.assertEquals("true", response.getHeaderString("CEDAR-Validation-Status"));
    JsonNode created = json(response);
    String id = created.get(LinkedData.ID).asText();
    Assertions.assertTrue(id.startsWith(linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "")),
        "the server mints a value-constraint identifier under its own prefix: " + id);
    Assertions.assertTrue(response.getLocation().toString().endsWith(id.substring(id.lastIndexOf('/') + 1)),
        "the Location names the created artifact");
    Assertions.assertEquals("0.0.1", created.get("pav:version").asText());
    Assertions.assertEquals("bibo:draft", created.get("bibo:status").asText());
    Assertions.assertEquals(expectedName, created.get("schema:name").asText());
    Assertions.assertFalse(created.path("pav:createdBy").isNull(), "a create records its author");
    Assertions.assertFalse(created.path("pav:createdOn").isNull(), "a create records its time");
    Assertions.assertEquals(created, stored(id), "the response must be the stored document");
    assertModelAndValidity(stored(id));
  }

  /** The refusal is 400 with the given reason, and nothing in the store changed. */
  private void assertRefused(Response response, long countBefore, String reason) throws IOException {
    String entity = response.readEntity(String.class);
    Assertions.assertEquals(400, response.getStatus(), entity);
    if (reason != null) {
      Assertions.assertEquals(reason, JsonMapper.STRICT_MAPPER.readTree(entity).path("errorReasonKey").asText(),
          entity);
    }
    Assertions.assertEquals(countBefore, storedCount(), "a refused write changed the store");
  }

  // -------------------------------------------------------------------------------------------------- creates

  @Test
  public void aDraftDefinitionSwitchCannotEnableBindingWrites() throws Exception {
    JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
        java.util.Map.of("bindingWrites", false));
    try {
      ObjectNode field;
      try (InputStream in = getClass().getResourceAsStream("/value-constraints/bound/text.json")) {
        Assertions.assertNotNull(in);
        field = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(in);
      }
      field.putNull(LinkedData.ID);
      var fields = database.getCollection(TestUtil.getCedarConfig().getArtifactServerConfig()
          .getMongoCollectionName(CedarResourceType.FIELD));
      long before = fields.countDocuments();
      try (Response result = asAuthor(baseTestUrl + "/template-fields").post(Entity.json(field.toString()))) {
        assertStatus(403, result);
        Assertions.assertEquals("bindingWritesDisabled", json(result).at("/errorReasonKey").asText());
      }
      String id = TestUtil.getCedarConfig().getLinkedDataUtil().buildNewLinkedDataId(CedarResourceType.FIELD);
      field.put(LinkedData.ID, id);
      String url = baseTestUrl + "/template-fields/" + URLEncoder.encode(id, StandardCharsets.UTF_8);
      try (Response result = asAuthor(url).put(Entity.json(field.toString()))) {
        assertStatus(403, result);
        Assertions.assertEquals("bindingWritesDisabled", json(result).at("/errorReasonKey").asText());
      }
      Assertions.assertEquals(before, fields.countDocuments());

      // Exactly the same field, now inline, remains writable. Binding it later must leave it untouched.
      ObjectNode inline = field.deepCopy();
      inline.remove("_valueConstraintRef");
      inline.put("schema:schemaVersion", "1.6.0");
      inline.putNull(LinkedData.ID);
      String tag;
      try (Response created = asAuthor(baseTestUrl + "/template-fields").post(Entity.json(inline.toString()))) {
        assertStatus(201, created);
        tag = created.getHeaderString(HttpHeaders.ETAG);
        id = json(created).path(LinkedData.ID).asText();
      }
      try {
        field.put(LinkedData.ID, id);
        String existing = baseTestUrl + "/template-fields/" + URLEncoder.encode(id, StandardCharsets.UTF_8);
        try (Response result = asAuthor(existing).header(HttpHeaders.IF_MATCH, tag).put(Entity.json(field.toString()))) {
          assertStatus(403, result);
        }
        try (Response read = asAuthor(existing).get()) {
          assertStatus(200, read);
          JsonNode document = json(read);
          Assertions.assertFalse(document.has("_valueConstraintRef"));
          Assertions.assertEquals("1.6.0", document.path("schema:schemaVersion").asText());
        }
      } finally {
        fields.deleteOne(new org.bson.Document(LinkedData.ID, id));
      }
    } finally {
      JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
          java.util.Map.of("bindingWrites", true));
    }
  }

  @Test
  public void onlyBindingPropertiesOnSchemaOccurrencesTriggerTheGate() {
    var parent = JsonMapper.STRICT_MAPPER.createObjectNode();
    parent.putObject("@context").put("_valueConstraintRef", "https://example.org/key");
    var properties = parent.putObject("properties");
    properties.putObject("_valueConstraintRef").put("type", "string");
    var field = properties.putObject("samples").putObject("items").putObject("properties")
        .putObject("identifiers").putObject("items");
    Assertions.assertFalse(AbstractArtifactCrudResource.containsBinding(parent));
    field.putObject("_valueConstraintRef").put("id", PUBLISHED_ID).put("version", "1.2.2");
    Assertions.assertTrue(AbstractArtifactCrudResource.containsBinding(parent));
  }

  @Test
  public void aSecondAuthorGetsTheirOwnProvenance() throws Exception {
    var config = TestUtil.getCedarConfig();
    var user = TestAuthUtil.getTestUser2(config);
    Assertions.assertTrue(java.net.URI.create(user.getId()).isAbsolute());
    try (Response created = testClient.target(route()).request(MediaType.APPLICATION_JSON)
        .header(AUTHORIZATION, TestAuthUtil.getTestUser2AuthHeader(config))
        .post(Entity.json(newDraftJson().toString()))) {
      assertStatus(201, created);
      JsonNode document = json(created);
      Assertions.assertEquals(user.getId(), document.path("pav:createdBy").asText());
      Assertions.assertEquals(document, stored(document.path(LinkedData.ID).asText()));
    }
  }

  @Test
  public void writesAreRefusedWithTheConfiguredDefault() throws Exception {
    definitionWrites(false);
    long count = storedCount();
    Response response = post(newDraftJson().toString(), MediaType.APPLICATION_JSON);
    Assertions.assertEquals(403, response.getStatus());
    Assertions.assertEquals("definitionWritesDisabled", json(response).path("errorReasonKey").asText());
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void aMinimalYamlBodyCreatesANewDraft() throws Exception {
    assertNewDraft(post(fixture("text.minimal.yaml"), YAML), "Specimen identifier");
  }

  @ParameterizedTest
  @ValueSource(strings = {YAML, MediaType.APPLICATION_JSON})
  public void anOntologyStoresTheServiceUriItStatesFromEitherWireFormat(String format) throws Exception {
    String uri = "https://data.bioontology.org/ontologies/CL";
    try (Response response = post(cellOntologyBody(format, uri), format)) {
      assertStatus(201, response);
      JsonNode created = json(response);
      Assertions.assertEquals(uri, created.at("/_valueConstraints/values/0/sourceUri").asText());
      Assertions.assertEquals(created, stored(created.get(LinkedData.ID).asText()));
      assertModelAndValidity(created);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {YAML, MediaType.APPLICATION_JSON})
  public void anOntologyThatStatesNoServiceUriIsStoredWithoutOne(String format) throws Exception {
    try (Response response = post(cellOntologyBody(format, null), format)) {
      assertStatus(201, response);
      JsonNode created = json(response);
      Assertions.assertTrue(created.at("/_valueConstraints/values/0/sourceUri").isMissingNode(), created.toString());
      Assertions.assertEquals("CL", created.at("/_valueConstraints/values/0/sourceAcronym").asText());
      Assertions.assertEquals(created, stored(created.get(LinkedData.ID).asText()));
      assertModelAndValidity(created);
    }
  }

  /** A draft whose one operand is the Cell Ontology, stating the given service address or none. */
  private static String cellOntologyBody(String format, @Nullable String uri) throws IOException {
    if (YAML.equals(format)) {
      return """
          type: value-constraint
          name: Cell types
          description: Terms from the Cell Ontology.
          datatype: iri
          values:
            - type: ontology
              vocabulary:
                acronym: CL
                system: bioportal
                name: Cell Ontology
          """ + (uri == null ? "" : "      serviceUri: " + uri + "\n");
    }
    ObjectNode draft = newDraftJson();
    draft.put("schema:name", "Cell types").put("schema:description", "Terms from the Cell Ontology.");
    ObjectNode ontology = draft.putObject("_valueConstraints").put("datatype", "iri").putArray("values").addObject()
        .put("type", "ontology").put("sourceAcronym", "CL").put("sourceName", "Cell Ontology")
        .put("sourceSystem", "bioportal");
    if (uri != null) {
      ontology.put("sourceUri", uri);
    }
    return draft.toString();
  }

  @ParameterizedTest
  @ValueSource(strings = {"numeric.minimal.yaml", "branch.minimal.yaml"})
  public void eachMinimalFixtureCreatesADraft(String name) throws Exception {
    Response response = post(fixture(name), YAML);
    assertStatus(201, response);
    JsonNode created = json(response);
    assertModelAndValidity(stored(created.get(LinkedData.ID).asText()));
  }

  @Test
  public void aMinimalJsonBodyCreatesANewDraft() throws Exception {
    assertNewDraft(post(newDraftJson().toString(), MediaType.APPLICATION_JSON), "Specimen identifier");
  }

  @Test
  public void aJsonBodyStatingTheNewDraftLifecycleCreatesIt() throws Exception {
    ObjectNode body = newDraftJson();
    body.put("pav:version", "0.0.1");
    body.put("bibo:status", "bibo:draft");
    assertNewDraft(post(body.toString(), MediaType.APPLICATION_JSON), "Specimen identifier");
  }

  @Test
  public void aCreateAnswersInYamlWhenAsked() throws Exception {
    Response response = asAuthor(route()).accept(YAML).post(Entity.entity(fixture("text.minimal.yaml"), YAML));
    Assertions.assertEquals(201, response.getStatus());
    Assertions.assertTrue(response.getMediaType().toString().contains("yaml"));
    String yaml = response.readEntity(String.class);
    ValueConstraintArtifact read = new YamlValueConstraintReader(false)
        .readValueConstraintArtifact(ArtifactSourceParser.yaml(yaml));
    String id = read.jsonLdId().orElseThrow().toString();
    Assertions.assertEquals(stored(id), new JsonValueConstraintRenderer().renderValueConstraintArtifact(read),
        "the YAML answer states the stored document");
  }

  @Test
  public void aStoredDraftReadsBackAsYamlAndConditionally() throws Exception {
    JsonNode created = createDraft();
    String id = created.get(LinkedData.ID).asText();
    Response full = asAuthor(route(id)).accept(YAML).get();
    Assertions.assertEquals(200, full.getStatus());
    String etag = full.getHeaderString(HttpHeaders.ETAG);
    ValueConstraintArtifact read = new YamlValueConstraintReader(false)
        .readValueConstraintArtifact(ArtifactSourceParser.yaml(full.readEntity(String.class)));
    Assertions.assertEquals(created, new JsonValueConstraintRenderer().renderValueConstraintArtifact(read));

    Response notModified = asAuthor(route(id)).accept(YAML).header(HttpHeaders.IF_NONE_MATCH, etag).get();
    Assertions.assertEquals(304, notModified.getStatus());
    notModified.close();
  }

  // ------------------------------------------------------------------------------------------ create refusals

  @Test
  public void aCreateMayNotSpoofPublicationOrAnotherVersion() throws Exception {
    long count = storedCount();
    ObjectNode published = newDraftJson();
    published.put("pav:version", "0.0.1");
    published.put("bibo:status", "bibo:published");
    assertRefused(post(published.toString(), MediaType.APPLICATION_JSON), count, "publicationRefused");

    ObjectNode laterVersion = newDraftJson();
    laterVersion.put("pav:version", "1.2.2");
    assertRefused(post(laterVersion.toString(), MediaType.APPLICATION_JSON), count, "newDraftVersionRequired");

    ObjectNode successor = newDraftJson();
    successor.put("pav:previousVersion", PUBLISHED_ID);
    assertRefused(post(successor.toString(), MediaType.APPLICATION_JSON), count, "lifecycleLinkRefused");

    assertRefused(post(fixture("text.minimal.yaml") + "status: published\n", YAML), count, null);
    assertRefused(post(fixture("text.minimal.yaml") + "version: 1.2.2\n", YAML), count, null);
  }

  @Test
  public void aCreateMayNotNameItsIdentifier() throws Exception {
    long count = storedCount();
    assertRefused(post(fixture("text.json"), MediaType.APPLICATION_JSON), count, null);
    assertRefused(post(fixture("text.yaml"), YAML), count, null);
  }

  @Test
  public void theCompactYamlFormIsRefusedOnWrite() throws Exception {
    assertRefused(post(fixture("text.compact.yaml"), YAML), storedCount(), "compactBody");
  }

  @Test
  public void malformedAndEmptyBodiesAreRefused() throws Exception {
    long count = storedCount();
    assertRefused(post("{not json", MediaType.APPLICATION_JSON), count, "malformedJson");
    assertRefused(post("[]", MediaType.APPLICATION_JSON), count, "malformedJson");
    assertRefused(post("name: [unclosed", YAML), count, "malformedYaml");
    assertRefused(post("name: a\nname: b\n", YAML), count, "malformedYaml");
    assertRefused(post(" ", MediaType.APPLICATION_JSON), count, "emptyBody");
  }

  @Test
  public void unsupportedFormsAreRefused() throws Exception {
    long count = storedCount();
    ObjectNode unknown = newDraftJson();
    unknown.put("surprise", true);
    assertRefused(post(unknown.toString(), MediaType.APPLICATION_JSON), count, "unknown-key");

    ObjectNode fieldKey = newDraftJson();
    fieldKey.putObject("_ui").put("inputType", "textfield");
    assertRefused(post(fieldKey.toString(), MediaType.APPLICATION_JSON), count, "forbidden-definition-key");

    String alias = fixture("text.minimal.yaml").replace("type: value-constraint", "type: value-domain");
    assertRefused(post(alias, YAML), count, "rejected-alias");

    String noDatatype = fixture("text.minimal.yaml").replace("datatype: xsd:string\n", "");
    assertRefused(post(noDatatype, YAML), count, null);
  }

  @Test
  public void aWriteWithoutAUserIsUnauthorized() throws Exception {
    long count = storedCount();
    Response create = testClient.target(route()).request().post(Entity.json(newDraftJson().toString()));
    Assertions.assertEquals(401, create.getStatus());
    create.close();
    Response replace = testClient.target(route(PUBLISHED_ID)).request().put(Entity.json(fixture("text.json")));
    Assertions.assertEquals(401, replace.getStatus());
    replace.close();
    Assertions.assertEquals(count, storedCount());
  }

  // -------------------------------------------------------------------------------------------- replacements

  @Test
  public void aConditionalReplacementUpdatesTheDraft() throws Exception {
    Response createResponse = post(newDraftJson().toString(), MediaType.APPLICATION_JSON);
    String etag = createResponse.getHeaderString(HttpHeaders.ETAG);
    JsonNode created = json(createResponse);
    String id = created.get(LinkedData.ID).asText();

    ObjectNode replacement = created.deepCopy();
    replacement.put("schema:name", "Specimen code");
    ((ObjectNode) replacement.get("_valueConstraints")).put("maxLength", 20);
    Response response = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).accept(MediaType.APPLICATION_JSON)
        .put(Entity.json(replacement.toString()));
    Assertions.assertEquals(200, response.getStatus());
    String newEtag = response.getHeaderString(HttpHeaders.ETAG);
    Assertions.assertNotEquals(etag, newEtag);
    JsonNode answered = json(response);
    JsonNode stored = stored(id);
    Assertions.assertEquals(answered, stored);
    Assertions.assertEquals("Specimen code", stored.get("schema:name").asText());
    Assertions.assertEquals(20, stored.get("_valueConstraints").get("maxLength").asInt());
    Assertions.assertEquals(created.get("pav:createdOn"), stored.get("pav:createdOn"), "creation is preserved");
    Assertions.assertEquals(created.get("pav:createdBy"), stored.get("pav:createdBy"), "creation is preserved");
    Assertions.assertEquals("0.0.1", stored.get("pav:version").asText());
    Assertions.assertEquals("bibo:draft", stored.get("bibo:status").asText());
    assertModelAndValidity(stored);

    Response read = asAuthor(route(id)).accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(newEtag, read.getHeaderString(HttpHeaders.ETAG));
    read.close();
  }

  @Test
  public void aFullYamlReplacementUpdatesTheDraft() throws Exception {
    JsonNode created = createDraft();
    String id = created.get(LinkedData.ID).asText();
    Response read = asAuthor(route(id)).accept(YAML).get();
    String etag = read.getHeaderString(HttpHeaders.ETAG);
    String yaml = read.readEntity(String.class);
    Assertions.assertTrue(yaml.contains("Specimen identifier"), yaml);
    String edited = yaml.replace("Specimen identifier", "Specimen label");

    Response response = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).accept(YAML)
        .put(Entity.entity(edited, YAML));
    String entity = response.readEntity(String.class);
    Assertions.assertEquals(200, response.getStatus(), entity);
    Assertions.assertTrue(response.getMediaType().toString().contains("yaml"));
    Assertions.assertEquals("Specimen label", stored(id).get("schema:name").asText());
    assertModelAndValidity(stored(id));
  }

  @Test
  public void aReplacementNeedsTheCurrentEtag() throws Exception {
    Response createResponse = post(newDraftJson().toString(), MediaType.APPLICATION_JSON);
    String etag = createResponse.getHeaderString(HttpHeaders.ETAG);
    JsonNode created = json(createResponse);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode replacement = created.deepCopy();
    replacement.put("schema:name", "Changed");

    Response missing = asAuthor(route(id)).put(Entity.json(replacement.toString()));
    Assertions.assertEquals(428, missing.getStatus());
    missing.close();

    Response first = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).put(Entity.json(replacement.toString()));
    Assertions.assertEquals(200, first.getStatus());
    first.close();
    JsonNode afterFirst = stored(id);

    Response stale = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).put(Entity.json(created.toString()));
    Assertions.assertEquals(412, stale.getStatus());
    stale.close();
    Assertions.assertEquals(afterFirst, stored(id), "a stale replacement changed the stored document");
  }

  @Test
  public void aReplacementMayNotChangeTheLifecycle() throws Exception {
    Response createResponse = post(newDraftJson().toString(), MediaType.APPLICATION_JSON);
    String etag = createResponse.getHeaderString(HttpHeaders.ETAG);
    JsonNode created = json(createResponse);
    String id = created.get(LinkedData.ID).asText();
    long count = storedCount();

    ObjectNode version = created.deepCopy();
    version.put("pav:version", "1.0.0");
    ObjectNode publication = created.deepCopy();
    publication.put("bibo:status", "bibo:published");
    ObjectNode predecessor = created.deepCopy();
    predecessor.put("pav:previousVersion", PUBLISHED_ID);
    for (ObjectNode body : List.of(version, publication, predecessor)) {
      Response response = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).put(Entity.json(body.toString()));
      assertRefused(response, count, "lifecycleChangeRefused");
      Assertions.assertEquals(created, stored(id), "a refused replacement changed the stored document");
    }
  }

  @Test
  public void aReplacementMayNotMoveTheIdentifier() throws Exception {
    Response createResponse = post(newDraftJson().toString(), MediaType.APPLICATION_JSON);
    String etag = createResponse.getHeaderString(HttpHeaders.ETAG);
    JsonNode created = json(createResponse);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode moved = created.deepCopy();
    moved.put(LinkedData.ID, linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT));
    Response response = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).put(Entity.json(moved.toString()));
    Assertions.assertEquals(400, response.getStatus());
    response.close();
    Assertions.assertEquals(created, stored(id));
  }

  @Test
  public void aPublishedRevisionIsImmutable() throws Exception {
    JsonNode before = stored(PUBLISHED_ID);
    ObjectNode replacement = before.deepCopy();
    replacement.put("schema:name", "Changed");
    Response response = asAuthor(route(PUBLISHED_ID)).header(HttpHeaders.IF_MATCH, "\"1\"")
        .put(Entity.json(replacement.toString()));
    Assertions.assertEquals(400, response.getStatus());
    Assertions.assertEquals(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED.getValue(),
        json(response).path("errorKey").asText());
    Assertions.assertEquals(before, stored(PUBLISHED_ID));
  }

  @Test
  public void ordinaryPutInsertsOnceAtTheRequestedIdentity() throws Exception {
    String id = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = newDraftJson();
    body.put(LinkedData.ID, linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT));
    assertStatus(400, asAuthor(route(id)).put(Entity.json(body.toString())));
    body.put(LinkedData.ID, id);
    long before = storedCount();
    for (String query : List.of("?valueConstraintTransition=copy", "?resolveBindings=true",
        "?value_constraint_transition=publish&valueConstraintTransition=copy")) {
      assertStatus(400, asAuthor(route(id) + query).put(Entity.json(body.toString())));
    }
    assertStatus(412, asAuthor(route(id)).header(HttpHeaders.IF_MATCH, "\"1\"").put(Entity.json(body.toString())));
    Assertions.assertEquals(before, storedCount());
    assertNewDraft(asAuthor(route(id)).put(Entity.json(body.toString())), "Specimen identifier");
    var created = service.findValueConstraintWithRevision(id);
    Assertions.assertTrue(created.content().path("pav:previousVersion").isMissingNode()
        || created.content().path("pav:previousVersion").isNull());
    assertStatus(428, asAuthor(route(id)).put(Entity.json(body.toString())));
    Assertions.assertEquals(created.revision(), service.findValueConstraintWithRevision(id).revision());
    Assertions.assertEquals(before + 1, storedCount());
  }

  @Test
  public void aConditionalReplacementCanNotCreate() throws Exception {
    long count = storedCount();
    String absent = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = newDraftJson();
    body.put(LinkedData.ID, absent);
    Response response = asAuthor(route(absent)).header(HttpHeaders.IF_MATCH, "*").put(Entity.json(body.toString()));
    Assertions.assertEquals(412, response.getStatus());
    response.close();
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void aVerbatimReplacementIsRefused() throws Exception {
    Response createResponse = post(newDraftJson().toString(), MediaType.APPLICATION_JSON);
    String etag = createResponse.getHeaderString(HttpHeaders.ETAG);
    JsonNode created = json(createResponse);
    String id = created.get(LinkedData.ID).asText();
    Response response = asAuthor(route(id) + "?verbatim=true").header(HttpHeaders.IF_MATCH, etag)
        .put(Entity.json(created.toString()));
    Assertions.assertEquals(400, response.getStatus());
    Assertions.assertEquals(CedarErrorKey.VERBATIM_WRITE_REFUSED.getValue(), json(response).path("errorKey").asText());
    Assertions.assertEquals(created, stored(id));
  }

  // ------------------------------------------------------------------------------------- closed operations

  @Test
  public void deletionNeedsARevisionAndRemovesOnlyAnUnusedDocument() throws Exception {
    JsonNode created = createDraft();
    String id = created.get(LinkedData.ID).asText();
    long count = storedCount();
    try (Response response = asAuthor(route(id)).delete()) {
      Assertions.assertEquals(428, response.getStatus());
    }
    Assertions.assertEquals(count, storedCount());
    Assertions.assertEquals(created, stored(id));
    try (Response deleted = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, "*").delete()) {
      Assertions.assertEquals(204, deleted.getStatus());
    }
    Assertions.assertEquals(count - 1, storedCount());
  }
}
