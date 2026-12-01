package org.metadatacenter.cedar.artifact.resources.rest;

import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.ws.rs.client.Entity;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.model.CedarResourceType;
import org.metadatacenter.util.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class VersionPredecessorTest extends AbstractRestTest {
  @Test void maintenanceIsNarrowConditionalAndAdministratorOnly() throws Exception {
    String id, etag;
    ObjectNode before;
    try (var response=testClient.target(baseTestUrl+"/templates").request()
        .header("Authorization",authHeaderTestUser1).post(Entity.json(getFileContentAsString(MINIMAL_TEMPLATE_NULL_ID)))) {
      assertEquals(201,response.getStatus());
      before=(ObjectNode)JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class));
      id=before.path("@id").asText(); etag=response.getHeaderString("ETag");
      createdResources.put(id,CedarResourceType.TEMPLATE);
    }
    String url=getUrlWithId(baseTestUrl,CedarResourceType.TEMPLATE,id);
    String admin="apiKey "+TestUtil.getCedarConfig().getAdminUserConfig().getApiKey();
    String patch="{\"previousVersion\":\"https://example.org/predecessor\"}";
    try (var response=testClient.target(url+"/version-predecessor").request()
        .header("Authorization",authHeaderTestUser1).header("If-Match",etag).put(Entity.json(patch))) {
      assertEquals(403,response.getStatus());
    }
    try (var response=testClient.target(url+"/version-predecessor").request()
        .header("Authorization",admin).header("If-Match",etag).put(Entity.json("{\"previousVersion\":null,\"bibo:status\":\"published\"}"))) {
      assertEquals(400,response.getStatus());
    }
    try (var response=testClient.target(url+"/version-predecessor").request()
        .header("Authorization",admin).header("If-Match",etag).put(Entity.json(patch))) {
      assertEquals(200,response.getStatus(),response.readEntity(String.class));
    }
    try (var response=testClient.target(url+"/version-predecessor").request()
        .header("Authorization",admin).header("If-Match",etag).put(Entity.json("{\"previousVersion\":null}"))) {
      assertEquals(412,response.getStatus());
    }
    String newEtag;
    try (var response=testClient.target(url).request().header("Authorization",authHeaderTestUser1).get()) {
      var after=(ObjectNode)JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class));
      assertEquals("https://example.org/predecessor",after.remove("pav:previousVersion").asText());
      before.remove("pav:previousVersion"); assertEquals(before,after);
      newEtag=response.getHeaderString("ETag");
    }
    try (var response=testClient.target(url+"/version-predecessor").request()
        .header("Authorization",admin).header("If-Match",newEtag).put(Entity.json("{\"previousVersion\":null}"))) {
      assertEquals(200,response.getStatus());
    }
    try (var response=testClient.target(url).request().header("Authorization",authHeaderTestUser1).get()) {
      assertEquals(before,JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class)));
    }
  }

  /** Each malformed or unconditional projection is refused, and the template is left as it was. */
  @Test void aProjectionItCannotApplyExactlyIsRefusedAndChangesNothing() throws Exception {
    String id, etag;
    try (var response=testClient.target(baseTestUrl+"/templates").request()
        .header("Authorization",authHeaderTestUser1).post(Entity.json(getFileContentAsString(MINIMAL_TEMPLATE_NULL_ID)))) {
      assertEquals(201,response.getStatus());
      id=JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class)).path("@id").asText();
      etag=response.getHeaderString("ETag");
      createdResources.put(id,CedarResourceType.TEMPLATE);
    }
    String url=getUrlWithId(baseTestUrl,CedarResourceType.TEMPLATE,id)+"/version-predecessor";
    String admin="apiKey "+TestUtil.getCedarConfig().getAdminUserConfig().getApiKey();
    String valid="{\"previousVersion\":\"https://example.org/predecessor\"}";
    var stored=TestUtil.templateService.findTemplate(id);
    for (String patch : new String[]{"", "not json", "null", "[\"https://example.org/predecessor\"]",
        "{\"predecessor\":\"https://example.org/predecessor\"}", "{\"previousVersion\":7}",
        "{\"previousVersion\":\"not an absolute url\"}"}) {
      try (var response=testClient.target(url).request()
          .header("Authorization",admin).header("If-Match",etag).put(Entity.json(patch))) {
        assertEquals(400,response.getStatus(),"patch <"+patch+">: "+response.readEntity(String.class));
      }
    }
    try (var response=testClient.target(url).request()
        .header("Authorization",admin).header("If-Match","*").put(Entity.json(valid))) {
      assertEquals(400,response.getStatus(),"a projection must name the revision it changes");
    }
    assertEquals(stored,TestUtil.templateService.findTemplate(id));
    String absent=getUrlWithId(baseTestUrl,CedarResourceType.TEMPLATE,
        linkedDataUtil.buildNewLinkedDataId(CedarResourceType.TEMPLATE))+"/version-predecessor";
    try (var response=testClient.target(absent).request()
        .header("Authorization",admin).header("If-Match",etag).put(Entity.json(valid))) {
      assertEquals(404,response.getStatus());
    }
  }

  /**
   * Every schema kind takes the projection, and the ETag it answers with is the revision it stored, so a
   * client can make its next conditional write with it.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(value = CedarResourceType.class, names = {"TEMPLATE", "ELEMENT", "FIELD"})
  void aProjectionAnswersWithTheRevisionItStored(CedarResourceType type) throws Exception {
    String yaml = switch (type) {
      case TEMPLATE -> "type: template\nname: Projected template\n";
      case ELEMENT -> "type: element\nname: Projected element\n";
      default -> "type: text-field\nname: Projected field\n";
    };
    String route = TestUtil.getResourceUrlRoute(baseTestUrl, type);
    String id, etag;
    try (var response=testClient.target(route).request().header("Authorization",authHeaderTestUser1)
        .post(Entity.entity(yaml,"application/yaml"))) {
      String body=response.readEntity(String.class);
      assertEquals(201,response.getStatus(),body);
      id=JsonMapper.STRICT_MAPPER.readTree(body).path("@id").asText();
      etag=response.getHeaderString("ETag");
      createdResources.put(id,type);
    }
    String url=getUrlWithId(baseTestUrl,type,id);
    String admin="apiKey "+TestUtil.getCedarConfig().getAdminUserConfig().getApiKey();
    String projected;
    try (var response=testClient.target(url+"/version-predecessor").request()
        .header("Authorization",admin).header("If-Match",etag)
        .put(Entity.json("{\"previousVersion\":\"https://example.org/predecessor\"}"))) {
      assertEquals(200,response.getStatus(),response.readEntity(String.class));
      projected=response.getHeaderString("ETag");
    }
    try (var response=testClient.target(url).request().header("Authorization",authHeaderTestUser1).get()) {
      var stored=JsonMapper.STRICT_MAPPER.readTree(response.readEntity(String.class));
      assertEquals("https://example.org/predecessor",stored.path("pav:previousVersion").asText());
      assertEquals(response.getHeaderString("ETag"),projected,"the projection named a revision other than the one it stored");
    }
    assertNotEquals(etag,projected);
  }
}
