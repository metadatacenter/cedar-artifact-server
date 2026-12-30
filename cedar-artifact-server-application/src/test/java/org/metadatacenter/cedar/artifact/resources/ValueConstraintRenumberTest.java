package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.io.IOException;

/**
 * Storage-level verification of the {@code value_constraint_transition=renumber} transition on
 * {@link ValueConstraintsResource}: only a draft's {@code pav:version} may change, conditionally on
 * {@code If-Match}, strictly above any published predecessor, while ordinary PUT continues to refuse
 * lifecycle mutations.
 */
public class ValueConstraintRenumberTest extends ValueConstraintRestSupport {

  private Response renumber(String id, String etag, ObjectNode body) {
    var req = asAuthor(route(id) + "?" + TRANSITION + "=renumber");
    if (etag != null) {
      req = req.header(HttpHeaders.IF_MATCH, etag);
    }
    return req.put(Entity.json(body.toString()));
  }

  private static ObjectNode withVersion(JsonNode doc, String version) {
    ObjectNode copy = (ObjectNode) doc.deepCopy();
    copy.put("pav:version", version);
    return copy;
  }

  private Draft publishAndCreateSuccessor(String publishedVersion, String draftVersion) throws IOException {
    Draft initial = createTextDraft();
    ObjectNode pub = (ObjectNode) initial.document().deepCopy();
    pub.put("bibo:status", "bibo:published");
    pub.put("pav:version", publishedVersion);
    assertStatus(200, asAuthor(route(initial.id()) + "?" + TRANSITION + "=publish")
        .header(HttpHeaders.IF_MATCH, initial.etag()).put(Entity.json(pub.toString())));

    ObjectNode succ = newDraftJson();
    succ.put("pav:version", draftVersion);
    succ.put("pav:previousVersion", initial.id());
    Response created = asAuthor(route() + "?" + TRANSITION + "=successor").post(Entity.json(succ.toString()));
    assertStatus(201, created);
    String etag = created.getHeaderString(HttpHeaders.ETAG);
    JsonNode doc = json(created);
    return new Draft(doc, etag);
  }

  @Test
  public void renumbersInitialDraftAndSuccessorDraftConditionally() throws Exception {
    Draft initial = createTextDraft();
    Response raised = renumber(initial.id(), initial.etag(), withVersion(initial.document(), "1.0.0"));
    assertStatus(200, raised);
    String etag2 = raised.getHeaderString(HttpHeaders.ETAG);
    Assertions.assertNotEquals(initial.etag(), etag2);
    Assertions.assertEquals("1.0.0", json(raised).path("pav:version").asText());
    Assertions.assertEquals("bibo:draft", stored(initial.id()).path("bibo:status").asText());

    // Initial draft can also be lowered back to 0.0.1
    Response lowered = renumber(initial.id(), etag2, withVersion(stored(initial.id()), "0.0.1"));
    assertStatus(200, lowered);
    Assertions.assertEquals("0.0.1", stored(initial.id()).path("pav:version").asText());

    // Successor draft above published predecessor 1.0.0 can move up and down while staying > 1.0.0
    Draft successor = publishAndCreateSuccessor("1.0.0", "2.0.0");
    Response movedDown = renumber(successor.id(), successor.etag(), withVersion(successor.document(), "1.1.0"));
    assertStatus(200, movedDown);
    Assertions.assertEquals("1.1.0", stored(successor.id()).path("pav:version").asText());
    Assertions.assertEquals("bibo:draft", stored(successor.id()).path("bibo:status").asText());
  }

  @Test
  public void refusesPublishedDraftPredecessorViolationInvalidVersionContentChangeAndStaleEtag() throws Exception {
    Draft successor = publishAndCreateSuccessor("1.0.0", "1.0.1");
    JsonNode before = stored(successor.id());

    // Equal to predecessor
    Response equal = renumber(successor.id(), successor.etag(), withVersion(successor.document(), "1.0.0"));
    assertStatus(400, equal);
    Assertions.assertEquals("versionNotAbovePredecessor", json(equal).path("errorReasonKey").asText());

    // Lower than predecessor
    Response lower = renumber(successor.id(), successor.etag(), withVersion(successor.document(), "0.9.0"));
    assertStatus(400, lower);
    Assertions.assertEquals("versionNotAbovePredecessor", json(lower).path("errorReasonKey").asText());

    // Zero version
    Response zero = renumber(successor.id(), successor.etag(), withVersion(successor.document(), "0.0.0"));
    assertStatus(400, zero);
    Assertions.assertEquals("invalidVersion", json(zero).path("errorReasonKey").asText());

    // Content changed alongside version
    ObjectNode edited = withVersion(successor.document(), "2.0.0");
    edited.put("schema:name", "Mutated Name");
    Response contentChanged = renumber(successor.id(), successor.etag(), edited);
    assertStatus(400, contentChanged);
    Assertions.assertEquals("existingContentChanged", json(contentChanged).path("errorReasonKey").asText());

    // Missing If-Match -> 428; stale If-Match -> 412
    assertStatus(428, renumber(successor.id(), null, withVersion(successor.document(), "2.0.0")));
    assertStatus(412, renumber(successor.id(), "\"999\"", withVersion(successor.document(), "2.0.0")));

    // Ordinary PUT without transition still refuses pav:version change
    Response ordinary = asAuthor(route(successor.id())).header(HttpHeaders.IF_MATCH, successor.etag())
        .put(Entity.json(withVersion(successor.document(), "2.0.0").toString()));
    assertStatus(400, ordinary);
    Assertions.assertEquals("lifecycleChangeRefused", json(ordinary).path("errorReasonKey").asText());

    // Published revision is refused
    String predecessorId = successor.document().path("pav:previousVersion").asText();
    Response pubGet = asAuthor(route(predecessorId)).get();
    assertStatus(200, pubGet);
    String pubEtag = pubGet.getHeaderString(HttpHeaders.ETAG);
    JsonNode pubDoc = json(pubGet);
    Response publishedRefusal = renumber(predecessorId, pubEtag, withVersion(pubDoc, "2.0.0"));
    assertStatus(400, publishedRefusal);
    Assertions.assertEquals("publishedArtifactCanNotBeChanged", json(publishedRefusal).path("errorKey").asText());

    // Nothing was mutated by any refusal
    Assertions.assertEquals(before, stored(successor.id()));
  }
}
