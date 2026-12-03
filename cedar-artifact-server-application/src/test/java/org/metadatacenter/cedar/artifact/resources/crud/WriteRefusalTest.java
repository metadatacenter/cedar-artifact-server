package org.metadatacenter.cedar.artifact.resources.crud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.client.Invocation;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.client.ClientProperties;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;
import org.metadatacenter.util.test.InMemoryUserService;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Named.named;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_IS_BASED_ON;

/**
 * The artifact server refuses each write below, and every refusal leaves storage as it was.
 *
 * <p>A verbatim write stores the document it is sent or nothing. It cannot keep that promise for a YAML
 * body, which is transcoded, for an identifier that holds nothing, which would make it a create, or for a
 * child identifier that is not an absolute IRI, which an ordinary write would mint over. An ordinary write
 * normalizes what it is sent before storing it, and is refused when the normalized document is invalid
 * even though the request was not. The inclusion route replaces a template and never creates one.
 *
 * <p>An ordinary update is refused when its body names another artifact, is empty or asks for the compact
 * form, and an update or a deletion is refused to a user without its permission or at an identifier that is
 * not a URL. The instance resource makes each of these checks with its own copy of the code.
 */
public class WriteRefusalTest extends AbstractResourceCrudTest {

  private static final String APPLICATION_YAML = "application/yaml";
  private static final String TEMPORARY_ID = "tmp-1729";

  private static final String TEMPLATE_WITH_NESTED_CHILDREN = """
      type: template
      name: Refusal Template
      children:
        - key: note
          type: text-field
          name: Note
        - key: address
          type: element
          name: Address
          children:
            - key: street
              type: text-field
              name: Street
      """;

  private static final String ELEMENT_WITH_A_CHILD = """
      type: element
      name: Refusal Element
      children:
        - key: street
          type: text-field
          name: Street
      """;

  private String route(CedarResourceType type) {
    return TestUtil.getResourceUrlRoute(baseTestUrl, type);
  }

  private String url(CedarResourceType type, String id) {
    return route(type) + "/" + URLEncoder.encode(id, StandardCharsets.UTF_8);
  }

