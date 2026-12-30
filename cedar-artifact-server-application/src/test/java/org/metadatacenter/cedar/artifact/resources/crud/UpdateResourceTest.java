package org.metadatacenter.cedar.artifact.resources.crud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.glassfish.jersey.client.ClientProperties;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.metadatacenter.cedar.artifact.resources.JsonSchemaTitleAndDescription;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.constant.LinkedData;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.http.CedarResponseStatus;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.server.dao.ArtifactRevisionConflictException;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.mongo.MongoUtils;
import org.metadatacenter.util.test.InMemoryUserService;
import org.metadatacenter.util.test.TestAuthUtil;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.List;
import java.util.UUID;

import static org.metadatacenter.cedar.artifact.resources.utils.TestConstants.LAST_UPDATED_ON_FIELD;
import static org.metadatacenter.model.ModelNodeNames.MODEL_VERSION;
import static org.metadatacenter.model.ModelNodeNames.SCHEMA_IS_BASED_ON;

public class UpdateResourceTest extends AbstractResourceCrudTest {

  private static final String ELEMENT_NAME = "An Element";
  private static final String FIELD_NAME = "A Field";
  private static final String ATTRIBUTE_VALUE_FIELD_NAME = "Additional Information";
  private static final String SAFE_ATTRIBUTE_NAME = "safe";
  private static final String DUPLICATE_ATTRIBUTE_NAME = "duplicate";
  private static final String ORPHAN_ATTRIBUTE_NAME = "orphan";
  private static final String PROPERTY_IRI_PREFIX = "https://schema.metadatacenter.org/properties/";
  private static final String OCCURRENCE_IRI_PREFIX =
      "https://repo.metadatacenter.orgx/template-element-instances/";

  /**
   * 'UPDATE' TESTS
   */

