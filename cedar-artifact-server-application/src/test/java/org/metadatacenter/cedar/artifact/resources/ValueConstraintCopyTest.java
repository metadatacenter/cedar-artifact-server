package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;

import static jakarta.ws.rs.core.HttpHeaders.AUTHORIZATION;

/**
 * The copy transition of a value constraint and the lifecycle checks of a new draft, against the embedded store with
 * definition writes enabled. A copy starts a new series at a minted or checked identity and records its source in
 * {@code pav:derivedFrom}. Every refusal is checked to leave the store and the source revision unchanged.
 */
public class ValueConstraintCopyTest extends ValueConstraintRestSupport {

  private static final String SOURCE_ID =
      "https://repo.metadatacenter.org/value-constraints/10000000-0000-4000-8000-000000000001";

  @BeforeAll
  public void seedSource() throws IOException {
    service.createValueConstraintWithRevision(JsonMapper.STRICT_MAPPER.readTree(fixture("text.json")));
  }

  /** A new draft that records the seeded revision as its source. */
  private static ObjectNode copyBody() throws IOException {
    ObjectNode body = newDraftJson();
    body.put("pav:derivedFrom", SOURCE_ID);
    return body;
  }

  private Response postCopy(JsonNode body) {
    return asAuthor(route() + "?" + TRANSITION + "=copy").post(Entity.json(body.toString()));
  }

  private Response putCopy(String id, JsonNode body) {
    return asAuthor(route(id) + "?" + TRANSITION + "=copy").put(Entity.json(body.toString()));
  }

  /** The refusal has the status, reason and path, and neither the store nor the source revision changed. */
  private void assertRefused(Response response, int status, String reason, String path, long countBefore,
                             JsonNode sourceBefore) throws IOException {
    assertStatus(status, response);
    JsonNode error = json(response);
    JsonNode parameters = error.path("parameters");
    Assertions.assertEquals(reason, error.path("errorReasonKey").asText(), parameters.toString());
    if (path != null) {
      Assertions.assertEquals(path, parameters.path("path").asText(), parameters.toString());
    }
    Assertions.assertEquals(countBefore, storedCount(), "a refused create changed the store");
    Assertions.assertEquals(sourceBefore, stored(SOURCE_ID), "a refused create changed the source revision");
  }

  /** A created copy is a new draft that keeps its source, and the response is the stored document. */
  private JsonNode assertCreatedCopy(Response response) throws IOException {
    assertStatus(201, response);
    Assertions.assertNotNull(response.getHeaderString(HttpHeaders.ETAG));
    Assertions.assertEquals("true", response.getHeaderString("CEDAR-Validation-Status"));
    JsonNode created = json(response);
    String id = created.path(LinkedData.ID).asText();
    Assertions.assertNotEquals(SOURCE_ID, id, "a copy has its own identity");
    Assertions.assertEquals(SOURCE_ID, created.path("pav:derivedFrom").asText());
    Assertions.assertEquals("0.0.1", created.path("pav:version").asText());
    Assertions.assertEquals("bibo:draft", created.path("bibo:status").asText());
    Assertions.assertTrue(created.path("pav:previousVersion").isMissingNode()
        || created.path("pav:previousVersion").isNull(), "a copy starts its own series");
    Assertions.assertEquals(created, stored(id), "the response must be the stored document");
    return created;
  }

