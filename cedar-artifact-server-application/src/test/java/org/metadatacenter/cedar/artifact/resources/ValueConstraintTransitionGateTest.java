package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.artifact.resources.ValueConstraintWriteGate.Refusal;
import org.metadatacenter.cedar.artifact.resources.ValueConstraintWriteGate.Transition;
import org.metadatacenter.cedar.artifact.resources.ValueConstraintWriteGate.TransitionRequest;
import org.metadatacenter.util.json.JsonMapper;

import java.util.List;

/**
 * The decision whether a value-constraint write is an ordinary draft write, a trusted lifecycle transition or a
 * refusal, and the pure checks the publication transition applies to a body.
 */
public class ValueConstraintTransitionGateTest {

  @Test
  public void noParameterIsAnOrdinaryWrite() {
    Assertions.assertTrue(ValueConstraintWriteGate.transition("PUT", null, true).ordinary());
    Assertions.assertTrue(ValueConstraintWriteGate.transition("POST", List.of(), false).ordinary());
  }

  @Test
  public void eachTransitionNeedsItsOwnMethod() {
    // A copy and a successor are minted by POST or created at a chosen identity by PUT.
    for (String method : List.of("POST", "PUT")) {
      Assertions.assertEquals(new TransitionRequest(Transition.COPY, null),
          ValueConstraintWriteGate.transition(method, List.of("copy"), true));
      Assertions.assertEquals(Refusal.TRUSTED_SERVICE_REQUIRED,
          ValueConstraintWriteGate.transition(method, List.of("copy"), false).refusal());
      Assertions.assertEquals(new TransitionRequest(Transition.SUCCESSOR, null),
          ValueConstraintWriteGate.transition(method, List.of("successor"), true));
      Assertions.assertEquals(Refusal.TRUSTED_SERVICE_REQUIRED,
          ValueConstraintWriteGate.transition(method, List.of("successor"), false).refusal());
    }
    Assertions.assertEquals(new TransitionRequest(Transition.PUBLISH, null),
        ValueConstraintWriteGate.transition("PUT", List.of("publish"), true));
    Assertions.assertEquals(new TransitionRequest(Transition.RENUMBER, null),
        ValueConstraintWriteGate.transition("PUT", List.of("renumber"), true));
    Assertions.assertEquals(Refusal.UNEXPECTED_TRANSITION,
        ValueConstraintWriteGate.transition("POST", List.of("publish"), true).refusal());
    Assertions.assertEquals(Refusal.UNEXPECTED_TRANSITION,
        ValueConstraintWriteGate.transition("POST", List.of("renumber"), true).refusal());
    Assertions.assertEquals(Refusal.UNEXPECTED_TRANSITION,
        ValueConstraintWriteGate.transition("DELETE", List.of("successor"), true).refusal());
    Assertions.assertEquals(Refusal.UNEXPECTED_TRANSITION,
        ValueConstraintWriteGate.transition("DELETE", List.of("publish"), true).refusal());
    Assertions.assertEquals(Refusal.UNEXPECTED_TRANSITION,
        ValueConstraintWriteGate.transition("DELETE", List.of("renumber"), true).refusal());
  }

  @Test
  public void anEmptyUnknownOrRepeatedValueIsRefusedNotIgnored() {
    for (List<String> values : List.of(List.of(""), List.of("PUBLISH"), List.of("unpublish"), List.of("restore"),
        List.of("publish", "publish"), List.of("publish", "successor"))) {
      TransitionRequest request = ValueConstraintWriteGate.transition("PUT", values, true);
      Assertions.assertFalse(request.ordinary(), values.toString());
      Assertions.assertEquals(Refusal.UNEXPECTED_TRANSITION, request.refusal(), values.toString());
    }
  }

  @Test
  public void aTransitionNeedsTheVerifiedInternalService() {
    Assertions.assertEquals(Refusal.TRUSTED_SERVICE_REQUIRED,
        ValueConstraintWriteGate.transition("PUT", List.of("publish"), false).refusal());
    Assertions.assertEquals(Refusal.TRUSTED_SERVICE_REQUIRED,
        ValueConstraintWriteGate.transition("PUT", List.of("renumber"), false).refusal());
    Assertions.assertEquals(Refusal.TRUSTED_SERVICE_REQUIRED,
        ValueConstraintWriteGate.transition("POST", List.of("successor"), false).refusal());
  }

  @Test
  public void transitionCodesAreStable() {
    Assertions.assertEquals("value_constraint_transition", ValueConstraintWriteGate.TRANSITION_PARAMETER);
    Assertions.assertEquals("unexpectedTransition", Refusal.UNEXPECTED_TRANSITION.code());
    Assertions.assertEquals("trustedServiceRequired", Refusal.TRUSTED_SERVICE_REQUIRED.code());
    Assertions.assertEquals("lifecycleUnavailable", Refusal.LIFECYCLE_UNAVAILABLE.code());
    Assertions.assertEquals("publish", Transition.PUBLISH.value());
    Assertions.assertEquals("renumber", Transition.RENUMBER.value());
    Assertions.assertEquals("successor", Transition.SUCCESSOR.value());
  }

