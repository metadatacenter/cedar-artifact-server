package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.validation.report.CedarValidationReport;
import org.metadatacenter.util.json.JsonMapper;

import java.io.IOException;


/**
 * Lifecycle checks of the publication and successor transitions that the broader lifecycle test leaves open: a
 * stored revision that is neither draft nor published, bodies that are empty or carry non-text lifecycle values, a
 * successor draft whose predecessor link a publication drops, and a predecessor whose stored version is not
 * scalar. Two documents are altered directly in the store to stand for older data the server would not write
 * itself. Every refusal is checked to leave the store unchanged. The pure content comparison of a publication with
 * its draft is checked without the server.
 */
public class ValueConstraintPublicationTest extends ValueConstraintRestSupport {

  /** The refusal has the status, reason and path, and the store holds what it held before. */
  private JsonNode assertRefused(Response response, int status, String reason, String path, long countBefore,
                                 String id, JsonNode before) throws IOException {
    assertStatus(status, response);
    JsonNode error = json(response);
    Assertions.assertEquals(reason, error.path("parameters").path("reason").asText(), error.toString());
    if (path != null) {
      Assertions.assertEquals(path, error.path("parameters").path("path").asText(), error.toString());
    }
    Assertions.assertEquals(countBefore, collection.countDocuments(), "a refused transition changed the store");
    if (id != null) {
      Assertions.assertEquals(before, stored(id), "a refused transition changed the stored document");
    }
    return error;
  }

  private static ObjectNode publication(JsonNode draft, String version) {
    ObjectNode body = draft.deepCopy();
    body.put("bibo:status", "bibo:published");
    body.put("pav:version", version);
    return body;
  }

  private Response publish(String id, String etag, String body) {
    return asAuthor(route(id) + "?" + TRANSITION + "=publish").header(HttpHeaders.IF_MATCH, etag)
        .put(Entity.json(body));
  }

  private String publishText(String version) throws IOException {
    Draft draft = createTextDraft();
    assertStatus(200, publish(draft.id(), draft.etag(), publication(draft.document(), version).toString()));
    return draft.id();
  }

  private static ObjectNode successorBody(String previousId, String version) throws IOException {
    ObjectNode body = newDraftJson();
    body.put("pav:version", version);
    body.put("pav:previousVersion", previousId);
    return body;
  }

  private Response createSuccessor(Entity<String> body) {
    return asAuthor(route() + "?" + TRANSITION + "=successor").post(body);
  }

  /** Alters a stored document as older data may hold it, bypassing the server's write checks. */
  private void alterStored(String id, Bson update) {
    Assertions.assertEquals(1, collection.updateOne(Filters.eq(LinkedData.ID, id), update).getModifiedCount(),
        "the stored value constraint " + id + " was not found to change");
  }

  @Test
  public void onlyAStoredDraftCanBePublished() throws Exception {
    Draft draft = createTextDraft();
    alterStored(draft.id(), Updates.unset("bibo:status"));
    JsonNode before = stored(draft.id());
    long count = collection.countDocuments();
    assertRefused(publish(draft.id(), draft.etag(), publication(draft.document(), "1.0.0").toString()), 400,
        "draftRequired", "/bibo:status", count, draft.id(), before);
  }

  @Test
  public void anEmptyPublicationBodyIsInvalid() throws Exception {
    Draft draft = createTextDraft();
    long count = collection.countDocuments();
    Response response = publish(draft.id(), draft.etag(), "");
    assertRefused(response, 400, "emptyBody", null, count, draft.id(), draft.document());
    Assertions.assertEquals(String.valueOf(CedarValidationReport.IS_INVALID),
        response.getHeaderString("CEDAR-Validation-Status"));
  }

  @Test
  public void aPublicationStatesItsStatusAndVersionAsText() throws Exception {
    Draft draft = createTextDraft();
    long count = collection.countDocuments();

    ObjectNode noStatus = publication(draft.document(), "1.0.0");
    noStatus.remove("bibo:status");
    assertRefused(publish(draft.id(), draft.etag(), noStatus.toString()), 400, "publishedStatusRequired",
        "/bibo:status", count, draft.id(), draft.document());

    ObjectNode numericStatus = publication(draft.document(), "1.0.0");
    numericStatus.put("bibo:status", 1);
    assertRefused(publish(draft.id(), draft.etag(), numericStatus.toString()), 400, "publishedStatusRequired",
        "/bibo:status", count, draft.id(), draft.document());

    ObjectNode noVersion = publication(draft.document(), "1.0.0");
    noVersion.remove("pav:version");
    assertRefused(publish(draft.id(), draft.etag(), noVersion.toString()), 400, "invalidVersion", "/pav:version",
        count, draft.id(), draft.document());

    ObjectNode numericVersion = publication(draft.document(), "1.0.0");
    numericVersion.put("pav:version", 1);
    assertRefused(publish(draft.id(), draft.etag(), numericVersion.toString()), 400, "invalidVersion",
        "/pav:version", count, draft.id(), draft.document());
  }

