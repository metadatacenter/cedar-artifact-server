package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.dao.ArtifactWithRevision;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;


/**
 * Value-constraint routes that earlier suites leave unexercised: a copy into a named identity through PUT, the
 * gate on a PUT to an absent identifier, a malformed replacement body, and the internal deletion inventory and
 * reservation routes. The test client authenticates with the internal service key, so each request reaches the
 * resource as a verified internal call. Every refusal is checked to leave the store unchanged.
 */
public class ValueConstraintUpdateTest extends ValueConstraintRestSupport {

  private static final String INVENTORY_REFUSAL = "Supply 1 to 1000 value constraint identifiers";
  private static final String RESERVATION_REFUSAL = "Invalid deletion reservation";

  /** A copy body naming its own identity and the revision it was copied from. */
  private static ObjectNode copyBody(String id, String sourceId) throws IOException {
    ObjectNode body = newDraftJson();
    body.put(LinkedData.ID, id);
    body.put("pav:derivedFrom", sourceId);
    return body;
  }

  private Response copy(String id, JsonNode body) {
    return asAuthor(route(id) + "?" + TRANSITION + "=copy").put(Entity.json(body.toString()));
  }

  private Response inventory(List<String> selectors) {
    return asAuthor(route() + "/deletion-references").post(Entity.json(selectors));
  }

  private Response reservation(Map<String, Object> body) {
    return asAuthor(route() + "/deletion-reservations").post(Entity.json(body));
  }

  private static List<String> newValueConstraintIds(int count) {
    List<String> ids = new ArrayList<>(count);
    for (int index = 0; index < count; index++) {
      ids.add("https://repo.metadatacenter.org/value-constraints/" + UUID.randomUUID());
    }
    return ids;
  }

  // ------------------------------------------------------------------------------------- copy through PUT
  @Test
  public void aCopyIsOnlyANewUnconditionalDraft() throws Exception {
    Draft source = createTextDraft();
    String id = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = copyBody(id, source.id());
    long count = storedCount();

    Response conditional = asAuthor(route(id) + "?" + TRANSITION + "=copy")
        .header(HttpHeaders.IF_MATCH, source.etag()).put(Entity.json(body.toString()));
    Response verbatim = asAuthor(route(id) + "?verbatim=true&" + TRANSITION + "=copy")
        .put(Entity.json(body.toString()));
    for (Response response : List.of(conditional, verbatim)) {
      assertStatus(400, response);
      JsonNode error = json(response);
      Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED.getValue(), error.path("errorKey").asText());
      Assertions.assertEquals("invalidCopy", error.at("/parameters/reason").asText());
    }

    Response selfSourced = copy(id, copyBody(id, id));
    assertStatus(400, selfSourced);
    Assertions.assertEquals("invalidCopySource", json(selfSourced).at("/parameters/reason").asText());