  @Test
  public void deletionNeverAcceptsPublicationOrSuccessorFlags() {
    for (Transition transition : Transition.values()) {
      Assertions.assertEquals(Refusal.UNEXPECTED_TRANSITION, ValueConstraintWriteGate.transition("DELETE",
          java.util.List.of(transition.value()), true).refusal());
    }
  }

  // ---------------------------------------------------------------------------------------- publication checks

  private static JsonNode json(String text) throws Exception {
    return JsonMapper.STRICT_MAPPER.readTree(text);
  }

  @Test
  public void aPublicationMayChangeOnlyTheLifecycleAndProvenance() throws Exception {
    JsonNode draft = json("{\"pav:version\":\"0.0.1\",\"bibo:status\":\"bibo:draft\",\"schema:name\":\"A\","
        + "\"pav:lastUpdatedOn\":\"2026-01-01\",\"_valueConstraints\":{\"datatype\":\"xsd:string\",\"maxLength\":4}}");
    JsonNode published = json("{\"pav:version\":\"1.2.2\",\"bibo:status\":\"bibo:published\",\"schema:name\":\"A\","
        + "\"pav:lastUpdatedOn\":\"2026-02-01\",\"_valueConstraints\":{\"datatype\":\"xsd:string\",\"maxLength\":4}}");
    Assertions.assertNull(ValueConstraintsResource.firstChange(draft, published, "", true));

    JsonNode renamed = published.deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode) renamed).put("schema:name", "B");
    Assertions.assertEquals("/schema:name", ValueConstraintsResource.firstChange(draft, renamed, "", true));

    JsonNode loosened = published.deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode) loosened.get("_valueConstraints")).put("maxLength", 5);
    Assertions.assertEquals("/_valueConstraints/maxLength",
        ValueConstraintsResource.firstChange(draft, loosened, "", true));

    JsonNode dropped = published.deepCopy();
    ((com.fasterxml.jackson.databind.node.ObjectNode) dropped.get("_valueConstraints")).remove("maxLength");
    Assertions.assertEquals("/_valueConstraints/maxLength",
        ValueConstraintsResource.firstChange(draft, dropped, "", true));
  }

  @Test
  public void aStoredPinMustReappearUnchangedWhileANewPinMayBeAdded() throws Exception {
    JsonNode draft = json("{\"_valueConstraints\":{\"values\":["
        + "{\"type\":\"branch\",\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"aaaa\"}},"
        + "{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"}]}}");
    JsonNode frozen = json("{\"_valueConstraints\":{\"values\":["
        + "{\"type\":\"branch\",\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"aaaa\"}},"
        + "{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\",\"version\":{\"id\":\"bbbb\"}}]}}");
    Assertions.assertNull(ValueConstraintsResource.firstChange(draft, frozen, "", true),
        "adding a pin to a floating term keeps everything the draft stores");

    JsonNode repinned = json("{\"_valueConstraints\":{\"values\":["
        + "{\"type\":\"branch\",\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"cccc\"}},"
        + "{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\",\"version\":{\"id\":\"bbbb\"}}]}}");
    Assertions.assertEquals("/_valueConstraints/values/0/version/id",
        ValueConstraintsResource.firstChange(draft, repinned, "", true));

    JsonNode reordered = json("{\"_valueConstraints\":{\"values\":["
        + "{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\",\"version\":{\"id\":\"bbbb\"}},"
        + "{\"type\":\"branch\",\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"aaaa\"}}]}}");
    Assertions.assertNotNull(ValueConstraintsResource.firstChange(draft, reordered, "", true));

    JsonNode extended = json("{\"_valueConstraints\":{\"values\":["
        + "{\"type\":\"branch\",\"sourceAcronym\":\"CL\",\"version\":{\"id\":\"aaaa\"}},"
        + "{\"type\":\"ontology\",\"sourceAcronym\":\"DOID\"},{\"type\":\"ontology\",\"sourceAcronym\":\"NCIT\"}]}}");
    Assertions.assertEquals("/_valueConstraints/values",
        ValueConstraintsResource.firstChange(draft, extended, "", true));
  }

  @Test
  public void lifecycleKeysAreSkippedOnlyAtTheTopLevel() throws Exception {
    JsonNode draft = json("{\"_valueConstraints\":{\"pav:version\":\"1\"}}");
    JsonNode changed = json("{\"_valueConstraints\":{\"pav:version\":\"2\"}}");
    Assertions.assertEquals("/_valueConstraints/pav:version",
        ValueConstraintsResource.firstChange(draft, changed, "", true));
  }

  @Test
  public void versionsCompareNumerically() {
    Assertions.assertTrue(ValueConstraintsResource.compareVersions("1.10.0", "1.9.9") > 0);
    Assertions.assertTrue(ValueConstraintsResource.compareVersions("0.0.1", "1.2.2") < 0);
    Assertions.assertEquals(0, ValueConstraintsResource.compareVersions("1.2.2", "1.2.2"));
    Assertions.assertTrue(ValueConstraintsResource.compareVersions("2.0.0", "1.99999999999999999999.0") > 0);
  }
}
