package org.metadatacenter.cedar.artifact.resources.rest;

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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.reader.YamlValueConstraintReader;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.security.model.user.CedarUserRole;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;

/**
 * The typed value-constraint route against the embedded store: reads by identifier and by exact published
 * version, listing, the read permission, and the refusal of every write. Documents are seeded through the
 * value-constraint service, since the server writes none.
 */
public class ValueConstraintResourceTest extends AbstractRestTest {

  private static final String FIXTURES = "value-constraints/definitions/";

  /** SHA-256 of the frozen fixtures. A changed byte means the fixtures are no longer the frozen set. */
  private static final Map<String, String> FIXTURE_DIGESTS = Map.of(
      "text.json", "b28a11c1f50014429aa6af35834791269d81d08f88337fc2eb2a9dc148ab15f2",
      "numeric.json", "0dc027c82200795807e751de0b7909b54f042b683d5337102a5ffbe0e9a6425e",
      "branch.json", "7f038a2428748114477b201ddbcf0e5228c4fd2b58976ebad707173f6a603052");

  private static final String TEXT_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";
  private static final String DRAFT_ID = "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000011";
  private static final String LOCAL_UUID = "20000000-0000-4000-8000-000000000001";
  private static final String FIELD_IRI = "https://repo.metadatacenter.org/template-fields/10000000-0000-4000-8000-000000000001";

  private final Map<String, JsonNode> fixtures = new LinkedHashMap<>();
  private MongoDatabase database;
  private String collectionName;
  private ValueConstraintService<String, JsonNode> service;
  private String localId;
  private String authHeaderTestUser2;
  private CedarUser user2;
  private List<CedarUserRole> user2Roles;
  private List<String> user2Permissions;

  @BeforeAll
  public void seed() throws Exception {
    CedarConfig config = TestUtil.getCedarConfig();
    MongoConfig mongoConfig = config.getArtifactServerConfig();
    MongoClient client = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient();
    database = client.getDatabase(mongoConfig.getDatabaseName());
    collectionName = mongoConfig.getMongoCollectionName(CedarResourceType.VALUE_CONSTRAINT);
    Assertions.assertEquals("value-constraints", collectionName);
    service = new ValueConstraintServiceMongoDB(client, mongoConfig.getDatabaseName(), collectionName);

    for (String name : List.of("text.json", "numeric.json", "branch.json")) {
      JsonNode fixture = JsonMapper.STRICT_MAPPER.readTree(fixtureBytes(name));
      fixtures.put(fixture.get(LinkedData.ID).asText(), fixture);
      service.createValueConstraintWithRevision(fixture.deepCopy());
    }
    ObjectNode draft = fixtures.get(TEXT_ID).deepCopy();
    draft.put(LinkedData.ID, DRAFT_ID);
    draft.put("pav:version", "1.3.0");
    draft.put("bibo:status", "bibo:draft");
    service.createValueConstraintWithRevision(draft);

    // A copy under this deployment's own prefix, so the bare UUID on the typed route resolves to it.
    localId = linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, LOCAL_UUID);
    ObjectNode local = fixtures.get(TEXT_ID).deepCopy();
    local.put(LinkedData.ID, localId);
    service.createValueConstraintWithRevision(local);