  @Test
  public void aSuccessorsPublicationKeepsItsPredecessorLink() throws Exception {
    String previousId = publishText("1.0.0");
    Response created = createSuccessor(Entity.json(successorBody(previousId, "1.1.0").toString()));
    assertStatus(201, created);
    Draft successor = new Draft(json(created), created.getHeaderString(HttpHeaders.ETAG));
    long count = collection.countDocuments();

    ObjectNode dropped = publication(successor.document(), "1.1.0");
    dropped.remove("pav:previousVersion");
    JsonNode error = assertRefused(publish(successor.id(), successor.etag(), dropped.toString()), 400,
        "lifecycleLinkChanged", "/pav:previousVersion", count, successor.id(), successor.document());
    Assertions.assertTrue(error.path("message").asText().contains(previousId),
        "the refusal names the stored predecessor: " + error);
  }

  @Test
  public void aSuccessorCarriesANonEmptyJsonBody() throws Exception {
    long count = collection.countDocuments();
    Response yaml = createSuccessor(Entity.entity(fixture("text.yaml"), "application/yaml"));
    JsonNode error = assertRefused(yaml, 415, "jsonBodyRequired", null, count, null, null);
    Assertions.assertTrue(error.path("id").isMissingNode() || error.path("id").isNull(),
        "a refused create has no identifier to report: " + error);

    Response empty = createSuccessor(Entity.json(""));
    assertRefused(empty, 400, "emptyBody", null, count, null, null);
    Assertions.assertEquals(String.valueOf(CedarValidationReport.IS_INVALID),
        empty.getHeaderString("CEDAR-Validation-Status"));
  }

  @Test
  public void aSuccessorMayStateTheDraftStatus() throws Exception {
    String previousId = publishText("1.0.0");
    ObjectNode body = successorBody(previousId, "1.0.1");
    body.put("bibo:status", "bibo:draft");
    Response response = createSuccessor(Entity.json(body.toString()));
    assertStatus(201, response);
    JsonNode successor = json(response);
    String id = successor.path(LinkedData.ID).asText();
    Assertions.assertEquals(successor, stored(id));
    Assertions.assertEquals("bibo:draft", successor.path("bibo:status").asText());
    Assertions.assertEquals("1.0.1", successor.path("pav:version").asText());
    Assertions.assertEquals(previousId, successor.path("pav:previousVersion").asText());
  }

  @Test
  public void aSuccessorStatesItsLifecycleAsText() throws Exception {
    String previousId = publishText("1.0.0");
    JsonNode predecessor = stored(previousId);
    long count = collection.countDocuments();

    ObjectNode numericStatus = successorBody(previousId, "2.0.0");
    numericStatus.put("bibo:status", 0);
    assertRefused(createSuccessor(Entity.json(numericStatus.toString())), 400, "publicationRefused",
        "/bibo:status", count, previousId, predecessor);

    ObjectNode numericVersion = successorBody(previousId, "2.0.0");
    numericVersion.put("pav:version", 2);
    assertRefused(createSuccessor(Entity.json(numericVersion.toString())), 400, "invalidVersion", "/pav:version",
        count, previousId, predecessor);

    ObjectNode numericPredecessor = successorBody(previousId, "2.0.0");
    numericPredecessor.put("pav:previousVersion", 7);
    assertRefused(createSuccessor(Entity.json(numericPredecessor.toString())), 400, "predecessorRequired",
        "/pav:previousVersion", count, previousId, predecessor);
  }

  @Test
  public void aPredecessorWithoutAScalarVersionCanNotBeFollowed() throws Exception {
    String previousId = publishText("1.0.0");
    alterStored(previousId, Updates.set("pav:version", "latest"));
    JsonNode predecessor = stored(previousId);
    long count = collection.countDocuments();
    JsonNode error = assertRefused(createSuccessor(Entity.json(successorBody(previousId, "9.0.0").toString())), 400,
        "versionNotAbovePredecessor", "/pav:version", count, previousId, predecessor);
    Assertions.assertTrue(error.path("message").asText().contains("latest"), error.toString());
  }

  private static JsonNode tree(String text) throws IOException {
    return JsonMapper.STRICT_MAPPER.readTree(text);
  }

  @Test
  public void aStoredNullMayBeFilledButAStoredValueMayNotBecomeNull() throws Exception {
    JsonNode draft = tree("{\"schema:description\":null,\"schema:name\":\"A\"}");
    Assertions.assertNull(ValueConstraintsResource.firstChange(draft,
        tree("{\"schema:description\":\"Filled\",\"schema:name\":\"A\"}"), "", true));
    Assertions.assertEquals("/schema:name", ValueConstraintsResource.firstChange(draft,
        tree("{\"schema:description\":null,\"schema:name\":null}"), "", true));
  }