  @ParameterizedTest
  @MethodSource("getCommonParams1")
  public void updateResourceTest(JsonNode sampleResource, CedarResourceType resourceType) {
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, resourceType);
    sampleResource = setSchemaIsBasedOn(sampleTemplate, sampleResource, resourceType);
    // Create a artifact
    try {
      JsonNode createdResource = createResource(sampleResource, resourceType);
      createdResources.put(createdResource.get(LinkedData.ID).asText(), resourceType);
      String createdResourceId = createdResource.get(LinkedData.ID).asText();
      // Update the artifact
      // The name is the one field every artifact kind lets a client change: an instance is
      // constrained by its template schema, and a schema artifact's JSON Schema title and
      // description are derived from the name by the server rather than taken from the client.
      String fieldName = "schema:name";
      String fieldNewValue = "This is a new name";
      JsonNode updatedResource = ((ObjectNode) createdResource).put(fieldName, fieldNewValue);
      // Service invocation - Update
      Response responseUpdate = testClient.target(url + "/" + URLEncoder.encode(createdResourceId, "UTF-8")).
          request().header("Authorization", authHeader)
          .header("If-Match", currentEtag(url + "/" + URLEncoder.encode(createdResourceId, "UTF-8"), authHeader))
          .put(Entity.json(updatedResource));
      // Check HTTP response
      Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), responseUpdate.getStatus());
      // Retrieve updated element
      Response responseFind = testClient.target(url + "/" + URLEncoder.encode(createdResourceId, "UTF-8")).
          request().header("Authorization", authHeader).get();
      JsonNode actual = responseFind.readEntity(JsonNode.class);
      // Check that the modifications have been done correctly
      Assertions.assertNotNull(actual.get(fieldName));
      Assertions.assertEquals(fieldNewValue, actual.get(fieldName).asText());
      // Check that all the other fields contain the expected values, the derived pair having
      // followed the name
      if (resourceType != CedarResourceType.INSTANCE) {
        String previous = createdResource.path("description").asText(null);
        ((ObjectNode) createdResource).put("title", JsonSchemaTitleAndDescription.title(fieldNewValue, resourceType));
        ((ObjectNode) createdResource).put("description",
            JsonSchemaTitleAndDescription.description(fieldNewValue, resourceType, previous));
      }
      ((ObjectNode) createdResource).remove(fieldName);
      ((ObjectNode) actual).remove(fieldName);
      // Remove the lastUpdatedOn field
      ((ObjectNode) createdResource).remove(LAST_UPDATED_ON_FIELD);
      ((ObjectNode) actual).remove(LAST_UPDATED_ON_FIELD);
      Assertions.assertEquals(createdResource, actual);
    } catch (IOException e) {
      e.printStackTrace();
    }
  }

  @ParameterizedTest
  @MethodSource("getCommonParams1")
  public void updateRequiresIfMatch(JsonNode sampleResource, CedarResourceType resourceType) throws Exception {
    JsonNode prepared = setSchemaIsBasedOn(sampleTemplate.deepCopy(), sampleResource.deepCopy(), resourceType);
    JsonNode created = createResource(prepared, resourceType);
    String id = created.get(LinkedData.ID).asText();
    createdResources.put(id, resourceType);
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, resourceType) + "/" + URLEncoder.encode(id, "UTF-8");

    Response response = testClient.target(url).request().header(HttpHeaders.AUTHORIZATION, authHeader)
        .put(Entity.json(created));

    Assertions.assertEquals(CedarResponseStatus.PRECONDITION_REQUIRED.getStatusCode(), response.getStatus());
  }

  @ParameterizedTest
  @MethodSource("getCommonParams1")
  public void staleConcurrentUpdateIsRejected(JsonNode sampleResource, CedarResourceType resourceType) throws Exception {
    JsonNode prepared = setSchemaIsBasedOn(sampleTemplate.deepCopy(), sampleResource.deepCopy(), resourceType);
    ObjectNode created = (ObjectNode) createResource(prepared, resourceType);
    String id = created.get(LinkedData.ID).asText();
    createdResources.put(id, resourceType);
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, resourceType) + "/" + URLEncoder.encode(id, "UTF-8");
    String originalEtag = currentEtag(url, authHeader);
    String editableName = "schema:name";

    ObjectNode firstEditor = created.deepCopy().put(editableName, "first editor");
    ObjectNode secondEditor = created.deepCopy().put(editableName, "second editor");
    Response firstResponse = testClient.target(url).request().header(HttpHeaders.AUTHORIZATION, authHeader)
        .header(HttpHeaders.IF_MATCH, originalEtag).put(Entity.json(firstEditor));
    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), firstResponse.getStatus());
    Assertions.assertNotEquals(originalEtag, firstResponse.getHeaderString(HttpHeaders.ETAG));

    Response staleResponse = testClient.target(url).request().header(HttpHeaders.AUTHORIZATION, authHeader)
        .header(HttpHeaders.IF_MATCH, originalEtag).put(Entity.json(secondEditor));
    Assertions.assertEquals(CedarResponseStatus.PRECONDITION_FAILED.getStatusCode(), staleResponse.getStatus());

    JsonNode stored = testClient.target(url).request().header(HttpHeaders.AUTHORIZATION, authHeader)
        .get().readEntity(JsonNode.class);
    Assertions.assertEquals("first editor", stored.get(editableName).asText());
  }

  @ParameterizedTest
  @MethodSource("getCommonParams1")
  public void conditionalPutCannotRecreateADeletedArtifact(JsonNode sampleResource,
                                                            CedarResourceType resourceType) throws Exception {
    JsonNode prepared = setSchemaIsBasedOn(sampleTemplate.deepCopy(), sampleResource.deepCopy(), resourceType);
    JsonNode created = createResource(prepared, resourceType);
    String id = created.get(LinkedData.ID).asText();
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, resourceType) + "/" + URLEncoder.encode(id, "UTF-8");
    String etag = currentEtag(url, authHeader);

    Response deleted = testClient.target(url).request().header(HttpHeaders.AUTHORIZATION, authHeader)
        .header(HttpHeaders.IF_MATCH, etag).delete();
    Assertions.assertEquals(CedarResponseStatus.NO_CONTENT.getStatusCode(), deleted.getStatus());

    for (String ifMatch : List.of(etag, "*")) {
      Response recreate = testClient.target(url).request().header(HttpHeaders.AUTHORIZATION, authHeader)
          .header(HttpHeaders.IF_MATCH, ifMatch).put(Entity.json(created));
      Assertions.assertEquals(CedarResponseStatus.PRECONDITION_FAILED.getStatusCode(), recreate.getStatus());
      Response stillGone = testClient.target(url).request().header(HttpHeaders.AUTHORIZATION, authHeader).get();
      Assertions.assertEquals(CedarResponseStatus.NOT_FOUND.getStatusCode(), stillGone.getStatus());
    }
  }

  @Test
  public void mongoCompareAndSwapRejectsAStaleRevision() throws Exception {
    ObjectNode created = (ObjectNode) createResource(sampleTemplate.deepCopy(), CedarResourceType.TEMPLATE);
    String id = created.get(LinkedData.ID).asText();
    createdResources.put(id, CedarResourceType.TEMPLATE);
    long originalRevision = TestUtil.templateService.getTemplateRevision(id);

    ObjectNode firstEditor = created.deepCopy().put("schema:name", "first editor");
    ObjectNode secondEditor = created.deepCopy().put("schema:name", "second editor");
    TestUtil.templateService.updateTemplate(id, firstEditor, originalRevision);

    Assertions.assertThrows(ArtifactRevisionConflictException.class,
        () -> TestUtil.templateService.updateTemplate(id, secondEditor, originalRevision));
    Assertions.assertEquals("first editor", TestUtil.templateService.findTemplate(id).get("schema:name").asText());
  }

  @ParameterizedTest
  @MethodSource("getCommonParams1")
  public void updateOnlyPermissionCannotCreateByPut(JsonNode sampleResource, CedarResourceType resourceType)
      throws Exception {
    JsonNode prepared = setSchemaIsBasedOn(sampleTemplate.deepCopy(), sampleResource.deepCopy(), resourceType);
    String id = "https://repo.metadatacenter.org/artifacts/" + UUID.randomUUID();
    ((ObjectNode) prepared).put(LinkedData.ID, id);
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, resourceType) + "/" + URLEncoder.encode(id, "UTF-8");
    // The change is written through the user service authentication reads, which hands out copies:
    // editing the fixture user object alone changes nothing a request sees.
    InMemoryUserService users = TestAuthUtil.getInMemoryUserService(TestUtil.getCedarConfig());
    CedarUserId updateOnlyUserId =
        CedarUserId.build(TestAuthUtil.getTestUser2(TestUtil.getCedarConfig()).getId());
    CedarUser updateOnlyUser = users.findUser(updateOnlyUserId);
    List<String> originalPermissions = List.copyOf(updateOnlyUser.getPermissions());
    CedarPermission updatePermission = CedarPermission.getUpdateForArtifactType(resourceType);
    users.replaceRolesAndPermissions(updateOnlyUserId, updateOnlyUser.getRoles(),
        List.of(CedarPermission.LOGGED_IN.getPermissionName(), updatePermission.getPermissionName()));
    try {
      Response response = testClient.target(url).request()
          .header(HttpHeaders.AUTHORIZATION, TestAuthUtil.getTestUser2AuthHeader(TestUtil.getCedarConfig()))
          .put(Entity.json(prepared));
      assertRefused(response, CedarResponseStatus.FORBIDDEN, CedarErrorKey.PERMISSION_MISSING,
        CedarPermission.getCreateForArtifactType(resourceType).getPermissionName(), resourceType, id, null);
    } finally {
      users.replaceRolesAndPermissions(updateOnlyUserId, updateOnlyUser.getRoles(), originalPermissions);
    }
  }

  @Test
  public void ordinaryPutRejectsAnInheritedUnusableTemplatePropertyIri() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    propertyMapping(brokenStored, FIELD_NAME).putArray("enum").add("");
    // The Mongo DAO escapes '$' keys in-place; isolate that storage-only mutation from the HTTP body.
    TestUtil.templateService.updateTemplate(id, brokenStored.deepCopy(), TestUtil.templateService.getTemplateRevision(id));

    ObjectNode submitted = brokenStored.deepCopy();
    submitted.put("schema:name", "Edited old template");
    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Property IRI for child '" + FIELD_NAME + "' must be an absolute IRI", CedarResourceType.TEMPLATE, id, before);
  }

  @Test
  public void ordinaryPutAcceptsAClientThatDropsAnInheritedUnusableTemplatePropertyIri() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    propertyMapping(brokenStored, FIELD_NAME).putArray("enum").add("");
    TestUtil.templateService.updateTemplate(id, brokenStored.deepCopy(), TestUtil.templateService.getTemplateRevision(id));

    // The hardened Designer does not own repository property IRIs. If it
    // canonicalizes an old unusable mapping by omitting it, the update must
    // still reach the server's normal minting path rather than strand the
    // production artifact because the submitted defect is no longer byte-for-
    // byte identical to the stored one.
    ObjectNode submitted = brokenStored.deepCopy();
    ((ObjectNode) submitted.get("properties").get(LinkedData.CONTEXT).get("properties")).remove(FIELD_NAME);
    submitted.put("schema:name", "Edited old template through a hardened client");

    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), response.getStatus());
    JsonNode repaired = response.readEntity(JsonNode.class);
    Assertions.assertTrue(propertyMapping((ObjectNode) repaired, FIELD_NAME).get("enum").get(0).asText()
        .startsWith(PROPERTY_IRI_PREFIX));
  }

  @Test
  public void ordinaryPutRejectsANewUnusableTemplatePropertyIri() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode submitted = created.deepCopy();
    submitted.put("schema:name", "Edited template");
    propertyMapping(submitted, FIELD_NAME).putArray("enum").add("");

    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Property IRI for child '" + FIELD_NAME + "' must be an absolute IRI", CedarResourceType.TEMPLATE, id, before);
  }

  @Test
  public void ordinaryPutRejectsAnInheritedMissingChildSchema() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    ((ObjectNode) brokenStored.path("properties").path(FIELD_NAME)).remove("$schema");
    TestUtil.templateService.updateTemplate(id, brokenStored.deepCopy(), TestUtil.templateService.getTemplateRevision(id));

    ObjectNode submitted = brokenStored.deepCopy();
    submitted.put("schema:name", "Edited legacy template");
    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "missing required properties (['$schema'])", CedarResourceType.TEMPLATE, id, before);

    // A client can still repair the stored declaration explicitly in the same ordinary PUT.
    ((ObjectNode) submitted.path("properties").path(FIELD_NAME))
        .put("$schema", "http://json-schema.org/draft-04/schema#");
    Response corrected = put(submitted, id, CedarResourceType.TEMPLATE);
    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), corrected.getStatus());
    corrected.close();
  }

  @Test
  public void ordinaryPutRejectsANewMissingChildSchema() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode submitted = created.deepCopy();
    submitted.put("schema:name", "Removed a required child declaration");
    ((ObjectNode) submitted.path("properties").path(FIELD_NAME)).remove("$schema");

    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "missing required properties (['$schema'])", CedarResourceType.TEMPLATE, id, before);
  }

  @Test
  public void verbatimPutDoesNotRepairAnInheritedMissingChildSchema() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    ((ObjectNode) brokenStored.path("properties").path(FIELD_NAME)).remove("$schema");
    TestUtil.templateService.updateTemplate(id, brokenStored.deepCopy(), TestUtil.templateService.getTemplateRevision(id));

    ObjectNode submitted = brokenStored.deepCopy();
    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response response = verbatimPut(submitted, id, CedarResourceType.TEMPLATE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "missing required properties (['$schema'])", CedarResourceType.TEMPLATE, id, before);
  }

  @Test
  public void ordinaryPutRejectsInheritedEmptyDerivedFromRecursively() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    brokenStored.put("pav:derivedFrom", "");
    ((ObjectNode) brokenStored.path("properties").path(FIELD_NAME)).put("pav:derivedFrom", "");
    TestUtil.templateService.updateTemplate(id, brokenStored.deepCopy(), TestUtil.templateService.getTemplateRevision(id));

    ObjectNode submitted = brokenStored.deepCopy();
    submitted.put("schema:name", "Edited old template provenance");
    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "pav:derivedFrom must be an absolute IRI", CedarResourceType.TEMPLATE, id, before);
  }

  @Test
  public void ordinaryPutAcceptsAClientThatDropsInheritedEmptyDerivedFrom() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    brokenStored.put("pav:derivedFrom", "");
    ((ObjectNode) brokenStored.path("properties").path(FIELD_NAME)).put("pav:derivedFrom", "");
    TestUtil.templateService.updateTemplate(id, brokenStored.deepCopy(), TestUtil.templateService.getTemplateRevision(id));

    // The compatibility reader maps the legacy spelling to absence, and its
    // writer omits the optional key before the ordinary update reaches here.
    ObjectNode submitted = brokenStored.deepCopy();
    submitted.remove("pav:derivedFrom");
    ((ObjectNode) submitted.path("properties").path(FIELD_NAME)).remove("pav:derivedFrom");
    submitted.put("schema:name", "Edited through compatibility reader");
    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), response.getStatus());
    JsonNode repaired = response.readEntity(JsonNode.class);
    Assertions.assertFalse(repaired.has("pav:derivedFrom"));
    Assertions.assertFalse(repaired.path("properties").path(FIELD_NAME).has("pav:derivedFrom"));
  }

  @Test
  public void ordinaryPutRejectsANewEmptyDerivedFrom() throws Exception {
    ObjectNode created = createTemplateWithField();
    String id = created.get(LinkedData.ID).asText();
    ObjectNode submitted = created.deepCopy();
    submitted.put("schema:name", "Introduced invalid provenance");
    submitted.put("pav:derivedFrom", "");

    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response response = put(submitted, id, CedarResourceType.TEMPLATE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "pav:derivedFrom must be an absolute IRI", CedarResourceType.TEMPLATE, id, before);
  }

  @Test
  public void ordinaryPutRejectsAnInheritedUnusableElementOccurrenceId() throws Exception {
    ObjectNode template = createTemplateWithElement();
    ObjectNode created = createInstanceWithElement(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    ((ObjectNode) brokenStored.get(ELEMENT_NAME)).put(LinkedData.ID, "");
    TestUtil.templateInstanceService.updateTemplateInstance(id, brokenStored.deepCopy(),
        TestUtil.templateInstanceService.getTemplateInstanceRevision(id));

    ObjectNode submitted = brokenStored.deepCopy();
    submitted.put("schema:name", "Edited old instance");
    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    Response response = put(submitted, id, CedarResourceType.INSTANCE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Element occurrence @id must be an absolute IRI or null", CedarResourceType.INSTANCE, id, before);
  }

  @Test
  public void ordinaryPutAcceptsAClientThatCanonicalizesAnInheritedUnusableOccurrenceId() throws Exception {
    ObjectNode template = createTemplateWithElement();
    ObjectNode created = createInstanceWithElement(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = created.deepCopy();
    ((ObjectNode) brokenStored.get(ELEMENT_NAME)).put(LinkedData.ID, "");
    TestUtil.templateInstanceService.updateTemplateInstance(id, brokenStored.deepCopy(),
        TestUtil.templateInstanceService.getTemplateInstanceRevision(id));

    // CEE's compatibility reader opens the legacy empty string and its writer
    // emits null, the canonical request for server assignment. The differential
    // repair boundary must allow that safe client-side normalization even
    // though it no longer equals the stored spelling.
    ObjectNode submitted = brokenStored.deepCopy();
    ((ObjectNode) submitted.get(ELEMENT_NAME)).putNull(LinkedData.ID);
    submitted.put("schema:name", "Edited old instance through a hardened client");

    Response response = put(submitted, id, CedarResourceType.INSTANCE);

    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), response.getStatus());
    JsonNode repaired = response.readEntity(JsonNode.class);
    Assertions.assertTrue(repaired.get(ELEMENT_NAME).get(LinkedData.ID).asText()
        .startsWith(OCCURRENCE_IRI_PREFIX));
  }

  @Test
  public void ordinaryPutRejectsANewUnusableElementOccurrenceId() throws Exception {
    ObjectNode template = createTemplateWithElement();
    ObjectNode created = createInstanceWithElement(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode submitted = created.deepCopy();
    submitted.put("schema:name", "Edited instance");
    ((ObjectNode) submitted.get(ELEMENT_NAME)).put(LinkedData.ID, "");

    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    Response response = put(submitted, id, CedarResourceType.INSTANCE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Element occurrence @id must be an absolute IRI or null", CedarResourceType.INSTANCE, id, before);
  }

  @Test
  public void ordinaryPutRejectsInheritedInvalidAttributeValueNames() throws Exception {
    ObjectNode template = createTemplateWithAttributeValueField();
    ObjectNode created = createInstanceWithAttributeValueField(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode brokenStored = withInvalidAttributeValueNames(created.deepCopy());
    TestUtil.templateInstanceService.updateTemplateInstance(id, brokenStored.deepCopy(),
        TestUtil.templateInstanceService.getTemplateInstanceRevision(id));

    ObjectNode submitted = brokenStored.deepCopy();
    submitted.put("schema:name", "Edited old attribute-value instance");
    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    Response response = put(submitted, id, CedarResourceType.INSTANCE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Attribute-value name '@context' is reserved", CedarResourceType.INSTANCE, id, before);

    // A deliberate client correction is still accepted; names are no longer silently removed.
    submitted.putArray(ATTRIBUTE_VALUE_FIELD_NAME).add(DUPLICATE_ATTRIBUTE_NAME);
    Response corrected = put(submitted, id, CedarResourceType.INSTANCE);
    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), corrected.getStatus());
    corrected.close();
  }

  @Test
  public void ordinaryPutRejectsNewInvalidAttributeValueNames() throws Exception {
    ObjectNode template = createTemplateWithAttributeValueField();
    ObjectNode created = createInstanceWithAttributeValueField(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode submitted = withInvalidAttributeValueNames(created.deepCopy());
    submitted.put("schema:name", "Edited attribute-value instance");

    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    Response response = put(submitted, id, CedarResourceType.INSTANCE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Attribute-value name '@context' is reserved", CedarResourceType.INSTANCE, id, before);
  }

  @Test
  public void ordinaryPutRejectsEachInheritedUnsafeAttributeNameShape() throws Exception {
    ObjectNode template = createTemplateWithAttributeValueField();
    // Blank draft rows are removed by normal attribute minting; these other categories must fail.
    for (String unsafeName : java.util.List.of(LinkedData.CONTEXT, FIELD_NAME, SAFE_ATTRIBUTE_NAME)) {
      ObjectNode created = createInstanceWithAttributeValueField(template);
      String id = created.get(LinkedData.ID).asText();
      ObjectNode brokenStored = created.deepCopy();
      brokenStored.putArray(ATTRIBUTE_VALUE_FIELD_NAME).add(SAFE_ATTRIBUTE_NAME).add(unsafeName);
      TestUtil.templateInstanceService.updateTemplateInstance(id, brokenStored.deepCopy(),
          TestUtil.templateInstanceService.getTemplateInstanceRevision(id));

      JsonNode before = stored(CedarResourceType.INSTANCE, id);
      Response refused = put(brokenStored.deepCopy(), id, CedarResourceType.INSTANCE);
      // An inherited reserved, colliding, or duplicate name must not be silently removed.
      assertRefused(refused, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Attribute-value name '" + unsafeName + "'", CedarResourceType.INSTANCE, id, before);

      Response corrected = put(created.deepCopy(), id, CedarResourceType.INSTANCE);
      Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), corrected.getStatus());
      corrected.close();
    }
  }

  @Test
  public void ordinaryPutStillDropsAnInheritedBlankDraftAttributeRow() throws Exception {
    ObjectNode template = createTemplateWithAttributeValueField();
    ObjectNode created = createInstanceWithAttributeValueField(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode stored = created.deepCopy();
    stored.putArray(ATTRIBUTE_VALUE_FIELD_NAME).add(SAFE_ATTRIBUTE_NAME).add("");
    TestUtil.templateInstanceService.updateTemplateInstance(id, stored.deepCopy(),
        TestUtil.templateInstanceService.getTemplateInstanceRevision(id));

    Response response = put(stored.deepCopy(), id, CedarResourceType.INSTANCE);
    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), response.getStatus());
    JsonNode saved = response.readEntity(JsonNode.class);
    Assertions.assertEquals(created.get(ATTRIBUTE_VALUE_FIELD_NAME), saved.get(ATTRIBUTE_VALUE_FIELD_NAME));
    Assertions.assertEquals(created.get(SAFE_ATTRIBUTE_NAME), saved.get(SAFE_ATTRIBUTE_NAME));
    response.close();
  }

  @Test
  public void ordinaryPutPrunesAnOrphanPropertyMapping() throws Exception {
    ObjectNode template = createTemplateWithAttributeValueField();
    ObjectNode created = createInstanceWithAttributeValueField(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode submitted = withOrphanPropertyMapping(created.deepCopy());
    submitted.put("schema:name", "Edited instance carrying a dead term");

    Response response = put(submitted, id, CedarResourceType.INSTANCE);

    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), response.getStatus());
    JsonNode stored = response.readEntity(JsonNode.class);
    Assertions.assertFalse(stored.path(LinkedData.CONTEXT).has(ORPHAN_ATTRIBUTE_NAME),
        "an ordinary edit left a term for an attribute nothing names");
  }

  /**
   * The write a repair depends on. A verbatim write states the whole document, and a server that
   * reports success while storing something else makes the repair unprovable: the audit that follows
   * it reads back a document neither the caller nor the server ever agreed on.
   */
  @Test
  public void verbatimPutRefusesAnOrphanPropertyMappingWithoutChangingStorage() throws Exception {
    ObjectNode template = createTemplateWithAttributeValueField();
    ObjectNode created = createInstanceWithAttributeValueField(template);
    String id = created.get(LinkedData.ID).asText();
    ObjectNode submitted = withOrphanPropertyMapping(created.deepCopy());

    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    Response response = verbatimPut(submitted, id, CedarResourceType.INSTANCE);

    assertRefused(response, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Mapping names no declared child or attribute", CedarResourceType.INSTANCE, id, before);
  }

  @Test
  public void ordinaryPutMintsPropertyIriForUnansweredAttributeWhileVerbatimPutRefusesMissing() throws Exception {
    ObjectNode template = createTemplateWithAttributeValueField();
    ObjectNode created = createInstanceWithAttributeValueField(template);
    String id = created.get(LinkedData.ID).asText();

    // Ordinary PUT: unanswered (null) named attribute with omitted mapping gets a minted property IRI.
    ObjectNode normalNull = created.deepCopy();
    ((ObjectNode) normalNull.get(SAFE_ATTRIBUTE_NAME)).putNull("@value");
    ((ObjectNode) normalNull.get(LinkedData.CONTEXT)).remove(SAFE_ATTRIBUTE_NAME);
    Response normalResponse = put(normalNull, id, CedarResourceType.INSTANCE);
    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), normalResponse.getStatus());
    JsonNode normalSaved = normalResponse.readEntity(JsonNode.class);
    normalResponse.close();
    String minted = normalSaved.path(LinkedData.CONTEXT).path(SAFE_ATTRIBUTE_NAME).asText();
    Assertions.assertTrue(minted.startsWith(PROPERTY_IRI_PREFIX), "expected minted property IRI: " + minted);

    // Ordinary PUT preserves an author-supplied property IRI on an unanswered named attribute.
    String suppliedIri = "https://example.org/properties/custom-unanswered";
    ObjectNode supplied = normalSaved.deepCopy();
    ((ObjectNode) supplied.get(LinkedData.CONTEXT)).put(SAFE_ATTRIBUTE_NAME, suppliedIri);
    Response suppliedResponse = put(supplied, id, CedarResourceType.INSTANCE);
    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), suppliedResponse.getStatus());
    JsonNode suppliedSaved = suppliedResponse.readEntity(JsonNode.class);
    suppliedResponse.close();
    Assertions.assertEquals(suppliedIri, suppliedSaved.path(LinkedData.CONTEXT).path(SAFE_ATTRIBUTE_NAME).asText());

    // Verbatim PUT: missing local property IRI on an unanswered named attribute must be refused.
    ObjectNode verbatimMissing = suppliedSaved.deepCopy();
    ((ObjectNode) verbatimMissing.get(LinkedData.CONTEXT)).remove(SAFE_ATTRIBUTE_NAME);
    JsonNode before = stored(CedarResourceType.INSTANCE, id);
    Response verbatimResponse = verbatimPut(verbatimMissing, id, CedarResourceType.INSTANCE);
    assertRefused(verbatimResponse, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "A named attribute requires a property IRI", CedarResourceType.INSTANCE, id, before);
  }

  @Test
  public void ordinaryPutMintsChildPropertyIriWhileVerbatimPutRefusesMissing() throws Exception {
    ObjectNode created = createTemplateWithAttributeValueField();
    String id = created.get(LinkedData.ID).asText();

    // Ordinary PUT: removing an ordinary child's property IRI mints a new one on save.
    ObjectNode missingIri = created.deepCopy();
    ObjectNode contextProps = (ObjectNode) missingIri.get("properties").get(LinkedData.CONTEXT).get("properties");
    contextProps.remove(FIELD_NAME);
    ArrayNode contextRequired = (ArrayNode) missingIri.get("properties").get(LinkedData.CONTEXT).get("required");
    for (int i = contextRequired.size() - 1; i >= 0; i--) {
      if (FIELD_NAME.equals(contextRequired.get(i).asText())) {
        contextRequired.remove(i);
      }
    }
    Response normalResponse = put(missingIri, id, CedarResourceType.TEMPLATE);
    Assertions.assertEquals(CedarResponseStatus.OK.getStatusCode(), normalResponse.getStatus());
    JsonNode normalSaved = normalResponse.readEntity(JsonNode.class);
    normalResponse.close();
    String minted = propertyMapping((ObjectNode) normalSaved, FIELD_NAME).path("enum").path(0).asText();
    Assertions.assertTrue(minted.startsWith(PROPERTY_IRI_PREFIX), "expected minted child property IRI: " + minted);

    // Verbatim PUT: missing child property IRI must be refused without changing storage.
    ObjectNode verbatimMissing = normalSaved.deepCopy();
    ((ObjectNode) verbatimMissing.get("properties").get(LinkedData.CONTEXT).get("properties")).remove(FIELD_NAME);
    ArrayNode verbatimContextRequired =
        (ArrayNode) verbatimMissing.get("properties").get(LinkedData.CONTEXT).get("required");
    for (int i = verbatimContextRequired.size() - 1; i >= 0; i--) {
      if (FIELD_NAME.equals(verbatimContextRequired.get(i).asText())) {
        verbatimContextRequired.remove(i);
      }
    }
    JsonNode before = stored(CedarResourceType.TEMPLATE, id);
    Response verbatimResponse = verbatimPut(verbatimMissing, id, CedarResourceType.TEMPLATE);
    assertRefused(verbatimResponse, CedarResponseStatus.BAD_REQUEST, CedarErrorKey.INVALID_DATA,
        "Child '" + FIELD_NAME + "' requires a property IRI", CedarResourceType.TEMPLATE, id, before);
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

  /**
   * A refusal answers its status with the error key and the reason of the check that refused it, so a
   * refusal by an unrelated earlier check does not pass, and it leaves storage holding what it held
   * before the request, which is {@code before} or nothing.
   */
  private static void assertRefused(Response response, CedarResponseStatus status, CedarErrorKey errorKey,
                                    String reason, CedarResourceType type, String id, JsonNode before)
      throws IOException {
    String body;
    try (response) {
      body = response.readEntity(String.class);
    }
    Assertions.assertEquals(status.getStatusCode(), response.getStatus(), body);
    Assertions.assertEquals(errorKey.getValue(), JsonMapper.STRICT_MAPPER.readTree(body).path("errorKey").asText(), body);
    Assertions.assertTrue(body.contains(reason), "the refusal does not give its reason, " + reason + ": " + body);
    Assertions.assertEquals(before, stored(type, id), "a refused write moved what was stored");
  }

  private ObjectNode createTemplateWithElement() {
    return createTemplateWithChild(ELEMENT_NAME, sampleElement.deepCopy());
  }

  private ObjectNode createTemplateWithField() {
    return createTemplateWithChild(FIELD_NAME, textField(FIELD_NAME));
  }

  private ObjectNode textField(String fieldName) {
    ObjectNode field = sampleElement.deepCopy();
    field.put("$schema", "http://json-schema.org/draft-04/schema#");
    field.put("@type", "https://schema.metadatacenter.org/core/TemplateField");
    field.put("schema:name", fieldName);
    field.put("schema:schemaVersion", MODEL_VERSION);
    field.remove("pav:version");
    field.remove("bibo:status");
    ObjectNode fieldContext = (ObjectNode) field.get(LinkedData.CONTEXT);
    fieldContext.put("skos", "http://www.w3.org/2004/02/skos/core#");
    fieldContext.putObject("skos:prefLabel").put("@type", "xsd:string");
    fieldContext.putObject("skos:altLabel").put("@type", "xsd:string");
    ObjectNode fieldUi = field.putObject("_ui");
    fieldUi.put("inputType", "textfield");
    field.putObject("_valueConstraints").put("requiredValue", false);
    ObjectNode fieldProperties = field.putObject("properties");
    ObjectNode typeProperty = fieldProperties.putObject("@type");
    com.fasterxml.jackson.databind.node.ArrayNode typeAlternatives = typeProperty.putArray("oneOf");
    typeAlternatives.addObject().put("type", "string").put("format", "uri");
    ObjectNode typeArray = typeAlternatives.addObject();
    typeArray.put("type", "array");
    typeArray.put("minItems", 1);
    typeArray.putObject("items").put("type", "string").put("format", "uri");
    typeArray.put("uniqueItems", true);
    fieldProperties.putObject("rdfs:label").putArray("type").add("string").add("null");
    fieldProperties.putObject("@value").putArray("type").add("string").add("null");
    ObjectNode language = fieldProperties.putObject("@language");
    language.putArray("type").add("string").add("null");
    language.put("minLength", 1);
    field.putArray("required").add("@value");
    return field;
  }

  private ObjectNode attributeValueField(String fieldName) {
    ObjectNode field = sampleElement.deepCopy();
    field.put("@type", "https://schema.metadatacenter.org/core/TemplateField");
    field.put("type", "string");
    field.put("schema:name", fieldName);
    field.put("schema:schemaVersion", MODEL_VERSION);
    field.remove("properties");
    field.remove("required");
    field.remove("pav:version");
    field.remove("bibo:status");
    ObjectNode fieldContext = (ObjectNode) field.get(LinkedData.CONTEXT);
    fieldContext.put("skos", "http://www.w3.org/2004/02/skos/core#");
    fieldContext.putObject("skos:prefLabel").put("@type", "xsd:string");
    fieldContext.putObject("skos:altLabel").put("@type", "xsd:string");
    ObjectNode fieldUi = field.putObject("_ui");
    fieldUi.put("inputType", "attribute-value");

    ObjectNode wrapper = ((ObjectNode) sampleTemplate).objectNode();
    wrapper.put("type", "array");
    wrapper.put("minItems", 0);
    wrapper.set("items", field);
    return wrapper;
  }

  private ObjectNode createTemplateWithAttributeValueField() {
    ObjectNode template = sampleTemplate.deepCopy();
    addTemplateChild(template, FIELD_NAME, textField(FIELD_NAME));
    addTemplateChild(template, ATTRIBUTE_VALUE_FIELD_NAME, attributeValueField(ATTRIBUTE_VALUE_FIELD_NAME));

    ObjectNode contextSchema = (ObjectNode) template.get("properties").get(LinkedData.CONTEXT);
    ObjectNode contextAdditionalProperties = contextSchema.putObject("additionalProperties");
    contextAdditionalProperties.put("type", "string");
    contextAdditionalProperties.put("format", "uri");

    ObjectNode valueSchema = template.putObject("additionalProperties");
    valueSchema.put("type", "object");
    ObjectNode valueProperties = valueSchema.putObject("properties");
    valueProperties.putObject("@value").putArray("type").add("string").add("null");
    valueProperties.putObject("@type").put("type", "string").put("format", "uri");
    valueSchema.putArray("required").add("@value");
    valueSchema.put("additionalProperties", false);
    return createTemplate(template);
  }

  private ObjectNode createTemplateWithChild(String childName, ObjectNode child) {
    ObjectNode template = sampleTemplate.deepCopy();
    addTemplateChild(template, childName, child);
    return createTemplate(template);
  }

  private void addTemplateChild(ObjectNode template, String childName, ObjectNode child) {
    ObjectNode ui = (ObjectNode) template.get("_ui");
    ((ArrayNode) ui.get("order")).add(childName);
    if (!ATTRIBUTE_VALUE_FIELD_NAME.equals(childName)) {
      ((ArrayNode) template.get("required")).add(childName);
    }
    ((ObjectNode) ui.get("propertyLabels")).put(childName, childName);
    ((ObjectNode) ui.get("propertyDescriptions")).put(childName, "");
    ((ObjectNode) template.get("properties")).set(childName, child);
  }

  private ObjectNode createTemplate(ObjectNode template) {
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, CedarResourceType.TEMPLATE);
    Response createResponse = testClient.target(url)
        .property(ClientProperties.READ_TIMEOUT, 15000)
        .request().header("Authorization", authHeader).post(Entity.json(template));
    Assertions.assertEquals(CedarResponseStatus.CREATED.getStatusCode(), createResponse.getStatus());
    ObjectNode created = (ObjectNode) createResponse.readEntity(JsonNode.class);
    createdResources.put(created.get(LinkedData.ID).asText(), CedarResourceType.TEMPLATE);
    return created;
  }

  private ObjectNode createInstanceWithElement(ObjectNode template) {
    ObjectNode instance = sampleInstance.deepCopy();
    instance.put(SCHEMA_IS_BASED_ON, template.get(LinkedData.ID).asText());
    ((ObjectNode) instance.get(LinkedData.CONTEXT)).put(ELEMENT_NAME,
        propertyMapping(template, ELEMENT_NAME).get("enum").get(0).asText());
    ObjectNode occurrence = instance.putObject(ELEMENT_NAME);
    occurrence.putObject(LinkedData.CONTEXT);
    occurrence.putNull(LinkedData.ID);

    ObjectNode created = (ObjectNode) createResource(instance, CedarResourceType.INSTANCE);
    createdResources.put(created.get(LinkedData.ID).asText(), CedarResourceType.INSTANCE);
    return created;
  }

  private ObjectNode createInstanceWithAttributeValueField(ObjectNode template) {
    ObjectNode instance = sampleInstance.deepCopy();
    instance.put(SCHEMA_IS_BASED_ON, template.get(LinkedData.ID).asText());
    ((ObjectNode) instance.get(LinkedData.CONTEXT)).put(FIELD_NAME,
        propertyMapping(template, FIELD_NAME).get("enum").get(0).asText());
    instance.putObject(FIELD_NAME).putNull("@value");
    instance.putArray(ATTRIBUTE_VALUE_FIELD_NAME).add(SAFE_ATTRIBUTE_NAME);
    instance.putObject(SAFE_ATTRIBUTE_NAME).put("@value", "a value");

    ObjectNode created = (ObjectNode) createResource(instance, CedarResourceType.INSTANCE);
    createdResources.put(created.get(LinkedData.ID).asText(), CedarResourceType.INSTANCE);
    return created;
  }

  private ObjectNode withInvalidAttributeValueNames(ObjectNode instance) {
    instance.putArray(ATTRIBUTE_VALUE_FIELD_NAME)
        .add(LinkedData.CONTEXT)
        .add(FIELD_NAME)
        .add(DUPLICATE_ATTRIBUTE_NAME)
        .add(DUPLICATE_ATTRIBUTE_NAME);
    ObjectNode context = (ObjectNode) instance.get(LinkedData.CONTEXT);
    context.remove(SAFE_ATTRIBUTE_NAME);
    context.put(DUPLICATE_ATTRIBUTE_NAME, PROPERTY_IRI_PREFIX + "legacy-duplicate");
    instance.remove(SAFE_ATTRIBUTE_NAME);
    instance.putObject(DUPLICATE_ATTRIBUTE_NAME).put("@value", "a value");
    return instance;
  }

  /** A context term for an attribute the template does not declare and no field names any more. */
  private ObjectNode withOrphanPropertyMapping(ObjectNode instance) {
    ((ObjectNode) instance.get(LinkedData.CONTEXT))
        .put(ORPHAN_ATTRIBUTE_NAME, PROPERTY_IRI_PREFIX + "orphan-term");
    return instance;
  }

  private ObjectNode propertyMapping(ObjectNode template, String childName) {
    return (ObjectNode) template.get("properties").get(LinkedData.CONTEXT).get("properties").get(childName);
  }

  private Response put(JsonNode artifact, String id, CedarResourceType resourceType) throws IOException {
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, resourceType);
    return testClient.target(url + "/" + URLEncoder.encode(id, "UTF-8"))
        .request().header("Authorization", authHeader)
        .header("If-Match", currentEtag(url + "/" + URLEncoder.encode(id, "UTF-8"), authHeader))
        .put(Entity.json(artifact));
  }

  private Response verbatimPut(JsonNode artifact, String id, CedarResourceType resourceType) throws IOException {
    String url = TestUtil.getResourceUrlRoute(baseTestUrl, resourceType);
    String adminAuthHeader = TestAuthUtil.getAdminUserAuthHeader(TestUtil.getCedarConfig());
    return testClient.target(url + "/" + URLEncoder.encode(id, "UTF-8"))
        .queryParam("verbatim", true)
        .request().header("Authorization", adminAuthHeader)
        .header("If-Match", currentEtag(url + "/" + URLEncoder.encode(id, "UTF-8"), adminAuthHeader))
        .put(Entity.json(artifact));
  }

}
