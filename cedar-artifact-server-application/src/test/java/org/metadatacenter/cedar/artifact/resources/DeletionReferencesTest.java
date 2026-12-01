package org.metadatacenter.cedar.artifact.resources;

import jakarta.ws.rs.client.Entity;
import org.junit.jupiter.api.Test;
import org.metadatacenter.cedar.artifact.resources.utils.TestUtil;
import org.metadatacenter.error.CedarErrorKey;
import org.metadatacenter.id.CedarUserId;
import org.metadatacenter.server.security.model.auth.CedarPermission;
import org.metadatacenter.server.security.model.user.CedarUser;
import org.metadatacenter.util.json.JsonMapper;
import org.metadatacenter.util.test.InMemoryUserService;
import org.metadatacenter.util.test.TestAuthUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class DeletionReferencesTest extends org.metadatacenter.cedar.artifact.resources.rest.AbstractRestTest {
  @Test void inventoriesContentStoreReferencesWithoutWorkspaceVisibilityFiltering() throws Exception {
    String template = "https://example.org/template/" + UUID.randomUUID();
    String other = "https://example.org/template/" + UUID.randomUUID();
    List<String> ids = List.of("https://example.org/instance/" + UUID.randomUUID(), "https://example.org/instance/" + UUID.randomUUID());
    try {
      for (String id : ids) TestUtil.templateInstanceService.createTemplateInstance(JsonMapper.STRICT_MAPPER.valueToTree(
          Map.of("@id", id, "schema:isBasedOn", template)));
      try (var response = testClient.target(baseTestUrl + "/templates/deletion-references").request()
          .header("Authorization", authHeaderTestUser1).post(Entity.json(List.of(template, other)))) {
        String body = response.readEntity(String.class);
        assertEquals(200, response.getStatus(), body);
        var json = JsonMapper.STRICT_MAPPER.readTree(body);
        assertEquals(2, json.get(template).size());
        assertEquals(0, json.get(other).size());
        assertTrue(json.get(template).toString().contains(ids.get(0)));
        assertTrue(json.get(template).toString().contains(ids.get(1)));
      }
    } finally {
      for (String id : ids) TestUtil.templateInstanceService.deleteTemplateInstance(id);
    }
  }

  private static List<String> templateIds(int count) {
    List<String> ids = new ArrayList<>(count);
    for (int index = 0; index < count; index++) ids.add("https://example.org/template/" + UUID.randomUUID());
    return ids;
  }

  /** An inventory answers for at most 10000 templates, and a request naming one more is refused. */
  @Test void anInventoryOfAtMostTenThousandTemplatesIsAnsweredAndOneMoreIsRefused() throws Exception {
    try (var response = testClient.target(baseTestUrl + "/templates/deletion-references").request()
        .header("Authorization", authHeaderTestUser1).post(Entity.json(templateIds(10000)))) {
      String body = response.readEntity(String.class);
      assertEquals(200, response.getStatus(), body.length() > 300 ? body.substring(0, 300) : body);
      assertEquals(10000, JsonMapper.STRICT_MAPPER.readTree(body).size());
    }
    try (var response = testClient.target(baseTestUrl + "/templates/deletion-references").request()
        .header("Authorization", authHeaderTestUser1).post(Entity.json(templateIds(10001)))) {
      assertEquals(400, response.getStatus(), response.readEntity(String.class));
    }
  }

  /** The inventory is what a template deletion checks first, so it takes the permission to delete templates. */
  @Test void anInventoryIsRefusedToAUserWhoMayNotDeleteTemplates() throws Exception {
    InMemoryUserService users = TestAuthUtil.getInMemoryUserService(TestUtil.getCedarConfig());
    CedarUserId userId = CedarUserId.build(TestAuthUtil.getTestUser2(TestUtil.getCedarConfig()).getId());
    CedarUser user = users.findUser(userId);
    List<String> original = List.copyOf(user.getPermissions());
    users.replaceRolesAndPermissions(userId, user.getRoles(), List.of(CedarPermission.LOGGED_IN.getPermissionName(),
        CedarPermission.TEMPLATE_READ.getPermissionName()));
    try (var response = testClient.target(baseTestUrl + "/templates/deletion-references").request()
        .header("Authorization", TestAuthUtil.getTestUser2AuthHeader(TestUtil.getCedarConfig()))
        .post(Entity.json(templateIds(1)))) {
      String body = response.readEntity(String.class);
      assertEquals(403, response.getStatus(), body);
      assertEquals(CedarErrorKey.PERMISSION_MISSING.getValue(), JsonMapper.STRICT_MAPPER.readTree(body).path("errorKey").asText(), body);
      assertTrue(body.contains(CedarPermission.TEMPLATE_DELETE.getPermissionName()), body);
    } finally {
      users.replaceRolesAndPermissions(userId, user.getRoles(), original);
    }
  }
}
