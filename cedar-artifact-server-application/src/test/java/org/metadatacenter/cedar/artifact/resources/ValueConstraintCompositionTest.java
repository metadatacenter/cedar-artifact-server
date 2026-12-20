package org.metadatacenter.cedar.artifact.resources;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.client.MongoCollection;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.bson.Document;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.metadatacenter.artifacts.model.core.FieldSchemaArtifact;
import org.metadatacenter.artifacts.model.reader.ArtifactSourceParser;
import org.metadatacenter.artifacts.model.reader.JsonValueConstraintReader;
import org.metadatacenter.artifacts.model.reader.YamlArtifactReader;
import org.metadatacenter.artifacts.model.renderer.JsonArtifactRenderer;
import org.metadatacenter.artifacts.model.renderer.JsonValueConstraintRenderer;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintArtifact;
import org.metadatacenter.artifacts.model.valueconstraint.ValueConstraintProjection;
import org.metadatacenter.bridge.CedarDataServices;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.model.validation.CedarValidator;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Composed coded value constraints against the embedded store: a definition that references other definitions in
 * its values, in an intersection or in its exclusion, and a field bound to such a definition.
 *
 * <p>A write stores a reference only when it identifies, exactly, a published coded revision, and when following
 * references from there never returns to a revision already followed and stays within the resolution limits. The
 * reference guard holds off the deletion of a referenced revision while a write runs, and deletion of a revision
 * another value constraint references is refused until that one is gone. A field bound to a composed definition
 * carries a self-contained snapshot, checked against every revision it resolves.
 *
 * <p>Every refusal is shown to leave the store unchanged. The client authenticates every request with the internal
 * service key, as the resource server does.
 */
public class ValueConstraintCompositionTest extends ValueConstraintRestSupport {

  private static final String PIN = "a".repeat(64);
  private static final String FIELDS_ROUTE = "/template-fields";

  private MongoCollection<Document> fields;
  private final List<String> fieldIds = new ArrayList<>();
  private boolean previousBindingWrites;