    Assertions.assertEquals(count, storedCount(), "a refused copy changed the store");
    Assertions.assertNull(snapshot(id), "a refused copy stored a document");
  }

  @Test
  public void aCopyOntoAnExistingIdentityLeavesTheStoredDraftUntouched() throws Exception {
    Draft source = createTextDraft();
    Draft occupant = createTextDraft();
    ArtifactWithRevision<JsonNode> before = snapshot(occupant.id());
    long count = storedCount();

    Response response = copy(occupant.id(), copyBody(occupant.id(), source.id()));
    response.bufferEntity();
    Assertions.assertTrue(response.getStatus() >= 400 && response.getStatus() < 500,
        "a copy must insert, never replace: " + response.getStatus() + " " + response.readEntity(String.class));
    ArtifactWithRevision<JsonNode> after = snapshot(occupant.id());
    Assertions.assertEquals(before.revision(), after.revision());
    Assertions.assertEquals(before.content(), after.content());
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void aCopyIsRefusedAsACreateWhileDefinitionWritesAreDisabled() throws Exception {
    Draft source = createTextDraft();
    String id = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    definitionWrites(false);
    long count = storedCount();

    Response response = copy(id, copyBody(id, source.id()));
    assertStatus(405, response);
    Assertions.assertEquals("GET, HEAD", response.getHeaderString(HttpHeaders.ALLOW));
    JsonNode error = json(response);
    Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED.getValue(), error.path("errorKey").asText());
    Assertions.assertEquals("definitionWritesDisabled", error.at("/parameters/reason").asText());
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void aPutToAnAbsentIdentifierIsGatedAsACreate() throws Exception {
    String absent = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
    ObjectNode body = newDraftJson();
    body.put(LinkedData.ID, absent);
    definitionWrites(false);
    long count = storedCount();

    Response response = asAuthor(route(absent)).header(HttpHeaders.IF_MATCH, "*").put(Entity.json(body.toString()));
    assertStatus(405, response);
    JsonNode error = json(response);
    Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_CREATED.getValue(), error.path("errorKey").asText(),
        "a PUT that would create is refused under the create key, not the update key");
    Assertions.assertEquals("definitionWritesDisabled", error.at("/parameters/reason").asText());
    Assertions.assertEquals(count, storedCount());
  }

  @Test
  public void aMalformedReplacementBodyIsRefusedWithoutMovingTheRevision() throws Exception {
    Draft draft = createTextDraft();
    ArtifactWithRevision<JsonNode> before = snapshot(draft.id());

    Response response = asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json("{not json"));
    assertStatus(400, response);
    JsonNode error = json(response);
    Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_UPDATED.getValue(), error.path("errorKey").asText());
    Assertions.assertEquals("malformedJson", error.at("/parameters/reason").asText());

    ArtifactWithRevision<JsonNode> after = snapshot(draft.id());
    Assertions.assertEquals(before.revision(), after.revision());
    Assertions.assertEquals(before.content(), after.content());
  }

  @Test
  public void theInventoryResolvesABareUuidAndIsNeverCached() throws Exception {
    Draft draft = createTextDraft();
    String uuid = draft.id().substring(draft.id().lastIndexOf('/') + 1);

    Response response = inventory(List.of(uuid));
    assertStatus(200, response);
    Assertions.assertEquals("no-store", response.getHeaderString("Cache-Control"));
    JsonNode answer = json(response);
    Assertions.assertTrue(answer.has(draft.id()),
        "the inventory answers for the full identifier the UUID resolves to: " + answer);
  }

  @Test
  public void theInventoryNeedsOneToOneThousandNonBlankIdentifiers() throws Exception {
    List<String> withBlank = new ArrayList<>(newValueConstraintIds(1));
    withBlank.add(" ");
    for (List<String> selectors : List.of(List.<String>of(), withBlank, newValueConstraintIds(1001))) {
      Response response = inventory(selectors);
      assertStatus(400, response);
      JsonNode error = json(response);
      Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED.getValue(), error.path("errorKey").asText());
      Assertions.assertEquals(INVENTORY_REFUSAL, error.path("message").asText(), "size " + selectors.size());
    }
    // A full batch reaches the reference check. Missing targets must prevent a partial inventory.
    Response missing = inventory(newValueConstraintIds(1000));
    assertStatus(409, missing);
    Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED.getValue(), json(missing).path("errorKey").asText());
  }

  @Test
  public void theInventoryRejectsDuplicateTargetsEvenWhenOneIsABareUuid() throws Exception {
    String id = createTextDraft().id();
    Response response = inventory(List.of(id, id.substring(id.lastIndexOf('/') + 1)));
    assertStatus(400, response);
    Assertions.assertEquals("Invalid value constraint identifiers", json(response).path("message").asText());
  }

  @Test
  public void theInventoryIsClosedWhileDefinitionWritesAreDisabled() throws Exception {
    definitionWrites(false);
    Response response = inventory(newValueConstraintIds(1));
    assertStatus(405, response);
    JsonNode error = json(response);
    Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED.getValue(), error.path("errorKey").asText());
    Assertions.assertEquals("definitionWritesDisabled", error.at("/parameters/reason").asText());
  }

  @Test
  public void aReservationMustBeConsistent() throws Exception {
    String operation = UUID.randomUUID().toString();
    List<Map<String, Object>> invalid = List.of(
        Map.of("ids", newValueConstraintIds(1), "release", false),
        Map.of("operation", operation, "ids", List.of(), "release", false),
        Map.of("operation", operation, "ids", newValueConstraintIds(1), "release", true),
        Map.of("operation", operation, "ids", newValueConstraintIds(1001), "release", false));
    for (Map<String, Object> body : invalid) {
      Response response = reservation(body);
      assertStatus(400, response);
      JsonNode error = json(response);
      Assertions.assertEquals(CedarErrorKey.VALUE_CONSTRAINT_NOT_DELETED.getValue(), error.path("errorKey").asText());
      Assertions.assertEquals(RESERVATION_REFUSAL, error.path("message").asText(), body.toString());
    }
  }

  @Test
  public void aReservationIsRefusedWhileWritesAreDisabledButItsReleaseStillSucceeds() throws Exception {
    Draft draft = createTextDraft();
    String operation = UUID.randomUUID().toString();
    assertStatus(204, reservation(Map.of("operation", operation, "ids", List.of(draft.id()), "release", false)));

    definitionWrites(false);
    Response refused = reservation(Map.of("operation", UUID.randomUUID().toString(), "ids", List.of(draft.id()),
        "release", false));
    assertStatus(405, refused);
    Assertions.assertEquals("definitionWritesDisabled", json(refused).at("/parameters/reason").asText());

    assertStatus(204, reservation(Map.of("operation", operation, "ids", List.of(), "release", true)));
    definitionWrites(true);

    Assertions.assertEquals(draft.document(), snapshot(draft.id()).content(),
        "reserving and releasing must not change the document");
    long count = storedCount();
    try (Response deleted = asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag()).delete()) {
      Assertions.assertEquals(204, deleted.getStatus(), "a released draft is deletable again");
    }
    Assertions.assertEquals(count - 1, storedCount());
  }
}