    user2 = TestAuthUtil.getTestUser2(config);
    user2Roles = new ArrayList<>(user2.getRoles());
    user2Permissions = new ArrayList<>(user2.getPermissions());
    authHeaderTestUser2 = TestAuthUtil.getTestUser2AuthHeader(config);
    grantUser2(CedarPermission.VALUE_CONSTRAINT_READ, CedarPermission.VALUE_CONSTRAINT_CREATE,
        CedarPermission.VALUE_CONSTRAINT_UPDATE, CedarPermission.VALUE_CONSTRAINT_DELETE,
        CedarPermission.WRITE_NOT_WRITABLE_NODE);
  }

  @AfterAll
  public void unseed() {
    if (user2 != null) {
      TestAuthUtil.getInMemoryUserService(TestUtil.getCedarConfig())
          .replaceRolesAndPermissions(user2.getResourceId(), user2Roles, user2Permissions);
    }
    if (database != null) {
      database.getCollection(collectionName).deleteMany(new org.bson.Document());
      database.getCollection(collectionName + "_revision_history").deleteMany(new org.bson.Document());
    }
  }

  private void grantUser2(CedarPermission... permissions) {
    List<String> granted = new ArrayList<>(user2Permissions);
    for (CedarPermission permission : permissions) {
      granted.add(permission.getPermissionName());
    }
    TestAuthUtil.getInMemoryUserService(TestUtil.getCedarConfig())
        .replaceRolesAndPermissions(user2.getResourceId(), user2Roles, granted);
  }

  private static byte[] fixtureBytes(String name) throws IOException {
    try (InputStream in = ValueConstraintResourceTest.class.getClassLoader().getResourceAsStream(FIXTURES + name)) {
      Assertions.assertNotNull(in, "missing fixture " + name);
      return in.readAllBytes();
    }
  }

  private String route() {
    return baseTestUrl + "/value-constraints";
  }

  private String route(String id) {
    return route() + "/" + URLEncoder.encode(id, StandardCharsets.UTF_8);
  }

  private Invocation.Builder asUser2(String url) {
    return testClient.target(url).request().header(AUTHORIZATION, authHeaderTestUser2);
  }

  private static JsonNode body(Response response) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class));
  }

  private long storedCount() {
    return database.getCollection(collectionName).countDocuments();
  }

  @Test
  public void theFixturesAreTheFrozenSet() throws Exception {
    MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
    for (Map.Entry<String, String> digest : FIXTURE_DIGESTS.entrySet()) {
      Assertions.assertEquals(digest.getValue(), HexFormat.of().formatHex(sha256.digest(fixtureBytes(digest.getKey()))),
          digest.getKey());
    }
  }

  @Test
  public void eachFixtureReadsBackByItsFullIri() throws Exception {
    for (Map.Entry<String, JsonNode> fixture : fixtures.entrySet()) {
      Response response = asUser2(route(fixture.getKey())).accept(MediaType.APPLICATION_JSON).get();
      Assertions.assertEquals(200, response.getStatus(), fixture.getKey());
      Assertions.assertNotNull(response.getHeaderString(HttpHeaders.ETAG), "a read carries the revision as an ETag");
      Assertions.assertEquals(fixture.getValue(), body(response), "the read returned a document other than the stored one");
    }
  }

  @Test
  public void theBareUuidResolvesUnderThisDeploymentsPrefix() throws Exception {
    Response response = asUser2(route() + "/" + LOCAL_UUID).accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(200, response.getStatus());
    Assertions.assertEquals(localId, body(response).get(LinkedData.ID).asText());
  }

  /** Runs the checks while test user 2 holds no value-constraint permission, then restores the grant. */
  private void withoutValueConstraintPermissions(Runnable checks) {
    Set<String> withheld = Set.of(CedarPermission.VALUE_CONSTRAINT_READ.getPermissionName(),
        CedarPermission.VALUE_CONSTRAINT_CREATE.getPermissionName(),
        CedarPermission.VALUE_CONSTRAINT_UPDATE.getPermissionName(),
        CedarPermission.VALUE_CONSTRAINT_DELETE.getPermissionName(),
        CedarPermission.WRITE_NOT_WRITABLE_NODE.getPermissionName());
    List<String> stripped = new ArrayList<>(user2Permissions);
    stripped.removeAll(withheld);
    TestAuthUtil.getInMemoryUserService(TestUtil.getCedarConfig())
        .replaceRolesAndPermissions(user2.getResourceId(), List.of(), stripped);
    try {
      checks.run();
    } finally {
      grantUser2(CedarPermission.VALUE_CONSTRAINT_READ, CedarPermission.VALUE_CONSTRAINT_CREATE,
          CedarPermission.VALUE_CONSTRAINT_UPDATE, CedarPermission.VALUE_CONSTRAINT_DELETE,
          CedarPermission.WRITE_NOT_WRITABLE_NODE);
    }
  }

  @Test
  public void aReadNeedsTheValueConstraintReadPermission() {
    withoutValueConstraintPermissions(() -> {
      for (String url : List.of(route(TEXT_ID), route(TEXT_ID) + "?exact_version=1.2.2", route())) {
        Response response = asUser2(url).accept(MediaType.APPLICATION_JSON).get();
        Assertions.assertEquals(403, response.getStatus(), url);
        response.close();
      }
    });
  }

  @Test
  public void aReadWithoutAUserIsUnauthorized() {
    for (String url : List.of(route(TEXT_ID), route(TEXT_ID) + "?exact_version=1.2.2", route())) {
      Response response = testClient.target(url).request().accept(MediaType.APPLICATION_JSON).get();
      Assertions.assertEquals(401, response.getStatus(), url);
      response.close();
    }
  }

  @Test
  public void anUnknownIdentifierIsNotFound() throws Exception {
    Response response = asUser2(route("https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000099"))
        .accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(404, response.getStatus());
    Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND.getValue(), body(response).path("errorKey").asText());
  }

  @Test
  public void theTypedRoutesDoNotCross() {
    Response fieldIriOnValueConstraintRoute = asUser2(route(FIELD_IRI)).accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(404, fieldIriOnValueConstraintRoute.getStatus(),
        "a field identifier must not resolve on the value-constraint route");
    fieldIriOnValueConstraintRoute.close();

    String fieldRoute = TestUtil.getResourceUrlRoute(baseTestUrl, CedarResourceType.FIELD) + "/"
        + URLEncoder.encode(TEXT_ID, StandardCharsets.UTF_8);
    Response valueConstraintOnFieldRoute = testClient.target(fieldRoute).request()
        .header(AUTHORIZATION, authHeaderTestUser1).accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(404, valueConstraintOnFieldRoute.getStatus(),
        "a value constraint must not be found in the field collection");
    valueConstraintOnFieldRoute.close();
  }

  @Test
  public void aYamlReadStatesTheStoredModel() throws Exception {
    ValueConstraintArtifact stored = new JsonValueConstraintReader()
        .readValueConstraintArtifact((ObjectNode) fixtures.get(TEXT_ID).deepCopy());
    for (boolean compact : List.of(false, true)) {
      Response response = asUser2(route(TEXT_ID) + "?compact=" + compact).accept("application/yaml").get();
      Assertions.assertEquals(200, response.getStatus());
      Assertions.assertTrue(response.getMediaType().toString().contains("yaml"), response.getMediaType().toString());
      String etag = response.getHeaderString(HttpHeaders.ETAG);
      Assertions.assertNotNull(etag);
      String yaml = response.readEntity(String.class);
      ValueConstraintArtifact read = new YamlValueConstraintReader(compact)
          .readValueConstraintArtifact(ArtifactSourceParser.yaml(yaml));
      if (compact) {
        // The compact form omits what the system records, so compare the definition the author states.
        Assertions.assertEquals(stored.jsonLdId(), read.jsonLdId());
        Assertions.assertEquals(stored.name(), read.name());
        Assertions.assertEquals(stored.rules(), read.rules());
      } else {
        Assertions.assertEquals(new JsonValueConstraintRenderer().renderValueConstraintArtifact(stored),
            new JsonValueConstraintRenderer().renderValueConstraintArtifact(read),
            "the full YAML must state the stored document exactly");
      }
    }
  }

  @Test
  public void aConditionalReadOfTheCurrentRepresentationIsNotModified() {
    for (String accept : List.of(MediaType.APPLICATION_JSON, "application/yaml")) {
      Response first = asUser2(route(TEXT_ID)).accept(accept).get();
      String etag = first.getHeaderString(HttpHeaders.ETAG);
      first.close();
      Response again = asUser2(route(TEXT_ID)).accept(accept).header(HttpHeaders.IF_NONE_MATCH, etag).get();
      Assertions.assertEquals(304, again.getStatus(), accept);
      Assertions.assertEquals(etag, again.getHeaderString(HttpHeaders.ETAG), accept);
      again.close();
      Response stale = asUser2(route(TEXT_ID)).accept(accept).header(HttpHeaders.IF_NONE_MATCH, "\"999\"").get();
      Assertions.assertEquals(200, stale.getStatus(), accept);
      stale.close();
    }
    Response exact = asUser2(route(TEXT_ID) + "?exact_version=1.2.2").accept(MediaType.APPLICATION_JSON)
        .header(HttpHeaders.IF_NONE_MATCH, "*").get();
    Assertions.assertEquals(304, exact.getStatus());
    exact.close();
  }

  @Test
  public void theExactPublishedVersionResolves() throws Exception {
    Response response = asUser2(route(TEXT_ID) + "?exact_version=1.2.2").accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(200, response.getStatus());
    Assertions.assertNotNull(response.getHeaderString(HttpHeaders.ETAG));
    Assertions.assertEquals(fixtures.get(TEXT_ID), body(response));
  }

  @ParameterizedTest
  @ValueSource(strings = {"1.2.3", "1.2", "latest", "draft", "01.2.2", "1.2.2-rc1", ""})
  public void anyOtherVersionIsNotFound(String version) throws Exception {
    Response response = asUser2(route(TEXT_ID) + "?exact_version=" + URLEncoder.encode(version, StandardCharsets.UTF_8))
        .accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(404, response.getStatus(), version);
    Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND.getValue(), body(response).path("errorKey").asText());
  }

  @Test
  public void staleAndConflictingSelectorsNeverReturnAnOrdinaryRead() {
    for (String query : List.of("version=1.2.2", "version=", "version=latest&exact_version=1.2.2",
        "exact_version=1.2.2&exact_version=1.2.2", "exact_version=1.2.2&exact_version=")) {
      try (Response result = asUser2(route(TEXT_ID) + "?" + query).accept(MediaType.APPLICATION_JSON).get()) {
        Assertions.assertEquals(404, result.getStatus(), query);
      }
    }
  }

  @Test
  public void aDraftNeverResolvesAsAnExactVersion() throws Exception {
    Response byId = asUser2(route(DRAFT_ID)).accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(200, byId.getStatus(), "the draft is readable by identifier");
    byId.close();

    Response exact = asUser2(route(DRAFT_ID) + "?exact_version=1.3.0").accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(404, exact.getStatus(), "a draft must never answer an exact-version read");
    exact.close();
  }

  @Test
  public void unknownAndCrossTypedExactReadsAnswerTheSameNotFound() throws Exception {
    Response unknown = asUser2(route("https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000099")
        + "?exact_version=1.2.2").accept(MediaType.APPLICATION_JSON).get();
    Response wrongKind = asUser2(route(FIELD_IRI) + "?exact_version=1.2.2").accept(MediaType.APPLICATION_JSON).get();
    Response draft = asUser2(route(DRAFT_ID) + "?exact_version=1.3.0").accept(MediaType.APPLICATION_JSON).get();
    for (Response response : List.of(unknown, wrongKind, draft)) {
      Assertions.assertEquals(404, response.getStatus());
      JsonNode error = body(response);
      Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_FOUND.getValue(), error.path("errorKey").asText());
      Assertions.assertEquals("No published value constraint revision has this identifier and version",
          error.path("message").asText());
    }
  }

  @Test
  public void anExactReadIsServedAsJsonOnly() {
    Response response = asUser2(route(TEXT_ID) + "?exact_version=1.2.2").accept("application/yaml").get();
    Assertions.assertEquals(406, response.getStatus());
    response.close();
  }

  @Test
  public void theListingCountsAndSummarizesTheCollection() throws Exception {
    Response response = asUser2(route() + "?summary=true").accept(MediaType.APPLICATION_JSON).get();
    Assertions.assertEquals(200, response.getStatus());
    JsonNode page = body(response);
    Assertions.assertEquals(5, page.get("totalCount").asInt());
    Set<String> ids = new TreeSet<>();
    for (JsonNode artifact : page.get("artifacts")) {
      ids.add(artifact.get(LinkedData.ID).asText());
      Set<String> keys = new TreeSet<>();
      artifact.fieldNames().forEachRemaining(keys::add);
      keys.removeAll(Set.of(LinkedData.ID, "schema:name", "schema:description"));
      Assertions.assertEquals(Set.of(), keys, "a summary carries only the summary fields");
    }
    Set<String> expected = new TreeSet<>(fixtures.keySet());
    expected.add(DRAFT_ID);
    expected.add(localId);
    Assertions.assertEquals(expected, ids);
  }

  @Test
  public void everyWriteIsRefusedWithoutTouchingTheStore() throws Exception {
    JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
        Map.of("definitionWrites", false));
    try {
      long count = storedCount();
      ArtifactWithRevision<JsonNode> before = service.findValueConstraintWithRevision(TEXT_ID);
      String document = fixtures.get(TEXT_ID).toString();

      Map<String, Response> refusals = new LinkedHashMap<>();
      refusals.put("create", asUser2(route()).post(Entity.json(document)));
      refusals.put("create of garbage", asUser2(route()).post(Entity.json("{not json")));
      refusals.put("replace", asUser2(route(TEXT_ID)).put(Entity.json(document)));
      refusals.put("delete", asUser2(route(TEXT_ID)).delete());
      refusals.put("version predecessor", asUser2(route(TEXT_ID) + "/version-predecessor").put(Entity.json("{}")));
      Map<String, CedarErrorKey> keys = Map.of(
          "create", CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED,
          "create of garbage", CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED,
          "replace", CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED,
          "delete", CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED,
          "version predecessor", CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED);
      Map<String, String> reasons = Map.of(
          "create", "definitionWritesDisabled",
          "create of garbage", "definitionWritesDisabled",
          "replace", "definitionWritesDisabled",
          "delete", "definitionWritesDisabled",
          "version predecessor", "lifecycleUnavailable");

      for (Map.Entry<String, Response> refusal : refusals.entrySet()) {
        Response response = refusal.getValue();
        Assertions.assertEquals("version predecessor".equals(refusal.getKey()) ? 405 : 403, response.getStatus(), refusal.getKey());
        JsonNode error = body(response);
        Assertions.assertEquals(keys.get(refusal.getKey()).getValue(), error.path("errorKey").asText(), refusal.getKey());
        Assertions.assertEquals(reasons.get(refusal.getKey()), error.path("errorReasonKey").asText(),
            refusal.getKey());
      }

      Assertions.assertEquals(count, storedCount(), "a refused write changed the number of stored documents");
      ArtifactWithRevision<JsonNode> after = service.findValueConstraintWithRevision(TEXT_ID);
      Assertions.assertEquals(before.revision(), after.revision(), "a refused write moved the revision");
      Assertions.assertEquals(before.content(), after.content(), "a refused write changed the document");
    } finally {
      JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
          Map.of("definitionWrites", true));
    }
  }

  @Test
  public void aWriteWithoutThePermissionIsForbiddenBeforeTheSwitchIsConsulted() {
    String document = fixtures.get(TEXT_ID).toString();
    withoutValueConstraintPermissions(() -> {
      List<Response> responses = List.of(
          asUser2(route()).post(Entity.json(document)),
          asUser2(route(TEXT_ID)).put(Entity.json(document)),
          asUser2(route("https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000099"))
              .put(Entity.json(document)),
          asUser2(route(TEXT_ID)).delete(),
          asUser2(route(TEXT_ID) + "/version-predecessor").put(Entity.json("{}")));
      for (Response response : responses) {
        Assertions.assertEquals(403, response.getStatus());
        String entity = response.readEntity(String.class);
        for (String reason : List.of("definitionWritesDisabled", "referenceCheckUnavailable", "lifecycleUnavailable")) {
          Assertions.assertFalse(entity.contains(reason), "an unauthorized caller must not learn " + reason);
        }
      }
    });
  }

  @Test
  public void aWriteWithoutAUserIsUnauthorized() {
    String document = fixtures.get(TEXT_ID).toString();
    List<Response> responses = List.of(
        testClient.target(route()).request().post(Entity.json(document)),
        testClient.target(route(TEXT_ID)).request().put(Entity.json(document)),
        testClient.target(route(TEXT_ID)).request().delete());
    for (Response response : responses) {
      Assertions.assertEquals(401, response.getStatus());
      response.close();
    }
  }
}
