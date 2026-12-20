package org.metadatacenter.cedar.artifact.resources;

import org.junit.jupiter.api.Test;
import org.metadatacenter.config.CedarConfig;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class ResourceFieldExclusionsTest {
  @Test
  void eachResourceOwnsAnImmutableConfigurationSnapshot() {
    CedarConfig config = mock(CedarConfig.class, RETURNS_DEEP_STUBS);
    List<String> fields = new ArrayList<>(List.of("first"));
    when(config.getArtifactRESTAPI().getExcludedFields()).thenReturn(fields);
    var first = new AbstractArtifactServerResource(config) {};
    fields.set(0, "second");
    var second = new AbstractArtifactServerResource(config) {};
    assertEquals(List.of("first"), first.excludedFields);
    assertEquals(List.of("second"), second.excludedFields);
    assertThrows(UnsupportedOperationException.class, () -> first.excludedFields.clear());
  }
}