  @Test
  public void aCopyByPostMintsANewDraftThatRecordsItsSource() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    long count = storedCount();
    JsonNode created = assertCreatedCopy(postCopy(copyBody()));
    Assertions.assertTrue(created.path(LinkedData.ID).asText()
        .startsWith(linkedDataUtil.getLinkedDataId(CedarResourceType.VALUE_CONSTRAINT, "")));
    Assertions.assertEquals(count + 1, storedCount());
    Assertions.assertEquals(source, stored(SOURCE_ID), "a copy leaves its source intact");
  }

  @Test
  public void anOrdinaryCreateCanNotClaimASource() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    long countBefore = storedCount();
    Response response = asAuthor(route()).post(Entity.json(copyBody().toString()));
    assertRefused(response, 400, "lifecycleLinkRefused", "/pav:derivedFrom", countBefore, source);
  }

  @Test
  public void aCopyNeedsADistinctValueConstraintSource() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    long count = storedCount();

    assertRefused(postCopy(newDraftJson()), 400, "invalidCopySource", "/pav:derivedFrom", count, source);

    ObjectNode fieldSource = newDraftJson();
    fieldSource.put("pav:derivedFrom", linkedDataUtil.buildNewLinkedDataId(CedarResourceType.FIELD));
    assertRefused(postCopy(fieldSource), 400, "invalidCopySource", "/pav:derivedFrom", count, source);

    ObjectNode bareUuid = newDraftJson();
    bareUuid.put("pav:derivedFrom", SOURCE_ID.substring(SOURCE_ID.lastIndexOf('/') + 1));
    assertRefused(postCopy(bareUuid), 400, "invalidCopySource", "/pav:derivedFrom", count, source);

    String target = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode selfSource = newDraftJson();
    selfSource.put(LinkedData.ID, target);
    selfSource.put("pav:derivedFrom", target);
    assertRefused(putCopy(target, selfSource), 400, "invalidCopySource", "/pav:derivedFrom", count, source);
  }

  @Test
  public void aCopyCanNotNameAPredecessor() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    long countBefore = storedCount();
    ObjectNode body = copyBody();
    body.put("pav:previousVersion", SOURCE_ID);
    assertRefused(postCopy(body), 400, "lifecycleLinkRefused", "/pav:previousVersion", countBefore, source);
  }

  @Test
  public void aCopyCarriesAJsonBody() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    long countBefore = storedCount();
    Response response = asAuthor(route() + "?" + TRANSITION + "=copy")
        .post(Entity.entity(fixture("text.minimal.yaml"), "application/yaml"));
    assertRefused(response, 415, "jsonBodyRequired", null, countBefore, source);
  }

  @Test
  public void aCopyByPutCreatesOnceAtTheRequestedIdentity() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    String target = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = copyBody();
    body.put(LinkedData.ID, target);

    JsonNode created = assertCreatedCopy(putCopy(target, body));
    Assertions.assertEquals(target, created.path(LinkedData.ID).asText(), "a PUT copy keeps the requested identity");
    long count = storedCount();

    // A copy only inserts: a second copy to the same identity loses to the unique index.
    Response again = putCopy(target, body);
    assertStatus(412, again);
    Assertions.assertEquals(CedarErrorKey.ARTIFACT_HAS_MOVED_ON.getValue(), json(again).path("errorKey").asText());
    Assertions.assertEquals(count, storedCount());
    Assertions.assertEquals(created, stored(target), "a refused copy replaced the existing draft");
    Assertions.assertEquals(source, stored(SOURCE_ID));
  }

  @Test
  public void aConditionalCopyIsRefused() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    long countBefore = storedCount();
    String target = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = copyBody();
    body.put(LinkedData.ID, target);
    Response response = asAuthor(route(target) + "?" + TRANSITION + "=copy").header(HttpHeaders.IF_MATCH, "*")
        .put(Entity.json(body.toString()));
    assertRefused(response, 400, "invalidCopy", "/pav:derivedFrom", countBefore, source);
  }

  @Test
  public void aNonTextualLifecycleIsRefused() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    long count = storedCount();

    ObjectNode numericVersion = newDraftJson();
    numericVersion.put("pav:version", 1);
    assertRefused(asAuthor(route()).post(Entity.json(numericVersion.toString())), 400, "newDraftVersionRequired",
        "/pav:version", count, source);

    ObjectNode objectStatus = newDraftJson();
    objectStatus.putObject("bibo:status").put("@id", "bibo:draft");
    assertRefused(asAuthor(route()).post(Entity.json(objectStatus.toString())), 400, "publicationRefused",
        "/bibo:status", count, source);
  }

  @Test
  public void aNullLifecycleIsTheNewDraftsLifecycle() throws Exception {
    ObjectNode body = newDraftJson();
    body.putNull("pav:version");
    body.putNull("bibo:status");
    Response response = asAuthor(route()).post(Entity.json(body.toString()));
    assertStatus(201, response);
    JsonNode created = json(response);
    Assertions.assertEquals("0.0.1", created.path("pav:version").asText());
    Assertions.assertEquals("bibo:draft", created.path("bibo:status").asText());
    Assertions.assertEquals(created, stored(created.path(LinkedData.ID).asText()));
  }

  @Test
  public void thePredecessorProjectionStaysClosedWhenWritesAreEnabled() throws Exception {
    JsonNode source = stored(SOURCE_ID);
    String admin = "apiKey " + TestUtil.getCedarConfig().getAdminUserConfig().getApiKey();
    try (Response response = testClient.target(route(SOURCE_ID) + "/version-predecessor")
        .request(MediaType.APPLICATION_JSON).header(AUTHORIZATION, admin)
        .put(Entity.json("{\"previousVersion\":null}"))) {
      assertStatus(405, response);
      Assertions.assertEquals("GET, HEAD", response.getHeaderString(HttpHeaders.ALLOW),
          "a closed transition allows only the reads, even in a writable deployment");
      Assertions.assertEquals("lifecycleUnavailable", json(response).path("errorReasonKey").asText());
    }
    Assertions.assertEquals(source, stored(SOURCE_ID));
  }
}