  @Test
  public void aValueThatChangesShapeIsAChange() throws Exception {
    JsonNode draft = tree("{\"_valueConstraints\":{\"values\":[{\"type\":\"ontology\"}]}}");
    Assertions.assertEquals("/_valueConstraints", ValueConstraintsResource.firstChange(draft,
        tree("{\"_valueConstraints\":[]}"), "", true));
    Assertions.assertEquals("/_valueConstraints/values", ValueConstraintsResource.firstChange(draft,
        tree("{\"_valueConstraints\":{\"values\":{\"type\":\"ontology\"}}}"), "", true));
    Assertions.assertEquals("", ValueConstraintsResource.firstChange(draft, tree("[]"), "", true),
        "a candidate that is not an object changes the whole document");
  }

  @Test
  public void aChangedKeyIsReportedAsAnEscapedJsonPointer() throws Exception {
    JsonNode draft = tree("{\"_valueConstraints\":{\"a/b~c\":1}}");
    Assertions.assertEquals("/_valueConstraints/a~1b~0c", ValueConstraintsResource.firstChange(draft,
        tree("{\"_valueConstraints\":{\"a/b~c\":2}}"), "", true));
  }

  @Test
  void booleanSuccessorLeavesThePublishedRevisionIntact() throws Exception {
    String yaml = """
        type: value-constraint
        name: Binary observation
        description: Records a condition.
        datatype: xsd:boolean
        """;
    Response created = asAuthor(route()).post(Entity.entity(yaml, "application/yaml"));
    assertStatus(201, created);
    Draft first = new Draft(json(created), created.getHeaderString(HttpHeaders.ETAG));
    assertStatus(200, publish(first.id(), first.etag(), publication(first.document(), "1.2.2").toString()));
    JsonNode pinned = stored(first.id());
    Assertions.assertEquals(tree("{\"datatype\":\"xsd:boolean\"}"), pinned.path("_valueConstraints"));
    ObjectNode next = ValueConstraintCodec.requestBodyToJson(yaml, true);
    next.put("pav:previousVersion", first.id()).put("pav:version", "1.2.3");
    Response successor = createSuccessor(Entity.json(next.toString()));
    assertStatus(201, successor);
    Draft second = new Draft(json(successor), successor.getHeaderString(HttpHeaders.ETAG));
    Assertions.assertNotEquals(first.id(), second.id());
    assertStatus(200, publish(second.id(), second.etag(), publication(second.document(), "1.2.3").toString()));
    Assertions.assertEquals(first.id(), stored(second.id()).path("pav:previousVersion").textValue());
    Assertions.assertEquals(pinned, stored(first.id()));
  }

  @Test
  void durationPublicationAndCopyPreserveTheExactBoundsAndUnits() throws Exception {
    String yaml = """
        type: value-constraint
        name: Procedure duration
        description: Record elapsed minutes.
        datatype: xsd:duration
        minValue: PT0S
        maxValue: PT120M
        coarsestGranularity: hour
        finestGranularity: minute
        """;
    Response created = asAuthor(route()).post(Entity.entity(yaml, "application/yaml"));
    assertStatus(201, created);
    Draft draft = new Draft(json(created), created.getHeaderString(HttpHeaders.ETAG));
    JsonNode rules = draft.document().path("_valueConstraints");
    Assertions.assertEquals("xsd:duration", rules.path("datatype").asText());
    Assertions.assertEquals("PT120M", rules.path("maxValue").asText());
    Assertions.assertEquals("minute", rules.path("finestGranularity").asText());
    Response result = publish(draft.id(), draft.etag(), publication(draft.document(), "1.2.2").toString());
    assertStatus(200, result);
    JsonNode published = stored(draft.id());
    Assertions.assertEquals("bibo:published", published.path("bibo:status").asText());
    Assertions.assertEquals(rules, published.path("_valueConstraints"));
    ObjectNode copy = ValueConstraintCodec.requestBodyToJson(yaml, true);
    copy.put("pav:derivedFrom", draft.id());
    Response copied = asAuthor(route() + "?" + TRANSITION + "=copy").post(Entity.json(copy.toString()));
    assertStatus(201, copied);
    JsonNode fresh = stored(json(copied).path("@id").asText());
    Assertions.assertEquals("bibo:draft", fresh.path("bibo:status").asText());
    Assertions.assertEquals(draft.id(), fresh.path("pav:derivedFrom").asText());
    Assertions.assertEquals(rules, fresh.path("_valueConstraints"));
    Assertions.assertEquals(published, stored(draft.id()));
  }
}