  @BeforeEach
  public void enableBindingWrites() throws IOException {
    previousBindingWrites = TestUtil.getCedarConfig().getValueConstraintFeatures().isBindingWrites();
    JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
        Map.of("bindingWrites", true));
    fields = CedarDataServices.getInstance().getMongoClientFactoryForDocuments().getClient()
        .getDatabase(TestUtil.getCedarConfig().getArtifactServerConfig().getDatabaseName())
        .getCollection(TestUtil.getCedarConfig().getArtifactServerConfig()
            .getMongoCollectionName(CedarResourceType.FIELD));
  }

  @AfterEach
  public void removeFieldsAndRestoreBindingWrites() throws IOException {
    for (String id : fieldIds) {
      fields.deleteOne(new Document(LinkedData.ID, id));
    }
    fieldIds.clear();
    JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
        Map.of("bindingWrites", previousBindingWrites));
  }

  // ------------------------------------------------------------------------------------------------- operands

  private static ObjectNode classOperand(String code, String label) {
    ObjectNode operand = JsonMapper.MAPPER.createObjectNode();
    operand.put("type", "class");
    operand.put("sourceAcronym", "CL");
    operand.put("sourceSystem", "bioportal");
    operand.put("termIri", "http://purl.obolibrary.org/obo/CL_" + code);
    operand.put("termType", "class");
    operand.put("termLabel", label);
    pin(operand);
    return operand;
  }

  private static ObjectNode branchOperand() {
    ObjectNode operand = JsonMapper.MAPPER.createObjectNode();
    operand.put("type", "branch");
    operand.put("sourceAcronym", "CL");
    operand.put("sourceName", "Cell Ontology");
    operand.put("sourceSystem", "bioportal");
    operand.put("termBaseIri", "http://purl.obolibrary.org/obo/CL_0000066");
    operand.put("termBaseLabel", "epithelial cell");
    operand.put("termMaxDepth", 0);
    pin(operand);
    return operand;
  }

  private static void pin(ObjectNode operand) {
    operand.putObject("version").put("id", PIN).put("effectiveDate", "2026-07-01")
        .put("declaredVersion", "2026-07-01");
  }

  private static ObjectNode reference(String id, String version) {
    ObjectNode operand = JsonMapper.MAPPER.createObjectNode();
    operand.put("type", "reference");
    operand.put("id", id);
    operand.put("version", version);
    return operand;
  }

  private static ObjectNode intersection(ObjectNode... operands) {
    ObjectNode operand = JsonMapper.MAPPER.createObjectNode();
    operand.put("type", "intersection");
    ArrayNode of = operand.putArray("of");
    for (ObjectNode atom : operands) {
      of.add(atom);
    }
    return operand;
  }

  private static ArrayNode list(ObjectNode... operands) {
    ArrayNode array = JsonMapper.MAPPER.createArrayNode();
    for (ObjectNode operand : operands) {
      array.add(operand);
    }
    return array;
  }

  /** A new draft body with these coded rules: no identifier and no lifecycle. */
  private static ObjectNode codedDraft(String name, ArrayNode values, @Nullable ArrayNode exclude) throws IOException {
    ObjectNode body = newDraftJson();
    body.put("schema:name", name);
    body.put("schema:description", name + ".");
    ObjectNode rules = body.putObject("_valueConstraints");
    rules.put("datatype", "iri");
    rules.set("values", values);
    if (exclude != null) {
      rules.set("exclude", exclude);
    }
    return body;
  }

  // -------------------------------------------------------------------------------------------------- writes

  private Response create(ObjectNode body) {
    return asAuthor(route()).post(Entity.json(body.toString()));
  }

  private Draft draft(ObjectNode body) throws IOException {
    Response response = create(body);
    assertStatus(201, response);
    return new Draft(json(response), response.getHeaderString(HttpHeaders.ETAG));
  }

  private Response publish(Draft draft, String version) {
    ObjectNode body = draft.document().deepCopy();
    body.put("bibo:status", "bibo:published");
    body.put("pav:version", version);
    return asAuthor(route(draft.id()) + "?" + TRANSITION + "=publish").header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json(body.toString()));
  }

  /** A coded definition stored and published at 1.0.0 through the write routes. */
  private JsonNode published(ObjectNode body) throws IOException {
    Response response = publish(draft(body), "1.0.0");
    assertStatus(200, response);
    return json(response);
  }

  private JsonNode publishedClasses(String name, String... codes) throws IOException {
    ArrayNode values = JsonMapper.MAPPER.createArrayNode();
    for (String code : codes) {
      values.add(classOperand(code, name + " " + code));
    }
    return published(codedDraft(name, values, null));
  }

  /** A published coded revision written straight to the store, as no write route would accept it. */
  private String seedPublished(String id, ArrayNode values) throws IOException {
    ObjectNode document = codedDraft("Seeded " + id.substring(id.length() - 4), values, null);
    document.put(LinkedData.ID, id);
    document.put("pav:version", "1.0.0");
    document.put("bibo:status", "bibo:published");
    service.createValueConstraintWithRevision(document);
    return id;
  }

  private String newId() {
    return linkedDataUtil.buildNewLinkedDataId(CedarResourceType.VALUE_CONSTRAINT);
  }

  private static String id(JsonNode document) {
    return document.path(LinkedData.ID).asText();
  }

  private Response delete(String id) {
    return asAuthor(route(id)).header(HttpHeaders.IF_MATCH, "*").delete();
  }

  private List<String> referrers(String id) throws IOException {
    Response response = asAuthor(route(id) + "/references").get();
    assertStatus(200, response);
    List<String> ids = new ArrayList<>();
    json(response).path("references").forEach(entry -> ids.add(entry.asText()));
    return ids;
  }

  /** A refusal with this status and reason that left the store as it was. */
  private void assertRefused(Response response, int status, String reason, long countBefore) throws IOException {
    assertStatus(status, response);
    JsonNode error = json(response);
    Assertions.assertEquals(reason, error.path("errorReasonKey").asText(), error.toString());
    Assertions.assertEquals(countBefore, storedCount(), "a refused write changed the store");
  }

  private static void assertReadableAndValid(JsonNode stored) throws Exception {
    ValueConstraintArtifact model = new JsonValueConstraintReader()
        .readValueConstraintArtifact((ObjectNode) stored.deepCopy());
    Assertions.assertEquals(stored, new JsonValueConstraintRenderer().renderValueConstraintArtifact(model));
    Assertions.assertTrue(new CedarValidator().validateValueConstraint(stored).canSave());
  }

  // ------------------------------------------------------------------------------------------- composed rules

  @Test
  public void aComposedDraftIsStoredAndPublishedWithEveryOperandAsStated() throws Exception {
    JsonNode cells = publishedClasses("Approved cells", "9000001", "9000002");
    JsonNode chained = published(codedDraft("Approved and control",
        list(reference(id(cells), "1.0.0"), classOperand("0000540", "neuron")), null));
    JsonNode withdrawn = publishedClasses("Withdrawn cells", "9000002");

    ObjectNode body = codedDraft("Approved epithelial cells",
        list(intersection(branchOperand(), reference(id(chained), "1.0.0")), classOperand("0000540", "neuron")),
        list(reference(id(withdrawn), "1.0.0")));
    Draft draft = draft(body);
    Assertions.assertEquals(body.get("_valueConstraints"), draft.document().get("_valueConstraints"),
        "a composed definition is stored as stated");
    assertReadableAndValid(stored(draft.id()));

    Response publication = publish(draft, "1.0.0");
    assertStatus(200, publication);
    JsonNode published = json(publication);
    Assertions.assertEquals(body.get("_valueConstraints"), published.get("_valueConstraints"));
    Response exact = asAuthor(route(draft.id()) + "?exact_version=1.0.0").get();
    assertStatus(200, exact);
    Assertions.assertEquals(published, json(exact));
    assertReadableAndValid(published);

    // A chain A -> B -> C reads back through every link.
    JsonNode head = published(codedDraft("Chain head", list(reference(draft.id(), "1.0.0")), null));
    Assertions.assertEquals(draft.id(), head.at("/_valueConstraints/values/0/id").asText());
  }

  @Test
  public void aReferenceMustIdentifyAnExactPublishedCodedRevision() throws Exception {
    JsonNode cells = publishedClasses("Referenced cells", "9000011");
    Draft unpublished = draft(codedDraft("Unpublished cells", list(classOperand("9000012", "draft cell")), null));
    Draft text = draft(newDraftJson());
    Response textPublication = publish(text, "1.0.0");
    assertStatus(200, textPublication);
    long count = storedCount();

    assertRefused(create(codedDraft("Refers to a draft", list(reference(unpublished.id(), "0.0.1")), null)),
        400, "not-published", count);
    assertRefused(create(codedDraft("Refers to nothing", list(reference(newId(), "1.0.0")), null)),
        400, "dependency-unavailable", count);
    assertRefused(create(codedDraft("Refers to another version", list(reference(id(cells), "2.0.0")), null)),
        400, "version-mismatch", count);
    Response textual = create(codedDraft("Refers to text", list(reference(text.id(), "1.0.0")), null));
    assertRefused(textual, 400, "incompatible-datatype", count);
    Assertions.assertEquals("/_valueConstraints/values/0", json(textual).at("/parameters/path").asText());

    // The same checks hold inside an intersection and an exclusion.
    Response inIntersection = create(codedDraft("Intersects a draft",
        list(intersection(branchOperand(), reference(unpublished.id(), "0.0.1"))), null));
    assertRefused(inIntersection, 400, "not-published", count);
    Assertions.assertEquals("/_valueConstraints/values/0/of/1/id",
        json(inIntersection).at("/parameters/path").asText());
    Response inExclusion = create(codedDraft("Excludes a draft", list(classOperand("9000013", "cell")),
        list(reference(unpublished.id(), "0.0.1"))));
    assertRefused(inExclusion, 400, "not-published", count);
    Assertions.assertEquals("/_valueConstraints/exclude/0/id", json(inExclusion).at("/parameters/path").asText());
  }

  @Test
  public void aReferenceThatReturnsToARevisionInItsChainIsRefused() throws Exception {
    long count = storedCount();

    // A definition that names itself.
    String self = newId();
    ObjectNode selfReferring = codedDraft("Refers to itself", list(reference(self, "0.0.1")), null);
    selfReferring.put(LinkedData.ID, self);
    Response selfRefused = asAuthor(route(self)).put(Entity.json(selfReferring.toString()));
    assertRefused(selfRefused, 400, "invalid-rule", count);
    Assertions.assertEquals("dependency-cycle", json(selfRefused).at("/parameters/failure").asText());

    // Two stored revisions that refer to each other, A -> B -> A, which no write route would have accepted.
    String a = newId();
    String b = newId();
    seedPublished(a, list(reference(b, "1.0.0")));
    seedPublished(b, list(reference(a, "1.0.0")));
    count = storedCount();
    Response cycle = create(codedDraft("Enters a cycle", list(reference(a, "1.0.0")), null));
    assertRefused(cycle, 400, "invalid-rule", count);
    Assertions.assertEquals("dependency-cycle", json(cycle).at("/parameters/failure").asText());

    // A stored revision that refers back to the identity being written.
    String target = newId();
    String back = seedPublished(newId(), list(reference(target, "0.0.1")));
    count = storedCount();
    ObjectNode closing = codedDraft("Closes a cycle", list(reference(back, "1.0.0")), null);
    closing.put(LinkedData.ID, target);
    Response closed = asAuthor(route(target)).put(Entity.json(closing.toString()));
    assertRefused(closed, 400, "invalid-rule", count);
    Assertions.assertEquals("dependency-cycle", json(closed).at("/parameters/failure").asText());
  }

  @Test
  public void aResolutionDeeperThanTheLimitIsRefused() throws Exception {
    int depth = ValueConstraintProjection.Limits.DEFAULT.maxDepth() + 1;
    String next = seedPublished(newId(), list(classOperand("9000021", "leaf")));
    for (int i = 0; i < depth; i++) {
      next = seedPublished(newId(), list(reference(next, "1.0.0")));
    }
    long count = storedCount();
    assertRefused(create(codedDraft("Too deep", list(reference(next, "1.0.0")), null)), 400, "dependency-limit",
        count);
  }

  @Test
  public void aReplacementVerifiesTheReferencesItStates() throws Exception {
    JsonNode cells = publishedClasses("Replacement cells", "9000031");
    Draft unpublished = draft(codedDraft("Replacement draft", list(classOperand("9000032", "cell")), null));
    Draft draft = draft(codedDraft("Being replaced", list(reference(id(cells), "1.0.0")), null));
    long count = storedCount();

    ObjectNode refused = draft.document().deepCopy();
    ((ArrayNode) refused.at("/_valueConstraints/values")).add(reference(unpublished.id(), "0.0.1"));
    Response refusal = asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json(refused.toString()));
    assertRefused(refusal, 400, "not-published", count);
    Assertions.assertEquals(draft.document(), stored(draft.id()), "a refused replacement changed the draft");

    JsonNode more = publishedClasses("More cells", "9000033");
    ObjectNode accepted = draft.document().deepCopy();
    ((ArrayNode) accepted.at("/_valueConstraints/values")).add(reference(id(more), "1.0.0"));
    Response replaced = asAuthor(route(draft.id())).header(HttpHeaders.IF_MATCH, draft.etag())
        .put(Entity.json(accepted.toString()));
    assertStatus(200, replaced);
    Assertions.assertEquals(id(more), stored(draft.id()).at("/_valueConstraints/values/1/id").asText());
  }

  @Test
  public void aCopyOfAComposedDefinitionKeepsItsReferences() throws Exception {
    JsonNode cells = publishedClasses("Copied cells", "9000041");
    JsonNode source = published(codedDraft("Copy source", list(reference(id(cells), "1.0.0")),
        list(classOperand("9000042", "excluded cell"))));
    ObjectNode copy = codedDraft("Copy of the source", (ArrayNode) source.at("/_valueConstraints/values").deepCopy(),
        (ArrayNode) source.at("/_valueConstraints/exclude").deepCopy());
    copy.put("pav:derivedFrom", id(source));

    Response created = asAuthor(route() + "?" + TRANSITION + "=copy").post(Entity.json(copy.toString()));
    assertStatus(201, created);
    JsonNode stored = stored(id(json(created)));
    Assertions.assertEquals(source.get("_valueConstraints"), stored.get("_valueConstraints"));
    Assertions.assertTrue(referrers(id(cells)).contains(id(stored)), "the copy is a new referrer");
  }

  // ---------------------------------------------------------------------------------------- delete protection

  @Test
  public void aReferencedRevisionCanNotBeDeletedUntilItsReferrerIsGone() throws Exception {
    JsonNode referenced = publishedClasses("Referenced for deletion", "9000051");
    Draft referrer = draft(codedDraft("Referrer", list(reference(id(referenced), "1.0.0")), null));
    Assertions.assertEquals(List.of(referrer.id()), referrers(id(referenced)));

    long count = storedCount();
    try (Response refused = delete(id(referenced))) {
      Assertions.assertEquals(409, refused.getStatus());
    }
    Assertions.assertEquals(count, storedCount());
    Assertions.assertEquals(referenced, stored(id(referenced)), "a refused deletion changed the revision");

    try (Response removed = delete(referrer.id())) {
      Assertions.assertEquals(204, removed.getStatus());
    }
    Assertions.assertEquals(List.of(), referrers(id(referenced)));
    try (Response removed = delete(id(referenced))) {
      Assertions.assertEquals(204, removed.getStatus());
    }
    Assertions.assertNull(snapshot(id(referenced)));
  }

  @Test
  public void aWriteIsRefusedWhileARevisionItReferencesIsBeingDeleted() throws Exception {
    JsonNode referenced = publishedClasses("Being deleted", "9000061");
    UUID operation = UUID.randomUUID();
    Response reserved = asAuthor(route() + "/deletion-reservations")
        .post(Entity.json(Map.of("operation", operation.toString(), "ids", List.of(id(referenced)),
            "release", false)));
    assertStatus(204, reserved);
    try {
      long count = storedCount();
      assertRefused(create(codedDraft("Races a deletion", list(reference(id(referenced), "1.0.0")), null)),
          409, "dependency-unavailable", count);
    } finally {
      Response released = asAuthor(route() + "/deletion-reservations")
          .post(Entity.json(Map.of("operation", operation.toString(), "ids", List.of(), "release", true)));
      assertStatus(204, released);
    }
    assertStatus(201, create(codedDraft("After the deletion ended", list(reference(id(referenced), "1.0.0")),
        null)));
  }

  // ----------------------------------------------------------------------------------------------- bound field

  /** A controlled-term field bound to the revision, with the snapshot projected from the stored revisions. */
  private ObjectNode boundField(String id, String version) throws IOException {
    String yaml = """
        type: controlled-term-field
        name: Cell type
        description: The cell type observed.
        constraint:
          id: %s
          version: %s
        """.formatted(id, version);
    FieldSchemaArtifact field = new YamlArtifactReader(true).readFieldSchemaArtifact(ArtifactSourceParser.yaml(yaml));
    FieldSchemaArtifact projected = ValueConstraintProjection.resolve(field, revisionId -> {
      try {
        JsonNode stored = service.findValueConstraint(revisionId.toString());
        if (stored == null) {
          return Optional.empty();
        }
        ObjectNode copy = (ObjectNode) stored.deepCopy();
        MongoUtils.removeIdField(copy);
        return Optional.of(new JsonValueConstraintReader().readValueConstraintArtifact(copy));
      } catch (IOException e) {
        throw new AssertionError(e);
      }
    });
    ObjectNode json = new JsonArtifactRenderer().renderFieldSchemaArtifact(projected);
    json.putNull(LinkedData.ID);
    return json;
  }

  private Response createField(ObjectNode field) {
    return asAuthor(baseTestUrl + FIELDS_ROUTE + "?resolve_bindings=true").post(Entity.json(field.toString()));
  }

  @Test
  public void aFieldBoundToAComposedDefinitionCarriesAVerifiedSelfContainedSnapshot() throws Exception {
    JsonNode leaf = publishedClasses("Leaf cells", "9000071", "9000072");
    JsonNode middle = published(codedDraft("Middle", list(reference(id(leaf), "1.0.0")), null));
    JsonNode composed = published(codedDraft("Composed for a field",
        list(intersection(branchOperand(), reference(id(middle), "1.0.0"))),
        list(classOperand("9000072", "withdrawn cell"))));

    ObjectNode field = boundField(id(composed), "1.0.0");
    JsonNode nested = field.at("/_valueConstraints/values/0/of/1/resolved/values/0/resolved/values/0");
    Assertions.assertEquals("http://purl.obolibrary.org/obo/CL_9000071", nested.path("termIri").asText(),
        "the snapshot holds the rules of every revision it resolves: " + field.get("_valueConstraints"));

    Response created = createField(field);
    assertStatus(201, created);
    String fieldId = id(json(created));
    fieldIds.add(fieldId);
    Assertions.assertEquals(field.get("_valueConstraints"), json(created).get("_valueConstraints"));

    // A snapshot whose resolved rules differ from the referenced revision's is refused.
    ObjectNode tampered = boundField(id(composed), "1.0.0");
    ((ObjectNode) tampered.at("/_valueConstraints/values/0/of/1/resolved/values/0/resolved/values/0"))
        .put("termLabel", "not the stored label");
    long fieldsBefore = fields.countDocuments();
    Response refused = createField(tampered);
    assertStatus(400, refused);
    Assertions.assertEquals("bindingSnapshotMismatch", json(refused).path("errorReasonKey").asText());
    Assertions.assertEquals(fieldsBefore, fields.countDocuments());

    // Every revision the snapshot resolves is in use, the transitive ones included.
    for (JsonNode used : List.of(composed, middle, leaf)) {
      try (Response blocked = delete(id(used))) {
        Assertions.assertEquals(409, blocked.getStatus(), id(used));
      }
    }
    Assertions.assertTrue(referrers(id(leaf)).contains(fieldId));
  }

  // ------------------------------------------------------------------------------------------ composition switch

  private static void composition(boolean enabled) throws IOException {
    JsonMapper.MAPPER.updateValue(TestUtil.getCedarConfig().getValueConstraintFeatures(),
        Map.of("composition", enabled));
  }

  @Test
  public void compositionIsEnabledByDefault() {
    Assertions.assertTrue(TestUtil.getCedarConfig().getValueConstraintFeatures().isComposition());
  }

  /**
   * With composition disabled, every write of a definition stating a reference, an intersection or an exclusion is
   * refused with 403 compositionDisabled and leaves the store unchanged: a create, a copy, a replacement and a
   * publication. A flat definition is still created and published, and every stored definition is still read.
   */
  @Test
  public void withCompositionDisabledCompositeWritesAreRefusedWhileFlatWritesAndReadsWork() throws Exception {
    JsonNode cells = publishedClasses("Switch cells", "9000091");
    ObjectNode referencing = codedDraft("Switch reference", list(reference(id(cells), "1.0.0")), null);
    ObjectNode intersecting = codedDraft("Switch intersection",
        list(intersection(branchOperand(), classOperand("9000092", "switch cell"))), null);
    ObjectNode excluding = codedDraft("Switch exclusion", list(branchOperand()),
        list(classOperand("9000093", "excluded cell")));
    Draft composedDraft = draft(referencing.deepCopy());

    composition(false);
    try {
      long count = storedCount();
      for (ObjectNode body : List.of(referencing, intersecting, excluding)) {
        assertRefused(create(body), 403, "compositionDisabled", count);
      }
      String copyId = newId();
      ObjectNode copy = referencing.deepCopy().put(LinkedData.ID, copyId).put("pav:derivedFrom", composedDraft.id());
      assertRefused(asAuthor(route(copyId) + "?" + TRANSITION + "=copy").put(Entity.json(copy.toString())), 403,
          "compositionDisabled", count);

      ObjectNode replacement = composedDraft.document().deepCopy();
      replacement.put("schema:description", "Edited while composition is disabled.");
      assertRefused(asAuthor(route(composedDraft.id())).header(HttpHeaders.IF_MATCH, composedDraft.etag())
          .put(Entity.json(replacement.toString())), 403, "compositionDisabled", count);
      assertRefused(publish(composedDraft, "1.0.0"), 403, "compositionDisabled", count);
      Assertions.assertEquals(composedDraft.document(), stored(composedDraft.id()),
          "a refused write leaves the stored draft as it was");

      Response read = asAuthor(route(composedDraft.id())).get();
      assertStatus(200, read);
      Assertions.assertEquals(composedDraft.document(), json(read));

      Draft flat = draft(codedDraft("Switch flat", list(classOperand("9000094", "flat cell")), null));
      assertStatus(200, publish(flat, "1.0.0"));
      Assertions.assertEquals(count + 1, storedCount());
    } finally {
      composition(true);
    }
    assertStatus(200, publish(composedDraft, "1.0.0"));
  }
}