  private ObjectNode createFromYaml(CedarResourceType type, String yaml) {
    try (Response created = testClient.target(route(type)).property(ClientProperties.READ_TIMEOUT, 15000)
        .request("application/json").header("Authorization", authHeader)
        .post(Entity.entity(yaml, APPLICATION_YAML))) {
      String body = created.readEntity(String.class);
      Assertions.assertEquals(201, created.getStatus(), body);
      ObjectNode stored = (ObjectNode) JsonMapper.STRICT_MAPPER.readTree(body);
      createdResources.put(stored.get(LinkedData.ID).asText(), type);
      return stored;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private ObjectNode createTemplate() {
    return createFromYaml(CedarResourceType.TEMPLATE, TEMPLATE_WITH_NESTED_CHILDREN);
  }

  private ObjectNode create(CedarResourceType type) {
    return switch (type) {
      case TEMPLATE -> createTemplate();
      case ELEMENT -> createFromYaml(type, ELEMENT_WITH_A_CHILD);
      case FIELD -> createFromYaml(type, "type: text-field\nname: Refusal Field\n");
      case INSTANCE -> createFromYaml(type, "type: instance\nname: Refusal Instance\nisBasedOn: "
          + createTemplate().get(LinkedData.ID).asText() + "\n");
      default -> throw new IllegalArgumentException(type.toString());
    };
  }

  /** Reads the artifact as storage holds it, or null when there is none, leaving out Mongo's own key. */
  private static JsonNode stored(CedarResourceType type, String id) throws IOException {
    JsonNode document = switch (type) {
      case TEMPLATE -> TestUtil.templateService.findTemplate(id);
      case ELEMENT -> TestUtil.templateElementService.findTemplateElement(id);
      case FIELD -> TestUtil.templateFieldService.findTemplateField(id);
      case INSTANCE -> TestUtil.templateInstanceService.findTemplateInstance(id);
      default -> throw new IllegalArgumentException(type.toString());
    };
    if (document != null) {
      MongoUtils.removeIdField(document);
    }
    return document;
  }

  /** Replaces what storage holds, past every check a write makes, as a legacy write once did. */
  private static void storeUnchecked(CedarResourceType type, String id, JsonNode document) throws Exception {
    switch (type) {
      case TEMPLATE -> TestUtil.templateService.updateTemplate(id, document.deepCopy(),
          TestUtil.templateService.getTemplateRevision(id));
      case ELEMENT -> TestUtil.templateElementService.updateTemplateElement(id, document.deepCopy(),
          TestUtil.templateElementService.getTemplateElementRevision(id));
      case FIELD -> TestUtil.templateFieldService.updateTemplateField(id, document.deepCopy(),
          TestUtil.templateFieldService.getTemplateFieldRevision(id));
      case INSTANCE -> TestUtil.templateInstanceService.updateTemplateInstance(id, document.deepCopy(),
          TestUtil.templateInstanceService.getTemplateInstanceRevision(id));
      default -> throw new IllegalArgumentException(type.toString());
    }
  }

  private record Reply(int status, JsonNode body) {
    String errorKey() {
      return body.path("errorKey").asText();
    }
  }

  private Reply reply(Response response) throws IOException {
    try (response) {
      String entity = response.readEntity(String.class);
      return new Reply(response.getStatus(), entity == null || entity.isBlank()
          ? JsonMapper.STRICT_MAPPER.createObjectNode() : JsonMapper.STRICT_MAPPER.readTree(entity));
    }
  }

  private Invocation.Builder verbatim(CedarResourceType type, String id, boolean withEtag) {
    String admin = TestAuthUtil.getAdminUserAuthHeader(TestUtil.getCedarConfig());
    Invocation.Builder request = testClient.target(url(type, id)).queryParam("verbatim", true)
        .property(ClientProperties.READ_TIMEOUT, 15000)
        .request("application/json").header("Authorization", admin);
    return withEtag ? request.header("If-Match", currentEtag(url(type, id), admin)) : request;
  }

  private Reply verbatimPut(CedarResourceType type, String id, JsonNode body) throws IOException {
    return reply(verbatim(type, id, true).put(Entity.json(body.toString())));
  }

  private static void assertVerbatimRefused(Reply reply) {
    Assertions.assertEquals(400, reply.status(), reply.body().toString());
    Assertions.assertEquals(CedarErrorKey.VERBATIM_WRITE_REFUSED.getValue(), reply.errorKey(),
        reply.body().toString());
  }

  // Verbatim writes

  /** The YAML a write of this kind takes, restating the stored artifact's name and, for an instance, its template. */
  private static String yamlFor(CedarResourceType type, JsonNode artifact) {
    return switch (type) {
      case TEMPLATE -> TEMPLATE_WITH_NESTED_CHILDREN;
      case ELEMENT -> ELEMENT_WITH_A_CHILD;
      case FIELD -> "type: text-field\nname: Refusal Field\n";
      case INSTANCE -> "type: instance\nname: Refusal Instance\nisBasedOn: "
          + artifact.get(SCHEMA_IS_BASED_ON).asText() + "\n";
      default -> throw new IllegalArgumentException(type.toString());
    };
  }

  /**
   * Every kind refuses a verbatim YAML body. The instance resource keeps its own copy of this refusal,
   * which the template, element and field cases do not reach.
   */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void aVerbatimWriteWithAYamlBodyIsRefused(CedarResourceType type) throws Exception {
    ObjectNode created = create(type);
    String id = created.get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);

    Reply written = reply(verbatim(type, id, true).put(Entity.entity(yamlFor(type, created), APPLICATION_YAML)));

    assertVerbatimRefused(written);
    Assertions.assertEquals(before, stored(type, id));
  }

  /** Every kind refuses a verbatim write to an identifier that holds nothing, the instance resource by its own copy. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void aVerbatimWriteToAnIdentifierThatHoldsNothingIsRefusedAndCreatesNothing(CedarResourceType type)
      throws Exception {
    ObjectNode source = create(type);
    String id = linkedDataUtil.buildNewLinkedDataId(type);
    ObjectNode submitted = source.deepCopy().put(LinkedData.ID, id);

    Reply written = reply(verbatim(type, id, false).put(Entity.json(submitted.toString())));
    if (written.status() / 100 == 2) {
      createdResources.put(id, type);
    }

    Assertions.assertEquals(404, written.status(), written.body().toString());
    Assertions.assertEquals(CedarErrorKey.ARTIFACT_NOT_FOUND.getValue(), written.errorKey(), written.body().toString());
    Assertions.assertNull(stored(type, id), "a verbatim write created an artifact");
  }

  private static Stream<Arguments> childIdentifierPlacements() {
    return Stream.of(
        Arguments.of(named("a field of a template", CedarResourceType.TEMPLATE), "/properties/note", "note"),
        Arguments.of(named("an element of a template", CedarResourceType.TEMPLATE), "/properties/address",
            "address"),
        Arguments.of(named("a field of an element of a template", CedarResourceType.TEMPLATE),
            "/properties/address/properties/street", "address/street"),
        Arguments.of(named("a field of an element", CedarResourceType.ELEMENT), "/properties/street", "street"));
  }

  /**
   * An ordinary write mints an identifier over a child's that is not an absolute IRI, at every depth. A
   * verbatim write alters nothing, so it refuses instead, at every depth: a temporary identifier stored
   * anywhere resolves to nothing and no later write replaces it.
   */
  @ParameterizedTest
  @MethodSource("childIdentifierPlacements")
  public void aVerbatimWriteRefusesAChildIdentifierThatIsNotAnAbsoluteIri(CedarResourceType type, String child,
                                                                          String reported) throws Exception {
    String id = create(type).get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);
    ObjectNode submitted = before.deepCopy();
    ((ObjectNode) submitted.at(child)).put(LinkedData.ID, TEMPORARY_ID);

    Reply written = verbatimPut(type, id, submitted);

    assertVerbatimRefused(written);
    Assertions.assertEquals(reported, written.body().path("parameters").path("children").asText(),
        written.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused verbatim write moved what was stored");
  }

  @Test
  public void aVerbatimInstanceWriteRefusesAnElementOccurrenceIdentifierThatIsNotAnAbsoluteIri()
      throws Exception {
    String id = create(CedarResourceType.INSTANCE).get(LinkedData.ID).asText();
    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    ObjectNode submitted = before.deepCopy();
    ((ObjectNode) submitted.get("address")).put(LinkedData.ID, TEMPORARY_ID);

    Reply written = verbatimPut(CedarResourceType.INSTANCE, id, submitted);

    assertVerbatimRefused(written);
    Assertions.assertEquals("/address", written.body().path("parameters").path("occurrences").asText(),
        written.body().toString());
    Assertions.assertEquals(before, stored(CedarResourceType.INSTANCE, id));
  }

  /**
   * A verbatim write skips provenance stamping, child minting and, for a template, the
   * instance-reference fence, so the verbatim permission is all that keeps an ordinary updater from
   * forging a creator or replacing a referenced template's children. The resource server checks the
   * permission first; this pins the artifact server's own check, for every kind.
   */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void anOrdinaryUserMayNotWriteVerbatim(CedarResourceType type) throws Exception {
    String id = create(type).get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);
    ObjectNode submitted = before.deepCopy();
    submitted.put("pav:createdBy", "https://metadatacenter.org/users/forged");

    Reply written = reply(testClient.target(url(type, id)).queryParam("verbatim", true)
        .property(ClientProperties.READ_TIMEOUT, 15000)
        .request("application/json").header("Authorization", authHeader)
        .header("If-Match", currentEtag(url(type, id), authHeader)).put(Entity.json(submitted.toString())));

    Assertions.assertEquals(403, written.status(), written.body().toString());
    Assertions.assertTrue(written.body().toString()
            .contains(CedarPermission.WRITE_ARTIFACT_VERBATIM.getPermissionName()), written.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused verbatim write moved what was stored");
  }

  /** A field has no children, so nothing in it can hold a child identifier to refuse. */
  @Test
  public void aVerbatimFieldWriteStoresTheFieldAsSent() throws Exception {
    String id = create(CedarResourceType.FIELD).get(LinkedData.ID).asText();
    ObjectNode submitted = stored(CedarResourceType.FIELD, id).deepCopy();
    submitted.put("schema:description", "Stated by a repair");

    Reply written = verbatimPut(CedarResourceType.FIELD, id, submitted);

    Assertions.assertEquals(200, written.status(), written.body().toString());
    Assertions.assertEquals(submitted, stored(CedarResourceType.FIELD, id));
  }

  // Instances without a template

  private Stream<Arguments> missingTemplates() {
    return Stream.of(
        Arguments.of(named("naming a template that does not exist", (UnaryOperator<ObjectNode>) instance ->
            instance.put(SCHEMA_IS_BASED_ON, linkedDataUtil.buildNewLinkedDataId(CedarResourceType.TEMPLATE)))),
        Arguments.of(named("naming no template", (UnaryOperator<ObjectNode>) instance -> {
          instance.remove(SCHEMA_IS_BASED_ON);
          return instance;
        })));
  }

  private static void assertRefusedForItsTemplate(Reply reply, JsonNode instance) {
    Assertions.assertEquals(400, reply.status(), reply.body().toString());
    Assertions.assertEquals(CedarErrorKey.INVALID_INPUT.getValue(), reply.errorKey(), reply.body().toString());
    Assertions.assertTrue(reply.body().toString().contains(SCHEMA_IS_BASED_ON), reply.body().toString());
    if (instance.has(SCHEMA_IS_BASED_ON)) {
      Assertions.assertEquals(instance.get(SCHEMA_IS_BASED_ON).asText(),
          reply.body().path("parameters").path(SCHEMA_IS_BASED_ON).asText(), reply.body().toString());
    }
  }

  /** An instance is validated against its template, so one without a template is never created. */
  @ParameterizedTest
  @MethodSource("missingTemplates")
  public void anInstanceWithoutATemplateIsNotCreated(UnaryOperator<ObjectNode> template) throws Exception {
    ObjectNode submitted = template.apply(create(CedarResourceType.INSTANCE).deepCopy());
    submitted.putNull(LinkedData.ID);
    int instancesBefore = countResources(CedarResourceType.INSTANCE);

    Reply written = reply(testClient.target(route(CedarResourceType.INSTANCE))
        .property(ClientProperties.READ_TIMEOUT, 15000).request("application/json")
        .header("Authorization", authHeader).post(Entity.json(submitted.toString())));
    if (written.status() == 201) {
      createdResources.put(written.body().path(LinkedData.ID).asText(), CedarResourceType.INSTANCE);
    }

    assertRefusedForItsTemplate(written, submitted);
    Assertions.assertEquals(instancesBefore, countResources(CedarResourceType.INSTANCE),
        "a refused create stored an instance");
  }

  /** An instance is validated against its template, so an update that leaves it without one is refused. */
  @ParameterizedTest
  @MethodSource("missingTemplates")
  public void anInstanceUpdateWithoutATemplateIsRefused(UnaryOperator<ObjectNode> template) throws Exception {
    String id = create(CedarResourceType.INSTANCE).get(LinkedData.ID).asText();
    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    ObjectNode submitted = template.apply(before.deepCopy());

    Reply written = reply(testClient.target(url(CedarResourceType.INSTANCE, id))
        .property(ClientProperties.READ_TIMEOUT, 15000).request("application/json")
        .header("Authorization", authHeader)
        .header("If-Match", currentEtag(url(CedarResourceType.INSTANCE, id), authHeader))
        .put(Entity.json(submitted.toString())));

    assertRefusedForItsTemplate(written, submitted);
    Assertions.assertEquals(before, stored(CedarResourceType.INSTANCE, id), "a refused update moved what was stored");
  }

  /** An update of an instance that names nothing is refused with the update's key, not the create's. */
  @Test
  public void anInstanceUpdateWithoutANameIsRefusedAsAnUpdate() throws Exception {
    String id = create(CedarResourceType.INSTANCE).get(LinkedData.ID).asText();
    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    ObjectNode submitted = ((ObjectNode) before.deepCopy()).put("schema:name", "");

    Reply written = reply(testClient.target(url(CedarResourceType.INSTANCE, id))
        .property(ClientProperties.READ_TIMEOUT, 15000).request("application/json")
        .header("Authorization", authHeader)
        .header("If-Match", currentEtag(url(CedarResourceType.INSTANCE, id), authHeader))
        .put(Entity.json(submitted.toString())));

    Assertions.assertEquals(400, written.status(), written.body().toString());
    Assertions.assertEquals(CedarErrorKey.TEMPLATE_INSTANCE_NOT_UPDATED.getValue(), written.errorKey(),
        written.body().toString());
    Assertions.assertEquals(before, stored(CedarResourceType.INSTANCE, id), "a refused update moved what was stored");
  }

  // Normalization

  /**
   * An update takes its creation provenance from what is stored, whatever the request claims. When the
   * stored value is one the model refuses, the request is valid and the document the write would store
   * is not, so the write is refused and storage keeps what it held. Every kind of artifact answers so.
   */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void anUpdateWhoseNormalizedDocumentIsInvalidIsRefused(CedarResourceType type) throws Exception {
    ObjectNode created = create(type);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode legacy = stored(type, id).deepCopy();
    legacy.put("pav:createdOn", 1729);
    storeUnchecked(type, id, legacy);
    JsonNode before = stored(type, id);
    ObjectNode submitted = created.deepCopy();
    submitted.put("schema:name", "Renamed over a legacy creation date");

    Reply written = reply(testClient.target(url(type, id)).property(ClientProperties.READ_TIMEOUT, 15000)
        .request("application/json").header("Authorization", authHeader)
        .header("If-Match", currentEtag(url(type, id), authHeader)).put(Entity.json(submitted.toString())));

    Assertions.assertEquals(400, written.status(), written.body().toString());
    Assertions.assertEquals(CedarErrorKey.INVALID_DATA.getValue(), written.errorKey(), written.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused write moved what was stored");
  }

  // The inclusion route

  @Test
  public void anInclusionUpdateNeverCreatesATemplate() throws Exception {
    ObjectNode source = createTemplate();
    String id = linkedDataUtil.buildNewLinkedDataId(CedarResourceType.TEMPLATE);
    ObjectNode submitted = source.deepCopy().put(LinkedData.ID, id);

    Reply written = reply(testClient.target(url(CedarResourceType.TEMPLATE, id) + "/inclusion")
        .property(ClientProperties.READ_TIMEOUT, 15000)
        .request("application/json").header("Authorization", authHeader).put(Entity.json(submitted.toString())));

    Assertions.assertEquals(412, written.status(), written.body().toString());
    Assertions.assertEquals(CedarErrorKey.ARTIFACT_HAS_MOVED_ON.getValue(), written.errorKey(),
        written.body().toString());
    Assertions.assertNull(stored(CedarResourceType.TEMPLATE, id), "an inclusion update created a template");
  }

  // Ordinary updates and deletions, which the instance resource checks with its own copy of each refusal

  private static CedarErrorKey notUpdatedKey(CedarResourceType type) {
    return switch (type) {
      case TEMPLATE -> CedarErrorKey.TEMPLATE_NOT_UPDATED;
      case ELEMENT -> CedarErrorKey.TEMPLATE_ELEMENT_NOT_UPDATED;
      case FIELD -> CedarErrorKey.TEMPLATE_FIELD_NOT_UPDATED;
      case INSTANCE -> CedarErrorKey.TEMPLATE_INSTANCE_NOT_UPDATED;
      default -> throw new IllegalArgumentException(type.toString());
    };
  }

  private static CedarPermission readPermission(CedarResourceType type) {
    return switch (type) {
      case TEMPLATE -> CedarPermission.TEMPLATE_READ;
      case ELEMENT -> CedarPermission.TEMPLATE_ELEMENT_READ;
      case FIELD -> CedarPermission.TEMPLATE_FIELD_READ;
      case INSTANCE -> CedarPermission.TEMPLATE_INSTANCE_READ;
      default -> throw new IllegalArgumentException(type.toString());
    };
  }

  private Invocation.Builder ordinary(String url, String authorization, String ifMatch) {
    Invocation.Builder request = testClient.target(url).property(ClientProperties.READ_TIMEOUT, 15000)
        .request("application/json").header("Authorization", authorization);
    return ifMatch == null ? request : request.header("If-Match", ifMatch);
  }

  private Reply ordinaryPut(CedarResourceType type, String id, String body) throws IOException {
    return reply(ordinary(url(type, id), authHeader, currentEtag(url(type, id), authHeader))
        .put(Entity.json(body)));
  }

  /**
   * Runs a request as the second test user holding only the permissions named, and gives the user back the
   * permissions it had. The user service hands out copies, so the change is made through it.
   */
  private Reply asUserWith(List<CedarPermission> permissions, java.util.function.Function<String, Response> request)
      throws IOException {
    InMemoryUserService users = TestAuthUtil.getInMemoryUserService(TestUtil.getCedarConfig());
    CedarUserId userId = CedarUserId.build(TestAuthUtil.getTestUser2(TestUtil.getCedarConfig()).getId());
    CedarUser user = users.findUser(userId);
    List<String> original = List.copyOf(user.getPermissions());
    users.replaceRolesAndPermissions(userId, user.getRoles(),
        permissions.stream().map(CedarPermission::getPermissionName).toList());
    try {
      return reply(request.apply(TestAuthUtil.getTestUser2AuthHeader(TestUtil.getCedarConfig())));
    } finally {
      users.replaceRolesAndPermissions(userId, user.getRoles(), original);
    }
  }

  /** Every kind refuses an update whose body names another artifact than its path does. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void anUpdateWhoseBodyNamesAnotherArtifactIsRefused(CedarResourceType type) throws Exception {
    String id = create(type).get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);
    String other = linkedDataUtil.buildNewLinkedDataId(type);
    ObjectNode submitted = ((ObjectNode) before.deepCopy()).put(LinkedData.ID, other);

    Reply written = ordinaryPut(type, id, submitted.toString());

    Assertions.assertEquals(400, written.status(), written.body().toString());
    Assertions.assertEquals(notUpdatedKey(type).getValue(), written.errorKey(), written.body().toString());
    Assertions.assertEquals(other, written.body().path("parameters").path("idInBody").asText(),
        written.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused update moved what was stored");
    Assertions.assertNull(stored(type, other), "a refused update stored the artifact its body names");
  }

  /** Every kind refuses an update with an empty body. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void anUpdateWithAnEmptyBodyIsRefused(CedarResourceType type) throws Exception {
    String id = create(type).get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);

    Reply written = ordinaryPut(type, id, "");

    Assertions.assertEquals(400, written.status(), written.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused update moved what was stored");
  }

  /** The compact form is a way to read an artifact, so every kind refuses a write that asks for it. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void anUpdateAskingForTheCompactFormIsRefused(CedarResourceType type) throws Exception {
    ObjectNode created = create(type);
    String id = created.get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);
    ObjectNode submitted = ((ObjectNode) before.deepCopy()).put("schema:name", "Renamed through the compact form");

    Reply written = reply(testClient.target(url(type, id)).queryParam("compact", true)
        .property(ClientProperties.READ_TIMEOUT, 15000).request("application/json")
        .header("Authorization", authHeader).header("If-Match", currentEtag(url(type, id), authHeader))
        .put(Entity.json(submitted.toString())));

    Assertions.assertEquals(400, written.status(), written.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused update moved what was stored");
  }

  /** Every kind refuses an update by a user who may create the kind but not update it. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void anUpdateWithoutTheUpdatePermissionIsRefused(CedarResourceType type) throws Exception {
    String id = create(type).get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);
    ObjectNode submitted = ((ObjectNode) before.deepCopy()).put("schema:name", "Renamed without permission");
    String etag = currentEtag(url(type, id), authHeader);

    Reply written = asUserWith(List.of(CedarPermission.LOGGED_IN, CedarPermission.getCreateForArtifactType(type),
            readPermission(type)),
        authorization -> ordinary(url(type, id), authorization, etag).put(Entity.json(submitted.toString())));

    Assertions.assertEquals(403, written.status(), written.body().toString());
    Assertions.assertEquals(CedarErrorKey.PERMISSION_MISSING.getValue(), written.errorKey(), written.body().toString());
    Assertions.assertTrue(written.body().toString()
        .contains(CedarPermission.getUpdateForArtifactType(type).getPermissionName()), written.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused update moved what was stored");
  }

  /** Every kind refuses a deletion by a user who may do everything with the kind except delete it. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void aDeletionWithoutTheDeletePermissionIsRefused(CedarResourceType type) throws Exception {
    String id = create(type).get(LinkedData.ID).asText();
    JsonNode before = stored(type, id);
    String etag = currentEtag(url(type, id), authHeader);

    Reply deleted = asUserWith(List.of(CedarPermission.LOGGED_IN, CedarPermission.getCreateForArtifactType(type),
            readPermission(type), CedarPermission.getUpdateForArtifactType(type)),
        authorization -> ordinary(url(type, id), authorization, etag).delete());

    Assertions.assertEquals(403, deleted.status(), deleted.body().toString());
    Assertions.assertEquals(CedarErrorKey.PERMISSION_MISSING.getValue(), deleted.errorKey(), deleted.body().toString());
    Assertions.assertEquals(before, stored(type, id), "a refused deletion removed what was stored");
  }

  /** Every kind refuses an update or a deletion at an identifier that is not a URL, before reading the store. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void aWriteToAnIdentifierThatIsNotAUrlIsRefused(CedarResourceType type) throws Exception {
    ObjectNode created = create(type);
    String notAUrl = "https://not a url/" + java.util.UUID.randomUUID();
    ObjectNode submitted = created.deepCopy().put(LinkedData.ID, notAUrl);

    Reply written = reply(ordinary(url(type, notAUrl), authHeader, null).put(Entity.json(submitted.toString())));
    Reply deleted = reply(ordinary(url(type, notAUrl), authHeader, "*").delete());

    for (Reply refused : List.of(written, deleted)) {
      Assertions.assertEquals(400, refused.status(), refused.body().toString());
      Assertions.assertTrue(refused.body().path("message").asText().startsWith("The id is invalid"),
          refused.body().toString());
    }
    Assertions.assertNull(stored(type, notAUrl), "a refused write stored an artifact");
  }

  /** A deletion conditioned on any current revision removes the artifact, for every kind. */
  @ParameterizedTest
  @EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD", "INSTANCE"})
  public void aDeletionOfAnyCurrentRevisionRemovesTheArtifact(CedarResourceType type) throws Exception {
    String id = create(type).get(LinkedData.ID).asText();

    Reply deleted = reply(ordinary(url(type, id), authHeader, "*").delete());

    Assertions.assertEquals(204, deleted.status(), deleted.body().toString());
    Assertions.assertNull(stored(type, id), "the deletion answered 204 and left the artifact stored");
  }

  // Verbatim instance writes and the element occurrences a list or another element holds

  private static final String TEMPLATE_WITH_A_LIST_AND_A_NESTED_ELEMENT = """
      type: template
      name: Occurrence Template
      children:
        - key: visit
          type: element
          name: Visit
          configuration:
            multiple: true
            minItems: 0
          children:
            - key: note
              type: text-field
              name: Note
        - key: address
          type: element
          name: Address
          children:
            - key: geo
              type: element
              name: Geo
              children:
                - key: latitude
                  type: text-field
                  name: Latitude
      """;

  private static Stream<Arguments> nestedOccurrences() {
    return Stream.of(
        Arguments.of(named("the second occurrence in a list", "/visit/1"), "/visit/1"),
        Arguments.of(named("an element of an element", "/address/geo"), "/address/geo"));
  }

  /**
   * A verbatim instance write refuses an element occurrence identifier that is not an absolute IRI wherever
   * the occurrence is: in a list of occurrences, or inside another element. The answer names the path.
   */
  @ParameterizedTest
  @MethodSource("nestedOccurrences")
  public void aVerbatimInstanceWriteRefusesAnOccurrenceIdentifierAtAnyDepth(String occurrence, String reported)
      throws Exception {
    String templateId = createFromYaml(CedarResourceType.TEMPLATE, TEMPLATE_WITH_A_LIST_AND_A_NESTED_ELEMENT)
        .get(LinkedData.ID).asText();
    String id = createFromYaml(CedarResourceType.INSTANCE, "type: instance\nname: Occurrence Instance\nisBasedOn: "
        + templateId + "\n").get(LinkedData.ID).asText();
    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    ObjectNode submitted = before.deepCopy();
    // Two occurrences of the listed element, the first with an identifier the repository minted.
    for (int index = 0; index < 2; index++) {
      ObjectNode visit = ((ObjectNode) submitted.get("address").deepCopy());
      visit.remove("geo");
      String minted = visit.get(LinkedData.ID).asText();
      visit.put(LinkedData.ID, minted.substring(0, minted.lastIndexOf('/') + 1) + java.util.UUID.randomUUID());
      visit.putObject("note").put("@value", "Visit " + index);
      submitted.withArray("visit").add(visit);
    }
    ((ObjectNode) submitted.at(occurrence)).put(LinkedData.ID, TEMPORARY_ID);

    Reply written = verbatimPut(CedarResourceType.INSTANCE, id, submitted);

    assertVerbatimRefused(written);
    Assertions.assertEquals(reported, written.body().path("parameters").path("occurrences").asText(),
        written.body().toString());
    Assertions.assertEquals(before, stored(CedarResourceType.INSTANCE, id));
  }
}
