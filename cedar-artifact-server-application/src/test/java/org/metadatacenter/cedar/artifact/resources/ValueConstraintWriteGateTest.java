package org.metadatacenter.cedar.artifact.resources;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.metadatacenter.config.ValueConstraintFeaturesConfig;
import org.metadatacenter.util.json.JsonMapper;

/**
 * The write gate admits draft writes only when the deployment enables definition writes, and refuses deletion
 * and lifecycle changes whatever the switch says.
 */
public class ValueConstraintWriteGateTest {

  @Test
  public void theServerDeclaresModelSupport() {
    Assertions.assertTrue(ValueConstraintWriteGate.MODEL_SUPPORT_AVAILABLE,
        "the write path reads, renders and validates with the artifact library and validator");
  }

  @Test
  public void anAbsentOrDefaultConfigurationRefusesAsDisabled() {
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.DEFINITION_WRITES_DISABLED,
        ValueConstraintWriteGate.refusal((ValueConstraintFeaturesConfig) null));
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.DEFINITION_WRITES_DISABLED,
        ValueConstraintWriteGate.refusal(new ValueConstraintFeaturesConfig()));
  }

  @Test
  public void enablingTheSwitchAdmitsDraftWrites() throws Exception {
    ValueConstraintFeaturesConfig enabled = JsonMapper.MAPPER.readValue(
        "{\"definitionWrites\":true}", ValueConstraintFeaturesConfig.class);
    Assertions.assertTrue(enabled.isDefinitionWrites());
    Assertions.assertNull(ValueConstraintWriteGate.refusal(enabled));
  }

  @Test
  public void otherSwitchesDoNotEnableDefinitionWrites() throws Exception {
    ValueConstraintFeaturesConfig others = JsonMapper.MAPPER.readValue(
        "{\"bindingWrites\":true,\"composition\":true}", ValueConstraintFeaturesConfig.class);
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.DEFINITION_WRITES_DISABLED,
        ValueConstraintWriteGate.refusal(others));
  }

  @Test
  public void theDecisionTable() {
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.DEFINITION_WRITES_DISABLED,
        ValueConstraintWriteGate.refusal(false, false));
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.DEFINITION_WRITES_DISABLED,
        ValueConstraintWriteGate.refusal(false, true));
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.MODEL_SUPPORT_UNAVAILABLE,
        ValueConstraintWriteGate.refusal(true, false));
    Assertions.assertNull(ValueConstraintWriteGate.refusal(true, true));
  }

  @Test
  public void deletionAndLifecycleStayClosed() {
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.REFERENCE_CHECK_UNAVAILABLE,
        ValueConstraintWriteGate.deletionRefusal());
    Assertions.assertEquals(ValueConstraintWriteGate.Refusal.LIFECYCLE_UNAVAILABLE,
        ValueConstraintWriteGate.lifecycleRefusal());
  }

  @Test
  public void refusalCodesAreStable() {
    Assertions.assertEquals("definitionWritesDisabled",
        ValueConstraintWriteGate.Refusal.DEFINITION_WRITES_DISABLED.code());
    Assertions.assertEquals("modelSupportUnavailable",
        ValueConstraintWriteGate.Refusal.MODEL_SUPPORT_UNAVAILABLE.code());
    Assertions.assertEquals("referenceCheckUnavailable",
        ValueConstraintWriteGate.Refusal.REFERENCE_CHECK_UNAVAILABLE.code());
    Assertions.assertEquals("lifecycleUnavailable",
        ValueConstraintWriteGate.Refusal.LIFECYCLE_UNAVAILABLE.code());
  }
}
