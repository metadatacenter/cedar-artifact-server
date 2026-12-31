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
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.rest.AbstractRestTest;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.config.CedarConfig;
import org.metadatacenter.config.MongoConfig;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.validation.CedarValidator;
import org.metadatacenter.server.dao.ArtifactWithRevision;
import org.metadatacenter.server.service.ValueConstraintService;
import org.metadatacenter.server.service.mongodb.ValueConstraintServiceMongoDB;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;

/**
 * The two trusted lifecycle transitions of a standalone value constraint against the embedded store: publication
 * of a draft and creation of a successor draft. Each refusal is checked to leave the store unchanged, each stored
 * document to read back through the artifact library and pass the validator, and a published revision to stay
 * immutable afterwards. The test client authenticates every request with the internal service key, as the public
 * resource server does.
 */
public class ValueConstraintLifecycleTest extends AbstractRestTest {

  private static final String FIXTURES = "value-constraints/definitions/";
  private static final String YAML = "application/yaml";
  private static final String TRANSITION = "value_constraint_transition";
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
  }

  @AfterAll
  public void unprovision() {
    if (database != null) {
      clearTestDocuments();
    }
  }

  @BeforeEach
  public void enableDefinitionWrites() {
    definitionWrites(true);
  }

  @AfterEach
  public void restoreConfiguredFeatures() {
    definitionWrites(true);
  }

  private static void definitionWrites(boolean enabled) {
    try {
      JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
          Map.of("definitionWrites", enabled));
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private void clearTestDocuments() {
    database.getCollection(collectionName).deleteMany(new org.bson.Document());
    database.getCollection(collectionName + "_revision_history").deleteMany(new org.bson.Document());
  }

  // ------------------------------------------------------------------------------------------------- helpers

  private static String fixture(String name) throws IOException {
    try (InputStream in = ValueConstraintLifecycleTest.class.getClassLoader().getResourceAsStream(FIXTURES + name)) {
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
    return testClient.target(url).request(MediaType.APPLICATION_JSON).header(AUTHORIZATION, authHeaderTestUser1);
  }

  private static JsonNode json(Response response) throws IOException {
    response.bufferEntity();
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

  private static void assertStatus(int expected, Response response) {
    response.bufferEntity();
    if (response.getStatus() != expected) {
      Assertions.fail("expected " + expected + " but was " + response.getStatus() + ": "
          + response.readEntity(String.class));
    }
  }

  private static String reason(Response response) throws IOException {
    return json(response).path("errorReasonKey").asText();
  }

  /** The refusal has the status and reason, and the store holds what it held before. */
  private void assertRefused(Response response, int status, String reason, long countBefore, String id,
                             JsonNode before) throws IOException {
    assertStatus(status, response);
    Assertions.assertEquals(reason, reason(response), response.readEntity(String.class));
    Assertions.assertEquals(countBefore, storedCount(), "a refused transition changed the number of documents");
    if (id != null) {
      Assertions.assertEquals(before, stored(id), "a refused transition changed the stored document");
    }
  }

  private static void assertModelAndValidity(JsonNode stored) throws Exception {
    ValueConstraintArtifact model = new JsonValueConstraintReader()
        .readValueConstraintArtifact((ObjectNode) stored.deepCopy());
    Assertions.assertEquals(stored, new JsonValueConstraintRenderer().renderValueConstraintArtifact(model),
        "the stored document must be the artifact library's own rendering");
    Assertions.assertTrue(new CedarValidator().validateValueConstraint(stored).canSave(),
        "the stored document must pass the validator");
  }

  /** A stored draft and the ETag of its revision. */
  private record Draft(JsonNode document, String etag) {
    String id() {
      return document.path(LinkedData.ID).asText();
    }
  }

  private Draft createDraft(String body, String contentType) throws IOException {
    Response response = asAuthor(route()).post(Entity.entity(body, contentType));
    assertStatus(201, response);
    return new Draft(json(response), response.getHeaderString(HttpHeaders.ETAG));
  }

  private Draft createTextDraft() throws IOException {
    return createDraft(newDraftJson().toString(), MediaType.APPLICATION_JSON);
  }

  /** The draft as a publisher sends it once frozen: published at the version, and nothing else changed. */
  private static ObjectNode publication(JsonNode draft, String version) {
    ObjectNode body = draft.deepCopy();
    body.put("bibo:status", "bibo:published");
    body.put("pav:version", version);
    return body;
  }

  private Response publish(String id, String etag, JsonNode body) {
    Invocation.Builder builder = asAuthor(route(id) + "?" + TRANSITION + "=publish");
    if (etag != null) {
      builder = builder.header(HttpHeaders.IF_MATCH, etag);
    }
    return builder.put(Entity.json(body.toString()));
  }

  private JsonNode publishText(String version) throws Exception {
    Draft draft = createTextDraft();
    Response response = publish(draft.id(), draft.etag(), publication(draft.document(), version));
    assertStatus(200, response);
    return json(response);
  }

  private static ObjectNode successorBody(String previousId, String version) throws IOException {
    ObjectNode body = newDraftJson();
    body.put("pav:version", version);
    body.put("pav:previousVersion", previousId);
    return body;
  }

  private Response createSuccessor(JsonNode body) {
    return asAuthor(route() + "?" + TRANSITION + "=successor").post(Entity.json(body.toString()));
  }

  // ---------------------------------------------------------------------------------------------- publication

  @Test
  public void aDraftIsPublishedAtTheStatedVersion() throws Exception {
    Draft draft = createTextDraft();
    Response response = publish(draft.id(), draft.etag(), publication(draft.document(), "1.2.2"));
    assertStatus(200, response);
    String etag = response.getHeaderString(HttpHeaders.ETAG);
    Assertions.assertNotNull(etag);
    Assertions.assertNotEquals(draft.etag(), etag);
    Assertions.assertEquals("true", response.getHeaderString("CEDAR-Validation-Status"));

    JsonNode published = json(response);
    JsonNode stored = stored(draft.id());
    Assertions.assertEquals(published, stored, "the response must be the stored document");
    Assertions.assertEquals(draft.id(), stored.path(LinkedData.ID).asText(), "publication keeps the identity");
    Assertions.assertEquals("bibo:published", stored.path("bibo:status").asText());
    Assertions.assertEquals("1.2.2", stored.path("pav:version").asText());
    Assertions.assertEquals(draft.document().get("pav:createdOn"), stored.get("pav:createdOn"));
    Assertions.assertEquals(draft.document().get("pav:createdBy"), stored.get("pav:createdBy"));
    Assertions.assertEquals(draft.document().get("_valueConstraints"), stored.get("_valueConstraints"));
    assertModelAndValidity(stored);

    Response exact = asAuthor(route(draft.id()) + "?exact_version=1.2.2").get();
    assertStatus(200, exact);
    Assertions.assertEquals(stored, json(exact), "the exact published revision is readable by version");
  }

  @Test
  public void aPublicationNeedsTheCurrentRevision() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();
    ObjectNode body = publication(draft.document(), "1.0.0");

    assertStatus(428, publish(draft.id(), null, body));
    Assertions.assertEquals(draft.document(), stored(draft.id()));

    ObjectNode renamed = draft.document().deepCopy();
    renamed.put("schema:name", "Renamed");
    Response edit = asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json(renamed.toString()));
    assertStatus(200, edit);
    JsonNode afterEdit = stored(draft.id());

    assertStatus(412, publish(draft.id(), draft.etag(), body));
    Assertions.assertEquals(afterEdit, stored(draft.id()), "a stale publication changed the draft");
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void aPublicationMayNotChangeTheDraftsContent() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();

    ObjectNode renamed = publication(draft.document(), "1.0.0");
    renamed.put("schema:name", "Another name");
    assertRefused(publish(draft.id(), draft.etag(), renamed), 400, "existingContentChanged", count, draft.id(),
        draft.document());

    ObjectNode loosened = publication(draft.document(), "1.0.0");
    ((ObjectNode) loosened.get("_valueConstraints")).put("maxLength", 99);
    assertRefused(publish(draft.id(), draft.etag(), loosened), 400, "existingContentChanged", count, draft.id(),
        draft.document());

    ObjectNode dropped = publication(draft.document(), "1.0.0");
    ((ObjectNode) dropped.get("_valueConstraints")).remove("regex");
    assertRefused(publish(draft.id(), draft.etag(), dropped), 400, "existingContentChanged", count, draft.id(),
        draft.document());
  }

  @Test
  public void aPublicationNeedsAPublishedLifecycleAndAValidVersion() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();

    ObjectNode stillDraft = draft.document().deepCopy();
    stillDraft.put("pav:version", "1.0.0");
    assertRefused(publish(draft.id(), draft.etag(), stillDraft), 400, "publishedStatusRequired", count, draft.id(),
        draft.document());

    for (String version : List.of("latest", "1.0", "01.0.0", "1.0.0-SNAPSHOT")) {
      assertRefused(publish(draft.id(), draft.etag(), publication(draft.document(), version)), 400,
          "invalidVersion", count, draft.id(), draft.document());
    }
    assertRefused(publish(draft.id(), draft.etag(), publication(draft.document(), "0.0.0")), 400,
        "versionBelowDraft", count, draft.id(), draft.document());

    ObjectNode linked = publication(draft.document(), "1.0.0");
    linked.put("pav:previousVersion", PUBLISHED_ID);
    assertRefused(publish(draft.id(), draft.etag(), linked), 400, "lifecycleLinkChanged", count, draft.id(),
        draft.document());

    ObjectNode moved = publication(draft.document(), "1.0.0");
    moved.put(LinkedData.ID, linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT));
    assertStatus(400, publish(draft.id(), draft.etag(), moved));
    Assertions.assertEquals(draft.document(), stored(draft.id()));
  }

  @Test
  public void aFloatingTermBlocksPublication() throws Exception {
    String floating = fixture("branch.minimal.yaml").replaceAll("(?m)^ {6}version:\\n(?: {8}[^\\n]*\\n)+", "\n");
    Assertions.assertFalse(floating.contains("declaredVersion"), floating);
    Draft draft = createDraft(floating, YAML);
    long count = storedCount();
    Response response = publish(draft.id(), draft.etag(), publication(draft.document(), "1.0.0"));
    assertStatus(400, response);
    Assertions.assertTrue(Set.of("unpinnedTerminology", "notAFrozenPublication").contains(reason(response)),
        response.readEntity(String.class));
    Assertions.assertEquals(draft.document(), stored(draft.id()), "a blocked publication changed the draft");
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void aStoredPinCanNotChangeOnPublication() throws Exception {
    Draft draft = createDraft(fixture("branch.minimal.yaml"), YAML);
    long count = storedCount();
    ObjectNode repinned = publication(draft.document(), "1.0.0");
    JsonNode version = repinned.at("/_valueConstraints/values/0/version");
    Assertions.assertTrue(version.isObject(), "the branch fixture is pinned: " + repinned);
    ((ObjectNode) version).put("id", "b".repeat(64));
    assertRefused(publish(draft.id(), draft.etag(), repinned), 400, "existingContentChanged", count, draft.id(),
        draft.document());
  }

  @Test
  public void onlyReviewedExplicitCurrentOperandsCanRemainUnpinned() throws Exception {
    String floating = fixture("branch.minimal.yaml").replaceAll("(?m)^ {6}version:\\n(?: {8}[^\\n]*\\n)+", "\n");
    for (String source : List.of("GAZ", "HHEARVS", "CL")) {
      String yaml = floating.replace("acronym: CL", "acronym: " + source);
      Draft draft = createDraft(yaml, YAML);
      ObjectNode candidate = publication(draft.document(), "1.0.0");
      assertStatus(400, publish(draft.id(), draft.etag(), candidate));
      ObjectNode operand = (ObjectNode) candidate.at("/_valueConstraints/values/0");
      operand.put("sourceSystem", "bioportal-current");
      ObjectNode wrongPin = candidate.deepCopy();
      ((ObjectNode) wrongPin.at("/_valueConstraints/values/0")).putObject("version").put("id", "a".repeat(64));
      assertStatus(400, publish(draft.id(), draft.etag(), wrongPin));
      Assertions.assertEquals(draft.document(), stored(draft.id()));
      if ("CL".equals(source)) {
        assertStatus(400, publish(draft.id(), draft.etag(), candidate));
        Assertions.assertEquals(draft.document(), stored(draft.id()));
      } else {
        assertStatus(200, publish(draft.id(), draft.etag(), candidate));
        JsonNode persisted = stored(draft.id());
        Assertions.assertEquals(candidate.get("_valueConstraints"), persisted.get("_valueConstraints"));
        assertModelAndValidity(persisted);
      }
    }
  }

  @Test
  public void aPinnedDraftIsPublishedWithItsPinsIntact() throws Exception {
    Draft draft = createDraft(fixture("branch.minimal.yaml"), YAML);
    Response response = publish(draft.id(), draft.etag(), publication(draft.document(), "1.0.0"));
    assertStatus(200, response);
    JsonNode stored = stored(draft.id());
    Assertions.assertEquals(draft.document().get("_valueConstraints"), stored.get("_valueConstraints"));
    assertModelAndValidity(stored);
  }

  @Test
  public void aPublishedRevisionStaysImmutable() throws Exception {
    JsonNode published = publishText("2.0.0");
    String id = published.path(LinkedData.ID).asText();
    long count = storedCount();
    Response read = asAuthor(route(id)).get();
    String etag = read.getHeaderString(HttpHeaders.ETAG);
    read.close();

    Response again = publish(id, etag, publication(published, "2.0.0"));
    assertRefused(again, 400, "alreadyPublished", count, id, published);
    Assertions.assertEquals(etag, again.getHeaderString(HttpHeaders.ETAG),
        "the refusal names the published revision, so a publisher can reconcile its records");
    Assertions.assertEquals("2.0.0", json(again).path("parameters").path("version").asText());

    Response later = publish(id, etag, publication(published, "3.0.0"));
    assertRefused(later, 400, "alreadyPublished", count, id, published);

    ObjectNode restored = published.deepCopy();
    restored.put("bibo:status", "bibo:draft");
    Response restore = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).put(Entity.json(restored.toString()));
    assertStatus(400, restore);
    Assertions.assertEquals(CedarErrorKey.PUBLISHED_ARTIFACT_CAN_NOT_BE_CHANGED.getValue(),
        json(restore).path("errorKey").asText());
    Assertions.assertEquals(published, stored(id));

    ObjectNode edited = published.deepCopy();
    edited.put("schema:name", "Edited");
    Response edit = asAuthor(route(id)).header(HttpHeaders.IF_MATCH, etag).put(Entity.json(edited.toString()));
    assertStatus(400, edit);
    Assertions.assertEquals(published, stored(id));

    Response delete = asAuthor(route(id)).delete();
    assertStatus(428, delete);
    Assertions.assertEquals(published, stored(id));
  }

  @Test
  public void anOrdinaryReplacementCanNotPublish() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();
    Response response = asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json(publication(draft.document(), "1.0.0").toString()));
    assertRefused(response, 400, "lifecycleChangeRefused", count, draft.id(), draft.document());
  }

  @Test
  public void aPublicationOfAnAbsentDraftIsNotFound() throws Exception {
    long count = storedCount();
    String absent = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = publication(newDraftJson(), "1.0.0");
    body.put(LinkedData.ID, absent);
    assertStatus(404, publish(absent, "\"1\"", body));
    Assertions.assertEquals(count, storedCount());
  }

  // ------------------------------------------------------------------------------------------------ successor

  @Test
  public void aSuccessorFollowsAPublishedRevisionAtAFreshIdentity() throws Exception {
    JsonNode predecessor = publishText("1.2.2");
    String previousId = predecessor.path(LinkedData.ID).asText();

    Response response = createSuccessor(successorBody(previousId, "1.3.0"));
    assertStatus(201, response);
    Assertions.assertNotNull(response.getHeaderString(HttpHeaders.ETAG));
    JsonNode successor = json(response);
    String id = successor.path(LinkedData.ID).asText();
    Assertions.assertNotEquals(previousId, id, "a successor has its own identity");
    Assertions.assertTrue(id.startsWith(linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "")));
    Assertions.assertTrue(response.getLocation().toString().endsWith(id.substring(id.lastIndexOf('/') + 1)));
    Assertions.assertEquals("bibo:draft", successor.path("bibo:status").asText());
    Assertions.assertEquals("1.3.0", successor.path("pav:version").asText());
    Assertions.assertEquals(previousId, successor.path("pav:previousVersion").asText());
    Assertions.assertEquals(successor, stored(id));
    assertModelAndValidity(stored(id));
    Assertions.assertEquals(predecessor, stored(previousId), "creating a successor leaves the predecessor intact");

    // The successor is then published above its predecessor, keeping its link.
    Response published = publish(id, response.getHeaderString(HttpHeaders.ETAG), publication(successor, "1.3.0"));
    assertStatus(200, published);
    Assertions.assertEquals(previousId, stored(id).path("pav:previousVersion").asText());
    Assertions.assertEquals(predecessor, stored(previousId));
  }

  private Response createSuccessorAt(String id, JsonNode body) {
    return asAuthor(route(id) + "?" + TRANSITION + "=successor").put(Entity.json(body.toString()));
  }

  private static ObjectNode successorBodyAt(String id, String previousId, String version) throws IOException {
    return successorBody(previousId, version).put(LinkedData.ID, id);
  }

  /**
   * The resource server creates a successor at the identity its caller chose, by PUT with the successor transition.
   * A repeat of that request, as after a lost answer, finds the identity taken and changes nothing, and the
   * predecessor can not gain a second successor at another identity.
   */
  @Test
  public void aSuccessorIsCreatedAtAChosenIdentityAndARepeatFindsItTaken() throws Exception {
    JsonNode predecessor = publishText("1.2.2");
    String previousId = predecessor.path(LinkedData.ID).asText();
    String chosen = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = successorBodyAt(chosen, previousId, "1.3.0");

    Response response = createSuccessorAt(chosen, body);
    assertStatus(201, response);
    Assertions.assertNotNull(response.getHeaderString(HttpHeaders.ETAG));
    JsonNode successor = json(response);
    Assertions.assertEquals(chosen, successor.path(LinkedData.ID).asText());
    Assertions.assertTrue(response.getLocation().toString().endsWith(URLEncoder.encode(chosen, StandardCharsets.UTF_8)),
        response.getLocation().toString());
    Assertions.assertEquals("bibo:draft", successor.path("bibo:status").asText());
    Assertions.assertEquals("1.3.0", successor.path("pav:version").asText());
    Assertions.assertEquals(previousId, successor.path("pav:previousVersion").asText());
    Assertions.assertEquals(successor, stored(chosen));
    assertModelAndValidity(stored(chosen));
    Assertions.assertEquals(predecessor, stored(previousId), "creating a successor leaves the predecessor intact");

    long count = storedCount();
    Response repeated = createSuccessorAt(chosen, body);
    assertStatus(409, repeated);
    Assertions.assertEquals(CedarErrorKey.NODE_ALREADY_PRESENT.getValue(), json(repeated).path("errorKey").asText());
    Assertions.assertEquals(count, storedCount());
    Assertions.assertEquals(successor, stored(chosen), "a repeated create leaves the successor as it was");

    String other = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    assertRefused(createSuccessorAt(other, successorBodyAt(other, previousId, "2.0.0")), 409, "successorExists",
        count, previousId, predecessor);

    // The draft at the chosen identity is then published above its predecessor, keeping its link.
    Response published = publish(chosen, response.getHeaderString(HttpHeaders.ETAG), publication(successor, "1.3.0"));
    assertStatus(200, published);
    Assertions.assertEquals(previousId, stored(chosen).path("pav:previousVersion").asText());
  }

  /** A successor at a chosen identity asserts that nothing is stored there; it never replaces or names a revision. */
  @Test
  public void aSuccessorAtAChosenIdentityIsRefusedWhenItCanNotBeANewDraft() throws Exception {
    JsonNode predecessor = publishText("1.2.2");
    String previousId = predecessor.path(LinkedData.ID).asText();
    long count = storedCount();
    String chosen = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);

    Response withIfMatch = asAuthor(route(chosen) + "?" + TRANSITION + "=successor").header(HttpHeaders.IF_MATCH, "\"1\"")
        .put(Entity.json(successorBodyAt(chosen, previousId, "1.3.0").toString()));
    assertStatus(412, withIfMatch);
    String other = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    assertStatus(400, createSuccessorAt(chosen, successorBodyAt(other, previousId, "1.3.0")));
    String field = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.FIELD);
    assertStatus(400, createSuccessorAt(field, successorBodyAt(field, previousId, "1.3.0")));
    // The predecessor's own identity is taken.
    assertStatus(409, createSuccessorAt(previousId, successorBodyAt(previousId, previousId, "1.3.0")));
    assertRefused(createSuccessorAt(chosen, successorBodyAt(chosen, previousId, "1.2.2")), 400,
        "versionNotAbovePredecessor", count, previousId, predecessor);

    definitionWrites(false);
    assertRefused(createSuccessorAt(chosen, successorBodyAt(chosen, previousId, "1.3.0")), 403,
        "definitionWritesDisabled", count, previousId, predecessor);
    definitionWrites(true);
    Assertions.assertEquals(count, storedCount());
    Assertions.assertNull(service.findValueConstraintWithRevision(chosen));
  }

  /** Two successors at two chosen identities race for one predecessor; the unique predecessor index stores one. */
  @Test
  public void competingSuccessorsAtChosenIdentitiesCommitOneDraft() throws Exception {
    JsonNode predecessor = publishText("1.0.0");
    String previousId = predecessor.path(LinkedData.ID).asText();
    String left = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    String right = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    long count = storedCount();
    Race result = race(() -> createSuccessorAt(left, successorBodyAt(left, previousId, "1.1.0")),
        () -> createSuccessorAt(right, successorBodyAt(right, previousId, "2.0.0")), 201);
    Assertions.assertEquals(409, result.loserStatus(), result.refusal().toString());
    Assertions.assertEquals("successorExists", result.refusal().path("errorReasonKey").asText());
    String winner = result.firstWon() ? left : right;
    Assertions.assertEquals(winner, result.winner().path(LinkedData.ID).asText());
    Assertions.assertEquals(count + 1, storedCount());
    Assertions.assertNull(service.findValueConstraintWithRevision(result.firstWon() ? right : left));
  }

  private record Race(boolean firstWon, JsonNode winner, int loserStatus, JsonNode refusal) {}

  private static Race race(Callable<Response> left, Callable<Response> right, int success) throws Exception {
    var start = new CyclicBarrier(2);
    var writers = Executors.newFixedThreadPool(2);
    try {
      var first = writers.submit(() -> {
        start.await(10, TimeUnit.SECONDS);
        return left.call();
      });
      var second = writers.submit(() -> {
        start.await(10, TimeUnit.SECONDS);
        return right.call();
      });
      try (Response a = first.get(30, TimeUnit.SECONDS); Response b = second.get(30, TimeUnit.SECONDS)) {
        boolean firstWon = a.getStatus() == success;
        Response winner = firstWon ? a : b;
        Response loser = firstWon ? b : a;
        assertStatus(success, winner);
        return new Race(firstWon, json(winner), loser.getStatus(), json(loser));
      }
    } finally {
      writers.shutdownNow();
    }
  }

  @Test
  public void competingCreatesAtOneSuppliedIdentityStoreOnlyTheWinningDraft() throws Exception {
    String id = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    long count = storedCount();
    ObjectNode left = newDraftJson().put(LinkedData.ID, id).put("schema:name", "First draft");
    ObjectNode right = left.deepCopy().put("schema:name", "Second draft");
    Race result = race(
        () -> asAuthor(route(id)).put(Entity.json(left.toString())),
        () -> asAuthor(route(id)).put(Entity.json(right.toString())), 201);
    // A collision at insert fails the precondition. A later arrival sees the existing draft
    // and must supply its ETag before making any change.
    Assertions.assertTrue(result.loserStatus() == 412 || result.loserStatus() == 428, result.refusal().toString());
    Assertions.assertEquals(result.firstWon() ? "First draft" : "Second draft", result.winner().path("schema:name").asText());
    Assertions.assertEquals(result.winner(), stored(id));
    Assertions.assertEquals(count + 1, storedCount());
  }

  @Test
  public void competingEditsWithTheSameTagCommitOnlyTheWinningBody() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();
    ObjectNode left = draft.document().deepCopy();
    ObjectNode right = draft.document().deepCopy();
    left.put("schema:name", "First edit");
    right.put("schema:name", "Second edit");
    Race result = race(
        () -> asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag()).put(Entity.json(left.toString())),
        () -> asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag()).put(Entity.json(right.toString())),
        200);
    Assertions.assertEquals(412, result.loserStatus(), result.refusal().toString());
    Assertions.assertEquals(result.firstWon() ? "First edit" : "Second edit", result.winner().path("schema:name").asText());
    Assertions.assertEquals(result.winner(), stored(draft.id()));
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void competingSuccessorsCommitOneDraftAndRetryCannotForkTheSeries() throws Exception {
    JsonNode predecessor = publishText("1.0.0");
    String id = predecessor.path(LinkedData.ID).asText();
    long count = storedCount();
    Race result = race(() -> createSuccessor(successorBody(id, "1.1.0")),
        () -> createSuccessor(successorBody(id, "2.0.0")), 201);
    // The losing request can see the winner in the lookup or collide at the unique predecessor index.
    if (result.loserStatus() == 409) {
      Assertions.assertEquals("successorExists", result.refusal().at("/errorReasonKey").asText());
    } else {
      Assertions.assertEquals(412, result.loserStatus(), result.refusal().toString());
      Assertions.assertEquals(CedarErrorKey.ARTIFACT_HAS_MOVED_ON.getValue(), result.refusal().path("errorKey").asText());
    }
    JsonNode draft = result.winner();
    Assertions.assertEquals(result.firstWon() ? "1.1.0" : "2.0.0", draft.path("pav:version").asText());
    Assertions.assertEquals(id, draft.path("pav:previousVersion").asText());
    Assertions.assertEquals(count + 1, storedCount());
    try (Response retry = createSuccessor(successorBody(id, result.firstWon() ? "2.0.0" : "1.1.0"))) {
      assertRefused(retry, 409, "successorExists", count + 1, id, predecessor);
    }
    Assertions.assertEquals(draft, stored(draft.path(LinkedData.ID).asText()));
  }

  @Test
  public void aSecondSuccessorIsRefused() throws Exception {
    String previousId = publishText("1.0.0").path(LinkedData.ID).asText();
    assertStatus(201, createSuccessor(successorBody(previousId, "1.1.0")));
    long count = storedCount();
    Response second = createSuccessor(successorBody(previousId, "2.0.0"));
    assertRefused(second, 409, "successorExists", count, null, null);
  }

  @Test
  public void aSuccessorNeedsAnExactPublishedPredecessor() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();
    assertRefused(createSuccessor(successorBody(draft.id(), "1.0.0")), 400, "predecessorNotPublished", count,
        draft.id(), draft.document());

    String absent = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    assertRefused(createSuccessor(successorBody(absent, "9.0.0")), 400, "predecessorNotFound", count, null, null);

    String uuid = PUBLISHED_ID.substring(PUBLISHED_ID.lastIndexOf('/') + 1);
    assertRefused(createSuccessor(successorBody(uuid, "9.0.0")), 400, "predecessorInvalid", count, null, null);

    String field = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.FIELD);
    assertRefused(createSuccessor(successorBody(field, "9.0.0")), 400, "predecessorInvalid", count, null, null);

    ObjectNode none = newDraftJson();
    none.put("pav:version", "9.0.0");
    assertRefused(createSuccessor(none), 400, "predecessorRequired", count, null, null);
  }

  @Test
  public void aSuccessorNeedsAValidNewDraftLifecycle() throws Exception {
    JsonNode predecessor = publishText("1.2.2");
    String previousId = predecessor.path(LinkedData.ID).asText();
    long count = storedCount();

    for (String version : List.of("1.2.2", "1.2.1", "0.0.1")) {
      assertRefused(createSuccessor(successorBody(previousId, version)), 400, "versionNotAbovePredecessor", count,
          previousId, predecessor);
    }
    assertRefused(createSuccessor(successorBody(previousId, "latest")), 400, "invalidVersion", count, previousId,
        predecessor);

    ObjectNode noVersion = successorBody(previousId, "2.0.0");
    noVersion.remove("pav:version");
    assertRefused(createSuccessor(noVersion), 400, "successorVersionRequired", count, previousId, predecessor);

    ObjectNode published = successorBody(previousId, "2.0.0");
    published.put("bibo:status", "bibo:published");
    assertRefused(createSuccessor(published), 400, "publicationRefused", count, previousId, predecessor);

    ObjectNode derived = successorBody(previousId, "2.0.0");
    derived.put("pav:derivedFrom", previousId);
    assertRefused(createSuccessor(derived), 400, "lifecycleLinkRefused", count, previousId, predecessor);

    ObjectNode namedIdentity = successorBody(previousId, "2.0.0");
    namedIdentity.put(LinkedData.ID, linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT));
    assertStatus(400, createSuccessor(namedIdentity));
    ObjectNode reusedIdentity = successorBody(previousId, "2.0.0");
    reusedIdentity.put(LinkedData.ID, previousId);
    assertStatus(400, createSuccessor(reusedIdentity));
    Assertions.assertEquals(count, storedCount());
    Assertions.assertEquals(predecessor, stored(previousId));
  }

  @Test
  public void anOrdinaryCreateCanNotNameAPredecessor() throws Exception {
    String previousId = publishText("1.0.0").path(LinkedData.ID).asText();
    long count = storedCount();
    ObjectNode body = newDraftJson();
    body.put("pav:previousVersion", previousId);
    assertRefused(asAuthor(route()).post(Entity.json(body.toString())), 400, "lifecycleLinkRefused", count, null,
        null);
  }

  // ------------------------------------------------------------------------------------- refused transitions

  @Test
  public void anUnexpectedTransitionIsRefused() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();
    ObjectNode body = publication(draft.document(), "1.0.0");
    for (String query : List.of("=", "", "=restore", "=unpublish", "=PUBLISH",
        "=publish&" + TRANSITION + "=publish", "=successor&" + TRANSITION + "=successor")) {
      Response response = asAuthor(route(draft.id()) + "?" + TRANSITION + query)
          .header(HttpHeaders.IF_MATCH, draft.etag()).put(Entity.json(body.toString()));
      assertRefused(response, 400, "unexpectedTransition", count, draft.id(), draft.document());
    }
    // A successor by PUT only creates at an unused identity: it names no revision and replaces nothing.
    Response successorWithIfMatch = asAuthor(route(draft.id()) + "?" + TRANSITION + "=successor")
        .header(HttpHeaders.IF_MATCH, draft.etag()).put(Entity.json(body.toString()));
    assertStatus(412, successorWithIfMatch);
    Response successorOverADraft = asAuthor(route(draft.id()) + "?" + TRANSITION + "=successor")
        .put(Entity.json(body.toString()));
    assertStatus(409, successorOverADraft);
    Assertions.assertEquals(count, storedCount());
    Assertions.assertEquals(draft.document(), stored(draft.id()));
    Response postPublish = asAuthor(route() + "?" + TRANSITION + "=publish")
        .post(Entity.json(newDraftJson().toString()));
    assertRefused(postPublish, 400, "unexpectedTransition", count, draft.id(), draft.document());

    Response delete = asAuthor(route(draft.id()) + "?" + TRANSITION + "=publish").delete();
    assertStatus(400, delete);
    Assertions.assertEquals(draft.document(), stored(draft.id()));
  }

  @Test
  public void transitionsAreClosedWhileDefinitionWritesAreDisabled() throws Exception {
    Draft draft = createTextDraft();
    String previousId = publishText("1.0.0").path(LinkedData.ID).asText();
    definitionWrites(false);
    long count = storedCount();
    Response publication = publish(draft.id(), draft.etag(), publication(draft.document(), "1.0.0"));
    assertRefused(publication, 403, "definitionWritesDisabled", count, draft.id(), draft.document());
    Response successor = createSuccessor(successorBody(previousId, "2.0.0"));
    assertRefused(successor, 403, "definitionWritesDisabled", count, null, null);
  }

  @Test
  public void aTransitionCarriesAJsonBody() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();
    Response yaml = asAuthor(route(draft.id()) + "?" + TRANSITION + "=publish")
        .header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.entity(fixture("text.yaml"), YAML));
    assertRefused(yaml, 415, "jsonBodyRequired", count, draft.id(), draft.document());

    Response verbatim = asAuthor(route(draft.id()) + "?verbatim=true&" + TRANSITION + "=publish")
        .header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json(publication(draft.document(), "1.0.0").toString()));
    assertStatus(400, verbatim);
    Assertions.assertEquals(CedarErrorKey.VERBATIM_WRITE_REFUSED.getValue(), json(verbatim).path("errorKey").asText());
    Assertions.assertEquals(draft.document(), stored(draft.id()));
  }

  @Test
  public void aTransitionWithoutAUserIsUnauthorized() throws Exception {
    Draft draft = createTextDraft();
    long count = storedCount();
    Response publication = testClient.target(route(draft.id()) + "?" + TRANSITION + "=publish").request()
        .header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json(publication(draft.document(), "1.0.0").toString()));
    Assertions.assertEquals(401, publication.getStatus());
    publication.close();
    Response successor = testClient.target(route() + "?" + TRANSITION + "=successor").request()
        .post(Entity.json(successorBody(PUBLISHED_ID, "9.0.0").toString()));
    Assertions.assertEquals(401, successor.getStatus());
    successor.close();
    Assertions.assertEquals(count, storedCount());
    Assertions.assertEquals(draft.document(), stored(draft.id()));
  }
}
