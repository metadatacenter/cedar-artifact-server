package org.metadatacenter.cedar.artifact.resources;

import org.jspecify.annotations.Nullable;
import org.metadatacenter.config.ValueConstraintFeaturesConfig;

/**
 * Decides whether this server may write a standalone value constraint.
 *
 * <p>A draft can be created or replaced when the deployment has enabled definition writes and this server can judge
 * a definition before storing it. The switch is off by default. The server reads every definition with the
 * artifact library's value-constraint reader, renders it and validates it against the value-constraint meta-schema,
 * so model support is available.
 *
 * <p>Deletion and changes of lifecycle stay refused whatever the switch says. Deleting a revision needs an
 * authoritative check that nothing references it, and no service provides one yet. Publication and predecessor
 * links belong to the lifecycle commands, which do not exist for value constraints yet.
 */
final class ValueConstraintWriteGate {

  /** Why a write is refused. The code is the stable machine-readable reason a refusal carries. */
  enum Refusal {
    DEFINITION_WRITES_DISABLED("definitionWritesDisabled",
        "Writes of value constraints are disabled in this deployment."),
    MODEL_SUPPORT_UNAVAILABLE("modelSupportUnavailable",
        "This server can not yet read or validate a value constraint, so it stores none."),
    REFERENCE_CHECK_UNAVAILABLE("referenceCheckUnavailable",
        "A value constraint can not be deleted until an authoritative check that nothing references it is available."),
    LIFECYCLE_UNAVAILABLE("lifecycleUnavailable",
        "The lifecycle of a value constraint can not be changed through this server yet.");

    private final String code;
    private final String message;

    Refusal(String code, String message) {
      this.code = code;
      this.message = message;
    }

    String code() {
      return code;
    }

    String message() {
      return message;
    }
  }

  /**
   * Whether this server reads and validates value constraints before storing them: the artifact library's reader
   * and renderers and the validation library's value-constraint meta-schema are wired into the write path.
   */
  static final boolean MODEL_SUPPORT_AVAILABLE = true;

  private ValueConstraintWriteGate() {
  }

  /** The refusal of a draft create or replacement, or null when the write may proceed. */
  static @Nullable Refusal refusal(@Nullable ValueConstraintFeaturesConfig features) {
    return refusal(features != null && features.isDefinitionWrites(), MODEL_SUPPORT_AVAILABLE);
  }

  static @Nullable Refusal refusal(boolean definitionWritesEnabled, boolean modelSupportAvailable) {
    if (!definitionWritesEnabled) {
      return Refusal.DEFINITION_WRITES_DISABLED;
    }
    if (!modelSupportAvailable) {
      return Refusal.MODEL_SUPPORT_UNAVAILABLE;
    }
    return null;
  }

  /** The refusal of a deletion, which no switch lifts. */
  static Refusal deletionRefusal() {
    return Refusal.REFERENCE_CHECK_UNAVAILABLE;
  }

  /** The refusal of a lifecycle projection, which no switch lifts. */
  static Refusal lifecycleRefusal() {
    return Refusal.LIFECYCLE_UNAVAILABLE;
  }
}
